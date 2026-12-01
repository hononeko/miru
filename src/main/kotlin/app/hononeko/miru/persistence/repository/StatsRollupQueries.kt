@file:Suppress("TooManyFunctions")

package app.hononeko.miru.persistence.repository

import app.hononeko.miru.persistence.model.DailyDimensionStatsRollup
import app.hononeko.miru.persistence.model.DailyPlaybackStatsRollup
import app.hononeko.miru.persistence.model.DailyUserRollupBucket
import app.hononeko.miru.persistence.model.DecisionRollupBucket
import app.hononeko.miru.persistence.model.DimensionCountDuration
import app.hononeko.miru.persistence.model.RewatchedMediaRollupCandidate
import app.hononeko.miru.persistence.model.TopMediaRollupCandidate
import app.hononeko.miru.persistence.model.TopMediaSortMetric
import app.hononeko.miru.persistence.model.TopMediaStatsRollup
import app.hononeko.miru.persistence.table.PlaybackHistoryTable
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.lowerCase
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.select
import java.sql.Connection
import java.sql.PreparedStatement

private const val SHOW_KEY_SQL_EXPR =
    "LOWER(COALESCE(NULLIF(TRIM(grandparent_title), ''), TRIM(title)))"
private const val NON_BLANK_THUMB_SQL = "thumb_path IS NOT NULL AND TRIM(thumb_path) <> ''"
private const val ASCII_MAX = 127

internal data class StatsQueryScope(
    val serverId: String?,
    val userIds: Set<String>?,
    val fromMs: Long?,
    val toMs: Long?,
)

private data class SqlFilterClause(
    val whereSql: String,
    val params: List<Any>,
)

private data class RankedMediaKey(
    val key: String,
    val playCount: Long,
    val watchDurationSec: Long,
)

private data class LatestPlayMeta(
    val serverId: String,
    val ratingKey: String,
    val mediaType: String,
    val title: String,
    val grandparentTitle: String?,
    val thumbServerId: String?,
    val thumbRatingKey: String?,
    val thumbPath: String?,
)

private fun isPostgresConnection(jdbc: Connection): Boolean =
    jdbc.metaData.databaseProductName.equals("PostgreSQL", ignoreCase = true)

private fun bigintCast(jdbc: Connection): String = if (isPostgresConnection(jdbc)) "::bigint" else ""

internal fun queryDailyPlaybackRollup(
    tx: JdbcTransaction,
    scope: StatsQueryScope,
    includePerDayUsers: Boolean,
): DailyPlaybackStatsRollup {
    val daySplit = splitRangeByUtcDay(scope.fromMs, scope.toMs)
    if (daySplit.isEmpty) return DailyPlaybackStatsRollup.EMPTY

    val monthSplit = splitRangeByUtcMonth(scope.fromMs, scope.toMs)
    val jdbc = tx.connection.connection as Connection
    val cast = bigintCast(jdbc)

    val decisions = queryDecisionsRollup(jdbc, cast, scope, monthSplit)
    val dailyBuckets = queryDailyBucketsRollup(jdbc, cast, scope, daySplit, includePerDayUsers)

    return DailyPlaybackStatsRollup(
        decisions = decisions,
        dailyBuckets = dailyBuckets,
    )
}

private fun queryDecisionsRollup(
    jdbc: Connection,
    cast: String,
    scope: StatsQueryScope,
    split: MonthlyRangeSplit,
): List<DecisionRollupBucket> {
    if (split.isFullMonthsOnly) {
        val filter = buildMonthlyRollupSqlFilter(scope.serverId, scope.userIds, split.fullFromMonth, split.fullToMonth)
        val sql =
            "SELECT stream_decision, hw_transcode, SUM(play_count)$cast, SUM(watch_duration_sec)$cast, " +
                "SUM(completed_plays)$cast, SUM(completion_percent_bp)$cast " +
                "FROM monthly_decision_rollups ${filter.whereSql} GROUP BY stream_decision, hw_transcode"
        val results = ArrayList<DecisionRollupBucket>(8)
        jdbc.prepareStatement(sql).use { stmt ->
            bindParams(stmt, filter.params, startIndex = 1)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    results +=
                        DecisionRollupBucket(
                            streamDecision = rs.getString(1),
                            hwTranscode = rs.getBoolean(2),
                            playCount = rs.getLong(3),
                            watchDurationSec = rs.getLong(4),
                            completedPlays = rs.getLong(5),
                            completionPercentBp = rs.getLong(6),
                        )
                }
            }
        }
        return results
    }

    val decisions = HashMap<Pair<String, Boolean>, LongArray>()
    if (split.hasFullMonths) {
        val filter = buildMonthlyRollupSqlFilter(scope.serverId, scope.userIds, split.fullFromMonth, split.fullToMonth)
        val sql =
            "SELECT stream_decision, hw_transcode, SUM(play_count)$cast, SUM(watch_duration_sec)$cast, " +
                "SUM(completed_plays)$cast, SUM(completion_percent_bp)$cast " +
                "FROM monthly_decision_rollups ${filter.whereSql} GROUP BY stream_decision, hw_transcode"
        jdbc.prepareStatement(sql).use { stmt ->
            bindParams(stmt, filter.params, startIndex = 1)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    addDecisionCounts(
                        target = decisions,
                        decision = rs.getString(1),
                        hwTranscode = rs.getBoolean(2),
                        plays = rs.getLong(3),
                        watchSec = rs.getLong(4),
                        completed = rs.getLong(5),
                        bp = rs.getLong(6),
                    )
                }
            }
        }
    }

    for (partial in listOfNotNull(split.partialStart, split.partialEnd)) {
        foldPartialDecisionsSql(jdbc, scope, partial, decisions)
    }

    return decisions.entries.map { (key, vals) ->
        DecisionRollupBucket(
            streamDecision = key.first,
            hwTranscode = key.second,
            playCount = vals[0],
            watchDurationSec = vals[1],
            completedPlays = vals[2],
            completionPercentBp = vals[3],
        )
    }
}

private fun foldPartialDecisionsSql(
    jdbc: Connection,
    scope: StatsQueryScope,
    partial: TimeRange,
    decisions: MutableMap<Pair<String, Boolean>, LongArray>,
) {
    val filter = buildHistorySqlFilter(scope.copy(fromMs = partial.fromMs, toMs = partial.toMs))
    val sql =
        "SELECT stream_decision, hw_transcode, watched_duration_sec, is_watched, completion_percent " +
            "FROM playback_history ${filter.whereSql}"
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, filter.params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val watchSec = rs.getInt(3).toLong()
                val completed = if (rs.getBoolean(4)) 1L else 0L
                val bp = completionPercentToBp(rs.getDouble(5))
                addDecisionCounts(
                    target = decisions,
                    decision = rs.getString(1).lowercase(),
                    hwTranscode = rs.getBoolean(2),
                    plays = 1L,
                    watchSec = watchSec,
                    completed = completed,
                    bp = bp,
                )
            }
        }
    }
}

private fun queryDailyBucketsRollup(
    jdbc: Connection,
    cast: String,
    scope: StatsQueryScope,
    split: DailyRangeSplit,
    includePerDayUsers: Boolean,
): List<DailyUserRollupBucket> {
    if (split.isFullDaysOnly) {
        val results = ArrayList<DailyUserRollupBucket>(if (includePerDayUsers) 1_024 else 384)
        forEachFullDailyBucketSql(jdbc, cast, scope, split, includePerDayUsers) { utcDay, userId, plays, watchSec ->
            results += DailyUserRollupBucket(utcDay, userId, plays, watchSec)
        }
        return results
    }

    val daily = HashMap<Pair<Long, String?>, LongArray>()
    if (split.hasFullDays) {
        forEachFullDailyBucketSql(jdbc, cast, scope, split, includePerDayUsers) { utcDay, userId, plays, watchSec ->
            addDailyCounts(daily, utcDay, userId, plays, watchSec)
        }
    }

    for (partial in listOfNotNull(split.partialStart, split.partialEnd)) {
        foldPartialDailyBucketsSql(jdbc, scope, partial, includePerDayUsers, daily)
    }

    return daily.entries.map { (key, vals) ->
        DailyUserRollupBucket(
            utcDay = key.first,
            userId = key.second,
            playCount = vals[0],
            watchDurationSec = vals[1],
        )
    }
}

@Suppress("LongParameterList")
private inline fun forEachFullDailyBucketSql(
    jdbc: Connection,
    cast: String,
    scope: StatsQueryScope,
    split: DailyRangeSplit,
    includePerDayUsers: Boolean,
    onRow: (utcDay: Long, userId: String?, plays: Long, watchSec: Long) -> Unit,
) {
    val filter = buildDailyRollupSqlFilter(scope.serverId, scope.userIds, split.fullFromDay, split.fullToDay)
    val sql =
        if (includePerDayUsers) {
            "SELECT utc_day, user_id, play_count, watch_duration_sec FROM daily_playback_rollups ${filter.whereSql}"
        } else {
            "SELECT utc_day, SUM(play_count)$cast, SUM(watch_duration_sec)$cast " +
                "FROM daily_playback_rollups ${filter.whereSql} GROUP BY utc_day"
        }
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, filter.params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                if (includePerDayUsers) {
                    onRow(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getLong(4))
                } else {
                    onRow(rs.getLong(1), null, rs.getLong(2), rs.getLong(3))
                }
            }
        }
    }
}

private fun foldPartialDailyBucketsSql(
    jdbc: Connection,
    scope: StatsQueryScope,
    partial: TimeRange,
    includePerDayUsers: Boolean,
    daily: MutableMap<Pair<Long, String?>, LongArray>,
) {
    val filter = buildHistorySqlFilter(scope.copy(fromMs = partial.fromMs, toMs = partial.toMs))
    val sql =
        if (includePerDayUsers) {
            "SELECT stopped_at_ms, user_id, watched_duration_sec FROM playback_history ${filter.whereSql}"
        } else {
            "SELECT stopped_at_ms, watched_duration_sec FROM playback_history ${filter.whereSql}"
        }
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, filter.params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val utcDay = rollupUtcDay(rs.getLong(1))
                if (includePerDayUsers) {
                    addDailyCounts(daily, utcDay, rs.getString(2), 1L, rs.getInt(3).toLong())
                } else {
                    addDailyCounts(daily, utcDay, null, 1L, rs.getInt(2).toLong())
                }
            }
        }
    }
}

internal fun queryDailyDimensionRollup(
    tx: JdbcTransaction,
    scope: StatsQueryScope,
    includeLibraries: Boolean,
    includeClients: Boolean,
): DailyDimensionStatsRollup {
    val split = splitRangeByUtcMonth(scope.fromMs, scope.toMs)
    if (split.isEmpty) return DailyDimensionStatsRollup.EMPTY

    val jdbc = tx.connection.connection as Connection
    val cast = bigintCast(jdbc)
    val platforms = HashMap<String, LongArray>()
    val clients = HashMap<String, LongArray>()
    val libraries = HashMap<Pair<String, String?>, LongArray>()

    if (split.hasFullMonths) {
        val requestedTypes =
            buildList(3) {
                add(ROLLUP_DIM_PLATFORM)
                if (includeClients) add(ROLLUP_DIM_CLIENT)
                if (includeLibraries) add(ROLLUP_DIM_LIBRARY)
            }
        queryMonthlyDimensionsSql(
            jdbc = jdbc,
            cast = cast,
            scope = scope,
            split = split,
            requestedTypes = requestedTypes,
            platforms = platforms,
            clients = clients,
            libraries = libraries,
        )
    }

    for (partial in listOfNotNull(split.partialStart, split.partialEnd)) {
        foldPartialMonthlyDimensionsSql(
            jdbc = jdbc,
            scope = scope,
            partial = partial,
            includeLibraries = includeLibraries,
            includeClients = includeClients,
            platforms = platforms,
            clients = clients,
            libraries = libraries,
        )
    }

    return DailyDimensionStatsRollup(
        platforms = platforms.mapValues { (_, v) -> DimensionCountDuration(v[0], v[1]) },
        clients = clients.mapValues { (_, v) -> DimensionCountDuration(v[0], v[1]) },
        libraries = libraries.mapValues { (_, v) -> DimensionCountDuration(v[0], v[1]) },
    )
}

@Suppress("LongParameterList")
private fun queryMonthlyDimensionsSql(
    jdbc: Connection,
    cast: String,
    scope: StatsQueryScope,
    split: MonthlyRangeSplit,
    requestedTypes: List<String>,
    platforms: MutableMap<String, LongArray>,
    clients: MutableMap<String, LongArray>,
    libraries: MutableMap<Pair<String, String?>, LongArray>,
) {
    val clauses = mutableListOf<String>()
    val params = mutableListOf<Any>()
    scope.serverId?.let {
        clauses += "server_id = ?"
        params += it
    }
    appendUserFilter(clauses, params, scope.userIds)
    split.fullFromMonth?.let {
        clauses += "utc_month >= ?"
        params += it
    }
    split.fullToMonth?.let {
        clauses += "utc_month <= ?"
        params += it
    }
    if (requestedTypes.size == 1) {
        clauses += "dimension_type = ?"
        params += requestedTypes.single()
    } else {
        clauses += "dimension_type IN (${requestedTypes.joinToString(",") { "?" }})"
        params.addAll(requestedTypes)
    }
    val whereSql = "WHERE ${clauses.joinToString(" AND ")}"
    val sql =
        """
        SELECT dimension_type,
               CASE WHEN dimension_type = '$ROLLUP_DIM_LIBRARY' THEN server_id ELSE '' END,
               dimension_key,
               SUM(play_count)$cast,
               SUM(watch_duration_sec)$cast
        FROM monthly_dimension_rollups
        $whereSql
        GROUP BY dimension_type,
                 CASE WHEN dimension_type = '$ROLLUP_DIM_LIBRARY' THEN server_id ELSE '' END,
                 dimension_key
        """.trimIndent()
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val dimType = rs.getString(1)
                val serverKey = rs.getString(2)
                val dimKey = rs.getString(3)
                val plays = rs.getLong(4)
                val watchSec = rs.getLong(5)
                when (dimType) {
                    ROLLUP_DIM_PLATFORM -> addDimensionCounts(platforms, dimKey, plays, watchSec)
                    ROLLUP_DIM_CLIENT -> addDimensionCounts(clients, dimKey, plays, watchSec)
                    ROLLUP_DIM_LIBRARY -> addDimensionCounts(libraries, serverKey to dimKey.takeIf { it.isNotEmpty() }, plays, watchSec)
                }
            }
        }
    }
}

@Suppress("LongParameterList")
private fun foldPartialMonthlyDimensionsSql(
    jdbc: Connection,
    scope: StatsQueryScope,
    partial: TimeRange,
    includeLibraries: Boolean,
    includeClients: Boolean,
    platforms: MutableMap<String, LongArray>,
    clients: MutableMap<String, LongArray>,
    libraries: MutableMap<Pair<String, String?>, LongArray>,
) {
    val filter = buildHistorySqlFilter(scope.copy(fromMs = partial.fromMs, toMs = partial.toMs))
    val sql =
        "SELECT server_id, library_section_key, player_platform, player_product, player_name, watched_duration_sec " +
            "FROM playback_history ${filter.whereSql}"
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, filter.params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val serverId = rs.getString(1)
                val librarySectionKey = rs.getString(2)
                val playerPlatform = rs.getString(3)
                val playerProduct = rs.getString(4)
                val playerName = rs.getString(5)
                val watchSec = rs.getInt(6).toLong()
                addDimensionCounts(platforms, normalizePlatformKey(playerPlatform, playerProduct, playerName), 1L, watchSec)
                if (includeClients) {
                    addDimensionCounts(clients, normalizeClientKey(playerProduct, playerName), 1L, watchSec)
                }
                if (includeLibraries) {
                    val sectionKey = librarySectionKey?.takeIf { it.isNotBlank() }
                    addDimensionCounts(libraries, serverId to sectionKey, 1L, watchSec)
                }
            }
        }
    }
}

internal fun queryTopMediaRollup(
    tx: JdbcTransaction,
    scope: StatsQueryScope,
    movieMetric: TopMediaSortMetric,
    showMetric: TopMediaSortMetric = movieMetric,
    limit: Int,
): TopMediaStatsRollup {
    val split = splitRangeByUtcMonth(scope.fromMs, scope.toMs)
    if (split.isEmpty) return TopMediaStatsRollup.EMPTY

    val jdbc = tx.connection.connection as Connection
    val cast = bigintCast(jdbc)
    val uniqueMovies: Int
    val uniqueShows: Int
    val movieCandidates: List<RankedMediaKey>
    val showCandidates: List<RankedMediaKey>

    val canUseYearlyRollup =
        scope.userIds == null &&
            limit > 0 &&
            split.isFullMonthsOnly &&
            (split.fullFromMonth == null || Math.floorMod(split.fullFromMonth, MONTHS_PER_YEAR) == 0) &&
            (split.fullToMonth == null || Math.floorMod(split.fullToMonth, MONTHS_PER_YEAR) == MONTHS_PER_YEAR - 1)

    if (canUseYearlyRollup) {
        val ranked =
            queryYearlyRollupsRankedSql(
                jdbc = jdbc,
                cast = cast,
                serverId = scope.serverId,
                fromYear = split.fullFromMonth?.let { Math.floorDiv(it, MONTHS_PER_YEAR) },
                toYear = split.fullToMonth?.let { Math.floorDiv(it, MONTHS_PER_YEAR) },
                movieMetric = movieMetric,
                showMetric = showMetric,
                limit = limit,
            )
        uniqueMovies = ranked.uniqueMoviesCount
        uniqueShows = ranked.uniqueShowsCount
        movieCandidates = ranked.movies
        showCandidates = ranked.shows
    } else if (split.isFullMonthsOnly && limit > 0) {
        val ranked =
            queryMonthlyRollupsRankedSql(
                jdbc = jdbc,
                cast = cast,
                serverId = scope.serverId,
                userIds = scope.userIds,
                fromMonth = split.fullFromMonth,
                toMonth = split.fullToMonth,
                movieMetric = movieMetric,
                showMetric = showMetric,
                limit = limit,
            )
        uniqueMovies = ranked.uniqueMoviesCount
        uniqueShows = ranked.uniqueShowsCount
        movieCandidates = ranked.movies
        showCandidates = ranked.shows
    } else {
        val movieTotals = HashMap<String, LongArray>()
        val showTotals = HashMap<String, LongArray>()
        if (split.hasFullMonths) {
            foldFullMonthlyMediaSql(jdbc, cast, scope, split, movieTotals, showTotals)
        }
        for (partial in listOfNotNull(split.partialStart, split.partialEnd)) {
            foldPartialMonthlyMediaSql(jdbc, cast, scope, partial, movieTotals, showTotals)
        }
        uniqueMovies = movieTotals.size
        uniqueShows = showTotals.size
        movieCandidates = selectTopWithTies(movieTotals, movieMetric, limit)
        showCandidates = selectTopWithTies(showTotals, showMetric, limit)
    }

    val topMovies =
        if (movieCandidates.isEmpty()) {
            emptyList()
        } else {
            val metaByKey = lookupLatestRatingKeyMetadata(jdbc, scope, movieCandidates.map { it.key }, mediaTypeLower = "movie")
            movieCandidates
                .mapNotNull { candidate ->
                    val meta = metaByKey[candidate.key] ?: return@mapNotNull null
                    TopMediaRollupCandidate(
                        ratingKey = candidate.key,
                        title = meta.title,
                        playCount = candidate.playCount,
                        watchDurationSec = candidate.watchDurationSec,
                        thumbPath = meta.thumbPath,
                        serverId = meta.serverId,
                    )
                }.sortedWith(topCandidateComparator(movieMetric))
                .take(limit)
        }

    val topShows =
        if (showCandidates.isEmpty()) {
            emptyList()
        } else {
            val metaByKey = lookupLatestShowMetadata(jdbc, scope, showCandidates.map { it.key })
            showCandidates
                .mapNotNull { candidate ->
                    val meta = metaByKey[candidate.key] ?: return@mapNotNull null
                    val resolvedRatingKey = meta.thumbRatingKey ?: meta.ratingKey
                    val resolvedServerId = if (meta.thumbRatingKey != null) meta.thumbServerId ?: meta.serverId else meta.serverId
                    TopMediaRollupCandidate(
                        ratingKey = resolvedRatingKey,
                        title = meta.title,
                        playCount = candidate.playCount,
                        watchDurationSec = candidate.watchDurationSec,
                        thumbPath = meta.thumbPath,
                        serverId = resolvedServerId,
                    )
                }.sortedWith(topCandidateComparator(showMetric))
                .take(limit)
        }

    return TopMediaStatsRollup(
        uniqueMoviesCount = uniqueMovies,
        uniqueShowsCount = uniqueShows,
        topMovies = topMovies,
        topShows = topShows,
    )
}

internal fun queryMostRewatched(
    tx: JdbcTransaction,
    scope: StatsQueryScope,
    metric: TopMediaSortMetric,
    limit: Int,
): List<RewatchedMediaRollupCandidate> {
    if (limit <= 0) return emptyList()
    if (scope.fromMs != null && scope.toMs != null && scope.fromMs > scope.toMs) return emptyList()

    val jdbc = tx.connection.connection as Connection
    val filter = buildHistorySqlFilter(scope)
    val orderSql =
        when (metric) {
            TopMediaSortMetric.PLAYS -> "pc DESC, wd DESC"
            TopMediaSortMetric.DURATION -> "wd DESC, pc DESC"
        }
    val sql =
        """
        WITH agg AS (
            SELECT rating_key, COUNT(*) AS pc, SUM(watched_duration_sec) AS wd
            FROM playback_history
            ${filter.whereSql}
            GROUP BY rating_key
            HAVING COUNT(*) >= 2
        ),
        ranked AS (
            SELECT rating_key, pc, wd, RANK() OVER (ORDER BY $orderSql) AS rnk
            FROM agg
        )
        SELECT rating_key, pc, wd
        FROM ranked
        WHERE rnk <= ?
        """.trimIndent()

    val candidates = ArrayList<RankedMediaKey>()
    jdbc.prepareStatement(sql).use { stmt ->
        val idx = bindParams(stmt, filter.params, startIndex = 1)
        stmt.setInt(idx, limit)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                candidates +=
                    RankedMediaKey(
                        key = rs.getString(1),
                        playCount = rs.getLong(2),
                        watchDurationSec = rs.getLong(3),
                    )
            }
        }
    }
    if (candidates.isEmpty()) return emptyList()

    val metaByKey = lookupLatestRatingKeyMetadata(jdbc, scope, candidates.map { it.key }, mediaTypeLower = null)
    return candidates
        .mapNotNull { candidate ->
            val meta = metaByKey[candidate.key] ?: return@mapNotNull null
            RewatchedMediaRollupCandidate(
                ratingKey = candidate.key,
                mediaType = meta.mediaType,
                title = meta.title,
                grandparentTitle = meta.grandparentTitle,
                playCount = candidate.playCount,
                watchDurationSec = candidate.watchDurationSec,
                thumbPath = meta.thumbPath,
                serverId = meta.serverId,
            )
        }.sortedWith(rewatchedCandidateComparator(metric))
        .take(limit)
}

private data class RankedMediaRollupResult(
    val uniqueMoviesCount: Int,
    val uniqueShowsCount: Int,
    val movies: List<RankedMediaKey>,
    val shows: List<RankedMediaKey>,
)

@Suppress("LongParameterList")
private fun queryYearlyRollupsRankedSql(
    jdbc: Connection,
    cast: String,
    serverId: String?,
    fromYear: Int?,
    toYear: Int?,
    movieMetric: TopMediaSortMetric,
    showMetric: TopMediaSortMetric,
    limit: Int,
): RankedMediaRollupResult {
    val clauses = mutableListOf<String>()
    val params = mutableListOf<Any>()
    serverId?.let {
        clauses += "server_id = ?"
        params += it
    }
    fromYear?.let {
        clauses += "utc_year >= ?"
        params += it
    }
    toYear?.let {
        clauses += "utc_year <= ?"
        params += it
    }
    val whereSql = if (clauses.isEmpty()) "" else "WHERE ${clauses.joinToString(" AND ")}"
    return executeRankedMediaRollupQuery(jdbc, cast, "yearly_media_rollups", whereSql, params, movieMetric, showMetric, limit)
}

@Suppress("LongParameterList")
private fun queryMonthlyRollupsRankedSql(
    jdbc: Connection,
    cast: String,
    serverId: String?,
    userIds: Set<String>?,
    fromMonth: Int?,
    toMonth: Int?,
    movieMetric: TopMediaSortMetric,
    showMetric: TopMediaSortMetric,
    limit: Int,
): RankedMediaRollupResult {
    val tableName = if (userIds == null) "server_monthly_media_rollups" else "monthly_media_rollups"
    val filter = buildMonthlyRollupSqlFilter(serverId, userIds, fromMonth, toMonth)
    return executeRankedMediaRollupQuery(jdbc, cast, tableName, filter.whereSql, filter.params, movieMetric, showMetric, limit)
}

@Suppress("LongParameterList")
private fun executeRankedMediaRollupQuery(
    jdbc: Connection,
    cast: String,
    tableName: String,
    whereSql: String,
    params: List<Any>,
    movieMetric: TopMediaSortMetric,
    showMetric: TopMediaSortMetric,
    limit: Int,
): RankedMediaRollupResult {
    val orderSql =
        if (movieMetric == showMetric) {
            when (movieMetric) {
                TopMediaSortMetric.PLAYS -> "pc DESC, wd DESC"
                TopMediaSortMetric.DURATION -> "wd DESC, pc DESC"
            }
        } else {
            val primaryExpr =
                when (movieMetric) {
                    TopMediaSortMetric.PLAYS -> "CASE WHEN media_type = 'movie' THEN pc ELSE wd END"
                    TopMediaSortMetric.DURATION -> "CASE WHEN media_type = 'movie' THEN wd ELSE pc END"
                }
            val secondaryExpr =
                when (movieMetric) {
                    TopMediaSortMetric.PLAYS -> "CASE WHEN media_type = 'movie' THEN wd ELSE pc END"
                    TopMediaSortMetric.DURATION -> "CASE WHEN media_type = 'movie' THEN pc ELSE wd END"
                }
            "$primaryExpr DESC, $secondaryExpr DESC"
        }
    val sql =
        """
        WITH agg AS (
            SELECT media_type, media_key, SUM(play_count)$cast AS pc, SUM(watch_duration_sec)$cast AS wd
            FROM $tableName
            $whereSql
            GROUP BY media_type, media_key
        ),
        ranked AS (
            SELECT media_type, media_key, pc, wd,
                   COUNT(*) OVER (PARTITION BY media_type) AS unique_count,
                   RANK() OVER (PARTITION BY media_type ORDER BY $orderSql) AS rnk
            FROM agg
        )
        SELECT media_type, media_key, pc, wd, unique_count
        FROM ranked
        WHERE rnk <= ?
        """.trimIndent()

    var uniqueMovies = 0
    var uniqueShows = 0
    val movies = ArrayList<RankedMediaKey>()
    val shows = ArrayList<RankedMediaKey>()
    jdbc.prepareStatement(sql).use { stmt ->
        val idx = bindParams(stmt, params, startIndex = 1)
        stmt.setInt(idx, limit)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val mediaType = rs.getString(1)
                val entry = RankedMediaKey(rs.getString(2), rs.getLong(3), rs.getLong(4))
                val uniqueCount = rs.getInt(5)
                if (mediaType == "movie") {
                    uniqueMovies = uniqueCount
                    movies += entry
                } else {
                    uniqueShows = uniqueCount
                    shows += entry
                }
            }
        }
    }
    return RankedMediaRollupResult(uniqueMovies, uniqueShows, movies, shows)
}

@Suppress("LongParameterList")
private fun foldFullMonthlyMediaSql(
    jdbc: Connection,
    cast: String,
    scope: StatsQueryScope,
    split: MonthlyRangeSplit,
    movieTotals: MutableMap<String, LongArray>,
    showTotals: MutableMap<String, LongArray>,
) {
    val tableName = if (scope.userIds == null) "server_monthly_media_rollups" else "monthly_media_rollups"
    val filter = buildMonthlyRollupSqlFilter(scope.serverId, scope.userIds, split.fullFromMonth, split.fullToMonth)
    val sql =
        "SELECT media_type, media_key, SUM(play_count)$cast, SUM(watch_duration_sec)$cast " +
            "FROM $tableName ${filter.whereSql} GROUP BY media_type, media_key"
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, filter.params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val target = if (rs.getString(1) == "movie") movieTotals else showTotals
                addDimensionCounts(target, rs.getString(2), rs.getLong(3), rs.getLong(4))
            }
        }
    }
}

@Suppress("LongParameterList")
private fun foldPartialMonthlyMediaSql(
    jdbc: Connection,
    cast: String,
    scope: StatsQueryScope,
    partial: TimeRange,
    movieTotals: MutableMap<String, LongArray>,
    showTotals: MutableMap<String, LongArray>,
) {
    val filter = buildHistorySqlFilter(scope.copy(fromMs = partial.fromMs, toMs = partial.toMs))
    val sql =
        "SELECT media_type, rating_key, grandparent_title, title, COUNT(*), SUM(watched_duration_sec)$cast " +
            "FROM playback_history ${filter.whereSql} " +
            "GROUP BY media_type, rating_key, grandparent_title, title"
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, filter.params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val mediaType = rs.getString(1)
                val ratingKey = rs.getString(2)
                val grandparentTitle = rs.getString(3)
                val title = rs.getString(4)
                val plays = rs.getLong(5)
                val watchSec = rs.getLong(6)
                if (mediaType.equals("movie", ignoreCase = true)) {
                    addDimensionCounts(movieTotals, ratingKey, plays, watchSec)
                } else if (mediaType.equals("episode", ignoreCase = true)) {
                    addDimensionCounts(showTotals, normalizeShowKey(grandparentTitle, title), plays, watchSec)
                }
            }
        }
    }
}

private fun lookupLatestRatingKeyMetadata(
    jdbc: Connection,
    scope: StatsQueryScope,
    ratingKeys: List<String>,
    mediaTypeLower: String?,
): Map<String, LatestPlayMeta> {
    if (ratingKeys.isEmpty()) return emptyMap()
    val clauses = mutableListOf("rating_key = ?")
    val baseParams = mutableListOf<Any>()
    if (mediaTypeLower != null) {
        clauses += "LOWER(media_type) = ?"
        baseParams += mediaTypeLower
    }
    appendHistoryScopeClauses(clauses, baseParams, scope)
    val baseWhere = clauses.joinToString(" AND ")

    val result = HashMap<String, LatestPlayMeta>(ratingKeys.size)
    if (isPostgresConnection(jdbc)) {
        lookupLatestRatingKeysLateralPg(jdbc, ratingKeys, mediaTypeLower, scope, result)
    } else {
        lookupLatestRatingKeysPerKey(jdbc, baseWhere, baseParams, ratingKeys, result)
    }
    fillMissingThumbs(jdbc, baseWhere, baseParams, result.entries.filter { it.value.thumbPath == null }.map { it.key }, result)
    return result
}

private fun lookupLatestRatingKeysPerKey(
    jdbc: Connection,
    baseWhere: String,
    baseParams: List<Any>,
    ratingKeys: List<String>,
    result: MutableMap<String, LatestPlayMeta>,
) {
    val latestSql =
        "SELECT server_id, rating_key, media_type, title, grandparent_title, thumb_path " +
            "FROM playback_history WHERE $baseWhere ORDER BY stopped_at_ms DESC, id DESC LIMIT 1"
    jdbc.prepareStatement(latestSql).use { latestStmt ->
        for (ratingKey in ratingKeys) {
            latestStmt.setString(1, ratingKey)
            bindParams(latestStmt, baseParams, startIndex = 2)
            latestStmt.executeQuery().use { rs ->
                if (rs.next()) {
                    val sid = rs.getString(1)
                    val rk = rs.getString(2)
                    val thumb = rs.getString(6)?.takeIf { it.isNotBlank() }
                    result[ratingKey] =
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

private fun fillMissingThumbs(
    jdbc: Connection,
    baseWhere: String,
    baseParams: List<Any>,
    missingKeys: List<String>,
    result: MutableMap<String, LatestPlayMeta>,
) {
    if (missingKeys.isEmpty()) return
    val thumbSql =
        "SELECT server_id, rating_key, thumb_path " +
            "FROM playback_history WHERE $baseWhere AND $NON_BLANK_THUMB_SQL ORDER BY stopped_at_ms DESC, id DESC"
    jdbc.prepareStatement(thumbSql).use { thumbStmt ->
        for (key in missingKeys) {
            thumbStmt.setString(1, key)
            bindParams(thumbStmt, baseParams, startIndex = 2)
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

private fun lookupLatestRatingKeysLateralPg(
    jdbc: Connection,
    ratingKeys: List<String>,
    mediaTypeLower: String?,
    scope: StatsQueryScope,
    result: MutableMap<String, LatestPlayMeta>,
) {
    val clauses = mutableListOf("p.rating_key = k.key")
    val params = mutableListOf<Any>()
    if (mediaTypeLower != null) {
        clauses += "LOWER(p.media_type) = ?"
        params += mediaTypeLower
    }
    appendHistoryScopeClauses(clauses, params, scope, prefix = "p.")
    val sql =
        """
        SELECT k.key, latest.server_id, latest.rating_key, latest.media_type, latest.title, latest.grandparent_title, latest.thumb_path
        FROM UNNEST(?::text[]) AS k(key)
        CROSS JOIN LATERAL (
            SELECT p.server_id, p.rating_key, p.media_type, p.title, p.grandparent_title, p.thumb_path
            FROM playback_history p
            WHERE ${clauses.joinToString(" AND ")}
            ORDER BY p.stopped_at_ms DESC, p.id DESC
            LIMIT 1
        ) latest
        """.trimIndent()
    val pgArray = jdbc.createArrayOf("text", ratingKeys.toTypedArray())
    try {
        jdbc.prepareStatement(sql).use { stmt ->
            stmt.setArray(1, pgArray)
            bindParams(stmt, params, startIndex = 2)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    val key = rs.getString(1)
                    val sid = rs.getString(2)
                    val rk = rs.getString(3)
                    val thumb = rs.getString(7)?.takeIf { it.isNotBlank() }
                    result[key] =
                        LatestPlayMeta(
                            serverId = sid,
                            ratingKey = rk,
                            mediaType = rs.getString(4),
                            title = rs.getString(5),
                            grandparentTitle = rs.getString(6),
                            thumbServerId = if (thumb != null) sid else null,
                            thumbRatingKey = if (thumb != null) rk else null,
                            thumbPath = thumb,
                        )
                }
            }
        }
    } finally {
        pgArray.free()
    }
}

private fun lookupLatestShowMetadata(
    jdbc: Connection,
    scope: StatsQueryScope,
    showKeys: List<String>,
): Map<String, LatestPlayMeta> {
    if (showKeys.isEmpty()) return emptyMap()
    val asciiKeys = ArrayList<String>()
    val fallbackKeys = LinkedHashSet<String>()
    for (key in showKeys) {
        if (key.all { it.code <= ASCII_MAX }) asciiKeys += key else fallbackKeys += key
    }

    val result = HashMap<String, LatestPlayMeta>(showKeys.size)
    if (asciiKeys.isNotEmpty()) {
        val clauses = mutableListOf("LOWER(media_type) = 'episode'", "$SHOW_KEY_SQL_EXPR = ?")
        val baseParams = mutableListOf<Any>()
        appendHistoryScopeClauses(clauses, baseParams, scope)
        val baseWhere = clauses.joinToString(" AND ")

        if (isPostgresConnection(jdbc)) {
            lookupLatestShowsLateralPg(jdbc, asciiKeys, scope, result)
        } else {
            lookupLatestShowsPerKey(jdbc, baseWhere, baseParams, asciiKeys, result)
        }
        asciiKeys.filterTo(fallbackKeys) { it !in result }
        val missingThumbs = asciiKeys.filter { key -> result[key]?.let { it.thumbPath == null } == true }
        fillMissingThumbs(jdbc, baseWhere, baseParams, missingThumbs, result)
    }

    if (fallbackKeys.isNotEmpty()) {
        lookupShowMetadataKotlinFallback(scope, fallbackKeys, result)
    }
    return result
}

private fun lookupLatestShowsPerKey(
    jdbc: Connection,
    baseWhere: String,
    baseParams: List<Any>,
    showKeys: List<String>,
    result: MutableMap<String, LatestPlayMeta>,
) {
    val latestSql =
        "SELECT server_id, rating_key, media_type, title, grandparent_title, thumb_path " +
            "FROM playback_history WHERE $baseWhere ORDER BY stopped_at_ms DESC, id DESC LIMIT 1"
    jdbc.prepareStatement(latestSql).use { latestStmt ->
        for (showKey in showKeys) {
            latestStmt.setString(1, showKey)
            bindParams(latestStmt, baseParams, startIndex = 2)
            latestStmt.executeQuery().use { rs ->
                if (rs.next()) {
                    val sid = rs.getString(1)
                    val rk = rs.getString(2)
                    val rawTitle = rs.getString(4)
                    val gp = rs.getString(5)
                    val thumb = rs.getString(6)?.takeIf { it.isNotBlank() }
                    result[showKey] =
                        LatestPlayMeta(
                            serverId = sid,
                            ratingKey = rk,
                            mediaType = rs.getString(3),
                            title = normalizeShowTitle(gp, rawTitle),
                            grandparentTitle = gp,
                            thumbServerId = if (thumb != null) sid else null,
                            thumbRatingKey = if (thumb != null) rk else null,
                            thumbPath = thumb,
                        )
                }
            }
        }
    }
}

private fun lookupLatestShowsLateralPg(
    jdbc: Connection,
    showKeys: List<String>,
    scope: StatsQueryScope,
    result: MutableMap<String, LatestPlayMeta>,
) {
    val clauses =
        mutableListOf(
            "LOWER(p.media_type) = 'episode'",
            "LOWER(COALESCE(NULLIF(TRIM(p.grandparent_title), ''), TRIM(p.title))) = k.key",
        )
    val params = mutableListOf<Any>()
    appendHistoryScopeClauses(clauses, params, scope, prefix = "p.")
    val sql =
        """
        SELECT k.key, latest.server_id, latest.rating_key, latest.media_type, latest.title, latest.grandparent_title, latest.thumb_path
        FROM UNNEST(?::text[]) AS k(key)
        CROSS JOIN LATERAL (
            SELECT p.server_id, p.rating_key, p.media_type, p.title, p.grandparent_title, p.thumb_path
            FROM playback_history p
            WHERE ${clauses.joinToString(" AND ")}
            ORDER BY p.stopped_at_ms DESC, p.id DESC
            LIMIT 1
        ) latest
        """.trimIndent()
    val pgArray = jdbc.createArrayOf("text", showKeys.toTypedArray())
    try {
        jdbc.prepareStatement(sql).use { stmt ->
            stmt.setArray(1, pgArray)
            bindParams(stmt, params, startIndex = 2)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    val key = rs.getString(1)
                    val sid = rs.getString(2)
                    val rk = rs.getString(3)
                    val rawTitle = rs.getString(5)
                    val gp = rs.getString(6)
                    val thumb = rs.getString(7)?.takeIf { it.isNotBlank() }
                    result[key] =
                        LatestPlayMeta(
                            serverId = sid,
                            ratingKey = rk,
                            mediaType = rs.getString(4),
                            title = normalizeShowTitle(gp, rawTitle),
                            grandparentTitle = gp,
                            thumbServerId = if (thumb != null) sid else null,
                            thumbRatingKey = if (thumb != null) rk else null,
                            thumbPath = thumb,
                        )
                }
            }
        }
    } finally {
        pgArray.free()
    }
}

private fun lookupShowMetadataKotlinFallback(
    scope: StatsQueryScope,
    targetShowKeys: Set<String>,
    result: MutableMap<String, LatestPlayMeta>,
) {
    val cond = buildHistoryCondition(scope.serverId, scope.userIds, scope.fromMs, scope.toMs) and
        (PlaybackHistoryTable.mediaType.lowerCase() eq "episode")
    val remainingLatest = HashSet(targetShowKeys)
    val remainingThumb = HashSet(targetShowKeys)

    PlaybackHistoryTable
        .select(
            PlaybackHistoryTable.serverId,
            PlaybackHistoryTable.ratingKey,
            PlaybackHistoryTable.mediaType,
            PlaybackHistoryTable.title,
            PlaybackHistoryTable.grandparentTitle,
            PlaybackHistoryTable.thumbPath,
        ).where { cond }
        .orderBy(PlaybackHistoryTable.stoppedAtMs to SortOrder.DESC, PlaybackHistoryTable.id to SortOrder.DESC)
        .forEach { row ->
            if (remainingLatest.isEmpty() && remainingThumb.isEmpty()) return@forEach
            val rawTitle = row[PlaybackHistoryTable.title]
            val gp = row[PlaybackHistoryTable.grandparentTitle]
            val showKey = normalizeShowKey(gp, rawTitle)
            if (showKey !in targetShowKeys) return@forEach

            val sid = row[PlaybackHistoryTable.serverId]
            val rk = row[PlaybackHistoryTable.ratingKey]
            val thumb = row[PlaybackHistoryTable.thumbPath]?.takeIf { it.isNotBlank() }
            if (remainingLatest.remove(showKey)) {
                result[showKey] =
                    LatestPlayMeta(
                        serverId = sid,
                        ratingKey = rk,
                        mediaType = row[PlaybackHistoryTable.mediaType],
                        title = normalizeShowTitle(gp, rawTitle),
                        grandparentTitle = gp,
                        thumbServerId = if (thumb != null) sid else null,
                        thumbRatingKey = if (thumb != null) rk else null,
                        thumbPath = thumb,
                    )
                if (thumb != null) {
                    remainingThumb.remove(showKey)
                }
            } else if (thumb != null && remainingThumb.remove(showKey)) {
                val existing = result[showKey]
                if (existing != null) {
                    result[showKey] = existing.copy(thumbServerId = sid, thumbRatingKey = rk, thumbPath = thumb)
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

private fun selectTopWithTies(
    totals: Map<String, LongArray>,
    metric: TopMediaSortMetric,
    limit: Int,
): List<RankedMediaKey> {
    if (limit <= 0 || totals.isEmpty()) return emptyList()
    val comparator =
        when (metric) {
            TopMediaSortMetric.PLAYS ->
                compareByDescending<RankedMediaKey> { it.playCount }.thenByDescending { it.watchDurationSec }
            TopMediaSortMetric.DURATION ->
                compareByDescending<RankedMediaKey> { it.watchDurationSec }.thenByDescending { it.playCount }
        }
    val sorted =
        totals.entries
            .map { (key, vals) -> RankedMediaKey(key, vals[0], vals[1]) }
            .sortedWith(comparator)
    if (sorted.size <= limit) return sorted
    val boundary = sorted[limit - 1]
    val result = ArrayList<RankedMediaKey>(limit)
    for (entry in sorted) {
        if (result.size < limit || (entry.playCount == boundary.playCount && entry.watchDurationSec == boundary.watchDurationSec)) {
            result += entry
        } else {
            break
        }
    }
    return result
}

private fun buildDailyRollupSqlFilter(
    serverId: String?,
    userIds: Set<String>?,
    fromDay: Long?,
    toDay: Long?,
): SqlFilterClause {
    val clauses = mutableListOf<String>()
    val params = mutableListOf<Any>()
    serverId?.let {
        clauses += "server_id = ?"
        params += it
    }
    appendUserFilter(clauses, params, userIds)
    fromDay?.let {
        clauses += "utc_day >= ?"
        params += it
    }
    toDay?.let {
        clauses += "utc_day <= ?"
        params += it
    }
    val whereSql = if (clauses.isEmpty()) "" else "WHERE ${clauses.joinToString(" AND ")}"
    return SqlFilterClause(whereSql, params)
}

private fun buildMonthlyRollupSqlFilter(
    serverId: String?,
    userIds: Set<String>?,
    fromMonth: Int?,
    toMonth: Int?,
): SqlFilterClause {
    val clauses = mutableListOf<String>()
    val params = mutableListOf<Any>()
    serverId?.let {
        clauses += "server_id = ?"
        params += it
    }
    appendUserFilter(clauses, params, userIds)
    fromMonth?.let {
        clauses += "utc_month >= ?"
        params += it
    }
    toMonth?.let {
        clauses += "utc_month <= ?"
        params += it
    }
    val whereSql = if (clauses.isEmpty()) "" else "WHERE ${clauses.joinToString(" AND ")}"
    return SqlFilterClause(whereSql, params)
}

private fun buildHistoryCondition(
    serverId: String?,
    userIds: Set<String>?,
    fromMs: Long?,
    toMs: Long?,
): Op<Boolean> {
    val predicates = mutableListOf<Op<Boolean>>()
    serverId?.let { predicates += PlaybackHistoryTable.serverId eq it }
    userIds?.let {
        predicates +=
            if (it.size == 1) {
                PlaybackHistoryTable.userId eq it.single()
            } else {
                PlaybackHistoryTable.userId inList it
            }
    }
    fromMs?.let { predicates += PlaybackHistoryTable.stoppedAtMs greaterEq it }
    toMs?.let { predicates += PlaybackHistoryTable.stoppedAtMs lessEq it }
    return if (predicates.isEmpty()) Op.TRUE else predicates.reduce { acc, next -> acc and next }
}

private fun buildHistorySqlFilter(scope: StatsQueryScope): SqlFilterClause {
    val clauses = mutableListOf<String>()
    val params = mutableListOf<Any>()
    appendHistoryScopeClauses(clauses, params, scope)
    val whereSql = if (clauses.isEmpty()) "" else "WHERE ${clauses.joinToString(" AND ")}"
    return SqlFilterClause(whereSql, params)
}

private fun appendHistoryScopeClauses(
    clauses: MutableList<String>,
    params: MutableList<Any>,
    scope: StatsQueryScope,
    prefix: String = "",
) {
    scope.serverId?.let {
        clauses += "${prefix}server_id = ?"
        params += it
    }
    appendUserFilter(clauses, params, scope.userIds, prefix)
    scope.fromMs?.let {
        clauses += "${prefix}stopped_at_ms >= ?"
        params += it
    }
    scope.toMs?.let {
        clauses += "${prefix}stopped_at_ms <= ?"
        params += it
    }
}

private fun appendUserFilter(
    clauses: MutableList<String>,
    params: MutableList<Any>,
    userIds: Set<String>?,
    prefix: String = "",
) {
    if (userIds == null) return
    if (userIds.size == 1) {
        clauses += "${prefix}user_id = ?"
        params += userIds.single()
    } else {
        val sorted = userIds.sorted()
        clauses += "${prefix}user_id IN (${sorted.joinToString(",") { "?" }})"
        params.addAll(sorted)
    }
}

private fun bindParams(
    stmt: PreparedStatement,
    params: List<Any>,
    startIndex: Int,
): Int {
    var idx = startIndex
    for (param in params) {
        when (param) {
            is String -> stmt.setString(idx++, param)
            is Long -> stmt.setLong(idx++, param)
            is Int -> stmt.setInt(idx++, param)
            is Boolean -> stmt.setBoolean(idx++, param)
            else -> stmt.setObject(idx++, param)
        }
    }
    return idx
}

private fun addDecisionCounts(
    target: MutableMap<Pair<String, Boolean>, LongArray>,
    decision: String,
    hwTranscode: Boolean,
    plays: Long,
    watchSec: Long,
    completed: Long,
    bp: Long,
) {
    val arr = target.getOrPut(decision to hwTranscode) { LongArray(4) }
    arr[0] += plays
    arr[1] += watchSec
    arr[2] += completed
    arr[3] += bp
}

private fun addDailyCounts(
    target: MutableMap<Pair<Long, String?>, LongArray>,
    utcDay: Long,
    userId: String?,
    plays: Long,
    watchSec: Long,
) {
    val arr = target.getOrPut(utcDay to userId) { LongArray(2) }
    arr[0] += plays
    arr[1] += watchSec
}

private fun <K> addDimensionCounts(
    target: MutableMap<K, LongArray>,
    key: K,
    plays: Long,
    watchSec: Long,
) {
    val arr = target.getOrPut(key) { LongArray(2) }
    arr[0] += plays
    arr[1] += watchSec
}

internal fun topCandidateComparator(metric: TopMediaSortMetric): Comparator<TopMediaRollupCandidate> =
    when (metric) {
        TopMediaSortMetric.PLAYS ->
            compareByDescending<TopMediaRollupCandidate> { it.playCount }
                .thenByDescending { it.watchDurationSec }
                .thenBy { it.title.lowercase() }
        TopMediaSortMetric.DURATION ->
            compareByDescending<TopMediaRollupCandidate> { it.watchDurationSec }
                .thenByDescending { it.playCount }
                .thenBy { it.title.lowercase() }
    }

internal fun rewatchedCandidateComparator(metric: TopMediaSortMetric): Comparator<RewatchedMediaRollupCandidate> =
    when (metric) {
        TopMediaSortMetric.PLAYS ->
            compareByDescending<RewatchedMediaRollupCandidate> { it.playCount }
                .thenByDescending { it.watchDurationSec }
                .thenBy { it.title.lowercase() }
        TopMediaSortMetric.DURATION ->
            compareByDescending<RewatchedMediaRollupCandidate> { it.watchDurationSec }
                .thenByDescending { it.playCount }
                .thenBy { it.title.lowercase() }
    }
