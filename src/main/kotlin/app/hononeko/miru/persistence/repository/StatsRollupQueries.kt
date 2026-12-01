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
import app.hononeko.miru.persistence.table.MonthlyMediaRollupsTable
import app.hononeko.miru.persistence.table.PlaybackHistoryTable
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.castTo
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.lowerCase
import org.jetbrains.exposed.v1.core.sum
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
    val ratingKey: String,
    val mediaType: String,
    val title: String,
    val grandparentTitle: String?,
    val thumbRatingKey: String?,
    val thumbPath: String?,
)

private fun isPostgresConnection(jdbc: Connection): Boolean =
    jdbc.metaData.databaseProductName.equals("PostgreSQL", ignoreCase = true)

internal fun queryDailyPlaybackDecisionsFast(
    tx: JdbcTransaction,
    scope: StatsQueryScope,
    split: DailyRangeSplit,
): List<DecisionRollupBucket> {
    val jdbc = tx.connection.connection as Connection
    val filter = buildDailyRollupSqlFilter(scope.serverId, scope.userIds, split.fullFromDay, split.fullToDay)
    val cast = if (isPostgresConnection(jdbc)) "::bigint" else ""
    val sql =
        "SELECT stream_decision, hw_transcode, SUM(play_count)$cast, SUM(watch_duration_sec)$cast, " +
            "SUM(completed_plays)$cast, SUM(completion_percent_bp)$cast " +
            "FROM daily_playback_rollups ${filter.whereSql} GROUP BY stream_decision, hw_transcode"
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

internal fun queryDailyPlaybackBucketsFast(
    tx: JdbcTransaction,
    scope: StatsQueryScope,
    split: DailyRangeSplit,
    includePerDayUsers: Boolean,
): List<DailyUserRollupBucket> {
    val jdbc = tx.connection.connection as Connection
    val filter = buildDailyRollupSqlFilter(scope.serverId, scope.userIds, split.fullFromDay, split.fullToDay)
    val cast = if (isPostgresConnection(jdbc)) "::bigint" else ""
    val sql =
        if (includePerDayUsers) {
            "SELECT utc_day, user_id, SUM(play_count)$cast, SUM(watch_duration_sec)$cast " +
                "FROM daily_playback_rollups ${filter.whereSql} GROUP BY utc_day, user_id"
        } else {
            "SELECT utc_day, SUM(play_count)$cast, SUM(watch_duration_sec)$cast " +
                "FROM daily_playback_rollups ${filter.whereSql} GROUP BY utc_day"
        }
    val results = ArrayList<DailyUserRollupBucket>(if (includePerDayUsers) 1_024 else 384)
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, filter.params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                results +=
                    if (includePerDayUsers) {
                        DailyUserRollupBucket(rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getLong(4))
                    } else {
                        DailyUserRollupBucket(rs.getLong(1), null, rs.getLong(2), rs.getLong(3))
                    }
            }
        }
    }
    return results
}

internal fun queryDailyPlaybackRollup(
    tx: JdbcTransaction,
    scope: StatsQueryScope,
    includePerDayUsers: Boolean,
): DailyPlaybackStatsRollup {
    val split = splitRangeByUtcDay(scope.fromMs, scope.toMs)
    if (split.isEmpty) return DailyPlaybackStatsRollup.EMPTY

    val jdbc = tx.connection.connection as Connection
    if (split.isFullDaysOnly) {
        if (isPostgresConnection(jdbc) && !includePerDayUsers) {
            val decisions = ArrayList<DecisionRollupBucket>(8)
            val daily = ArrayList<DailyUserRollupBucket>(384)
            val filter = buildDailyRollupSqlFilter(scope.serverId, scope.userIds, split.fullFromDay, split.fullToDay)
            queryDailyPlaybackGroupingSetsPgNoUsers(jdbc, filter, decisions, daily)
            return DailyPlaybackStatsRollup(decisions = decisions, dailyBuckets = daily)
        }
        return DailyPlaybackStatsRollup(
            decisions = queryDailyPlaybackDecisionsFast(tx, scope, split),
            dailyBuckets = queryDailyPlaybackBucketsFast(tx, scope, split, includePerDayUsers),
        )
    }

    val decisions = HashMap<Pair<String, Boolean>, LongArray>()
    val daily = HashMap<Pair<Long, String?>, LongArray>()

    if (split.hasFullDays) {
        val filter = buildDailyRollupSqlFilter(scope.serverId, scope.userIds, split.fullFromDay, split.fullToDay)
        queryDailyPlaybackSplitSql(jdbc, filter, includePerDayUsers, decisions, daily)
    }

    for (partial in listOfNotNull(split.partialStart, split.partialEnd)) {
        foldPartialDailyPlayback(
            scope = scope,
            partial = partial,
            includePerDayUsers = includePerDayUsers,
            decisions = decisions,
            daily = daily,
        )
    }

    return DailyPlaybackStatsRollup(
        decisions =
            decisions.entries.map { (key, vals) ->
                DecisionRollupBucket(
                    streamDecision = key.first,
                    hwTranscode = key.second,
                    playCount = vals[0],
                    watchDurationSec = vals[1],
                    completedPlays = vals[2],
                    completionPercentBp = vals[3],
                )
            },
        dailyBuckets =
            daily.entries.map { (key, vals) ->
                DailyUserRollupBucket(
                    utcDay = key.first,
                    userId = key.second,
                    playCount = vals[0],
                    watchDurationSec = vals[1],
                )
            },
    )
}

private fun queryDailyPlaybackGroupingSetsPgNoUsers(
    jdbc: Connection,
    filter: SqlFilterClause,
    decisions: MutableList<DecisionRollupBucket>,
    daily: MutableList<DailyUserRollupBucket>,
) {
    val sql =
        """
        SELECT GROUPING(stream_decision) AS is_daily,
               utc_day, stream_decision, hw_transcode,
               SUM(play_count)::bigint, SUM(watch_duration_sec)::bigint,
               SUM(completed_plays)::bigint, SUM(completion_percent_bp)::bigint
        FROM daily_playback_rollups
        ${filter.whereSql}
        GROUP BY GROUPING SETS ((stream_decision, hw_transcode), (utc_day))
        """.trimIndent()
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, filter.params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                if (rs.getInt(1) == 1) {
                    daily += DailyUserRollupBucket(rs.getLong(2), null, rs.getLong(5), rs.getLong(6))
                } else {
                    decisions +=
                        DecisionRollupBucket(
                            streamDecision = rs.getString(3),
                            hwTranscode = rs.getBoolean(4),
                            playCount = rs.getLong(5),
                            watchDurationSec = rs.getLong(6),
                            completedPlays = rs.getLong(7),
                            completionPercentBp = rs.getLong(8),
                        )
                }
            }
        }
    }
}

private fun queryDailyPlaybackSplitSql(
    jdbc: Connection,
    filter: SqlFilterClause,
    includePerDayUsers: Boolean,
    decisions: MutableMap<Pair<String, Boolean>, LongArray>,
    daily: MutableMap<Pair<Long, String?>, LongArray>,
) {
    val cast = if (isPostgresConnection(jdbc)) "::bigint" else ""
    val decSql =
        "SELECT stream_decision, hw_transcode, SUM(play_count)$cast, SUM(watch_duration_sec)$cast, " +
            "SUM(completed_plays)$cast, SUM(completion_percent_bp)$cast " +
            "FROM daily_playback_rollups ${filter.whereSql} GROUP BY stream_decision, hw_transcode"
    jdbc.prepareStatement(decSql).use { stmt ->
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
    val daySql =
        if (includePerDayUsers) {
            "SELECT utc_day, user_id, SUM(play_count)$cast, SUM(watch_duration_sec)$cast " +
                "FROM daily_playback_rollups ${filter.whereSql} GROUP BY utc_day, user_id"
        } else {
            "SELECT utc_day, SUM(play_count)$cast, SUM(watch_duration_sec)$cast " +
                "FROM daily_playback_rollups ${filter.whereSql} GROUP BY utc_day"
        }
    jdbc.prepareStatement(daySql).use { stmt ->
        bindParams(stmt, filter.params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                if (includePerDayUsers) {
                    addDailyCounts(daily, rs.getLong(1), rs.getString(2), rs.getLong(3), rs.getLong(4))
                } else {
                    addDailyCounts(daily, rs.getLong(1), null, rs.getLong(2), rs.getLong(3))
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
    val split = splitRangeByUtcDay(scope.fromMs, scope.toMs)
    if (split.isEmpty) return DailyDimensionStatsRollup.EMPTY

    val jdbc = tx.connection.connection as Connection
    val platforms = HashMap<String, LongArray>()
    val clients = HashMap<String, LongArray>()
    val libraries = HashMap<Pair<String, String?>, LongArray>()

    if (split.hasFullDays) {
        val filter = buildDailyRollupSqlFilter(scope.serverId, scope.userIds, split.fullFromDay, split.fullToDay)
        if (isPostgresConnection(jdbc) && (includeClients || includeLibraries)) {
            queryDailyDimensionsGroupingSetsPg(jdbc, filter, includeLibraries, includeClients, platforms, clients, libraries)
        } else {
            queryDailyDimensionsSplitSql(jdbc, filter, includeLibraries, includeClients, platforms, clients, libraries)
        }
    }

    for (partial in listOfNotNull(split.partialStart, split.partialEnd)) {
        foldPartialDailyDimensions(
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

private fun queryDailyDimensionsGroupingSetsPg(
    jdbc: Connection,
    filter: SqlFilterClause,
    includeLibraries: Boolean,
    includeClients: Boolean,
    platforms: MutableMap<String, LongArray>,
    clients: MutableMap<String, LongArray>,
    libraries: MutableMap<Pair<String, String?>, LongArray>,
) {
    when {
        includeClients && !includeLibraries ->
            queryPgPlatformAndClientDimensions(jdbc, filter, platforms, clients)
        includeLibraries && !includeClients ->
            queryPgPlatformAndLibraryDimensions(jdbc, filter, platforms, libraries)
        else ->
            queryPgAllDimensions(jdbc, filter, platforms, clients, libraries)
    }
}

private fun queryPgPlatformAndClientDimensions(
    jdbc: Connection,
    filter: SqlFilterClause,
    platforms: MutableMap<String, LongArray>,
    clients: MutableMap<String, LongArray>,
) {
    val sql =
        """
        SELECT GROUPING(player_platform) AS grp, player_platform, client_name,
               SUM(play_count)::bigint, SUM(watch_duration_sec)::bigint
        FROM daily_dimension_rollups
        ${filter.whereSql}
        GROUP BY GROUPING SETS ((player_platform), (client_name))
        """.trimIndent()
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, filter.params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val plays = rs.getLong(4)
                val watchSec = rs.getLong(5)
                if (rs.getInt(1) == 0) {
                    addDimensionCounts(platforms, rs.getString(2), plays, watchSec)
                } else {
                    addDimensionCounts(clients, rs.getString(3), plays, watchSec)
                }
            }
        }
    }
}

private fun queryPgPlatformAndLibraryDimensions(
    jdbc: Connection,
    filter: SqlFilterClause,
    platforms: MutableMap<String, LongArray>,
    libraries: MutableMap<Pair<String, String?>, LongArray>,
) {
    val sql =
        """
        SELECT GROUPING(player_platform) AS grp, player_platform, server_id, library_section_key,
               SUM(play_count)::bigint, SUM(watch_duration_sec)::bigint
        FROM daily_dimension_rollups
        ${filter.whereSql}
        GROUP BY GROUPING SETS ((player_platform), (server_id, library_section_key))
        """.trimIndent()
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, filter.params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val plays = rs.getLong(5)
                val watchSec = rs.getLong(6)
                if (rs.getInt(1) == 0) {
                    addDimensionCounts(platforms, rs.getString(2), plays, watchSec)
                } else {
                    val sectionKey = rs.getString(4).takeIf { it.isNotEmpty() }
                    addDimensionCounts(libraries, rs.getString(3) to sectionKey, plays, watchSec)
                }
            }
        }
    }
}

private fun queryPgAllDimensions(
    jdbc: Connection,
    filter: SqlFilterClause,
    platforms: MutableMap<String, LongArray>,
    clients: MutableMap<String, LongArray>,
    libraries: MutableMap<Pair<String, String?>, LongArray>,
) {
    val sql =
        """
        SELECT GROUPING(player_platform, client_name, server_id) AS grp,
               player_platform, client_name, server_id, library_section_key,
               SUM(play_count)::bigint, SUM(watch_duration_sec)::bigint
        FROM daily_dimension_rollups
        ${filter.whereSql}
        GROUP BY GROUPING SETS ((player_platform), (client_name), (server_id, library_section_key))
        """.trimIndent()
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, filter.params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val grp = rs.getInt(1)
                val plays = rs.getLong(6)
                val watchSec = rs.getLong(7)
                when (grp) {
                    3 -> addDimensionCounts(platforms, rs.getString(2), plays, watchSec)
                    5 -> addDimensionCounts(clients, rs.getString(3), plays, watchSec)
                    6 -> {
                        val sectionKey = rs.getString(5).takeIf { it.isNotEmpty() }
                        addDimensionCounts(libraries, rs.getString(4) to sectionKey, plays, watchSec)
                    }
                }
            }
        }
    }
}

private fun queryDailyDimensionsSplitSql(
    jdbc: Connection,
    filter: SqlFilterClause,
    includeLibraries: Boolean,
    includeClients: Boolean,
    platforms: MutableMap<String, LongArray>,
    clients: MutableMap<String, LongArray>,
    libraries: MutableMap<Pair<String, String?>, LongArray>,
) {
    val platSql =
        "SELECT player_platform, SUM(play_count), SUM(watch_duration_sec) " +
            "FROM daily_dimension_rollups ${filter.whereSql} GROUP BY player_platform"
    jdbc.prepareStatement(platSql).use { stmt ->
        bindParams(stmt, filter.params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                addDimensionCounts(platforms, rs.getString(1), rs.getLong(2), rs.getLong(3))
            }
        }
    }
    if (includeClients) {
        val clientSql =
            "SELECT client_name, SUM(play_count), SUM(watch_duration_sec) " +
                "FROM daily_dimension_rollups ${filter.whereSql} GROUP BY client_name"
        jdbc.prepareStatement(clientSql).use { stmt ->
            bindParams(stmt, filter.params, startIndex = 1)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    addDimensionCounts(clients, rs.getString(1), rs.getLong(2), rs.getLong(3))
                }
            }
        }
    }
    if (includeLibraries) {
        val libSql =
            "SELECT server_id, library_section_key, SUM(play_count), SUM(watch_duration_sec) " +
                "FROM daily_dimension_rollups ${filter.whereSql} GROUP BY server_id, library_section_key"
        jdbc.prepareStatement(libSql).use { stmt ->
            bindParams(stmt, filter.params, startIndex = 1)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    val sectionKey = rs.getString(2).takeIf { it.isNotEmpty() }
                    addDimensionCounts(libraries, rs.getString(1) to sectionKey, rs.getLong(3), rs.getLong(4))
                }
            }
        }
    }
}

internal fun queryTopMediaRollup(
    tx: JdbcTransaction,
    scope: StatsQueryScope,
    metric: TopMediaSortMetric,
    limit: Int,
): TopMediaStatsRollup {
    val split = splitRangeByUtcMonth(scope.fromMs, scope.toMs)
    if (split.isEmpty) return TopMediaStatsRollup.EMPTY

    val jdbc = tx.connection.connection as Connection
    val uniqueMovies: Int
    val uniqueShows: Int
    val movieCandidates: List<RankedMediaKey>
    val showCandidates: List<RankedMediaKey>

    if (split.isFullMonthsOnly && limit > 0) {
        val ranked =
            queryMonthlyRollupsRankedSql(
                jdbc = jdbc,
                serverId = scope.serverId,
                userIds = scope.userIds,
                fromMonth = split.fullFromMonth,
                toMonth = split.fullToMonth,
                metric = metric,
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
            val cond = buildMonthlyMediaCondition(scope.serverId, scope.userIds, split.fullFromMonth, split.fullToMonth)
            val playSum = MonthlyMediaRollupsTable.playCount.sum()
            val watchSum = MonthlyMediaRollupsTable.watchDurationSec.sum()
            MonthlyMediaRollupsTable
                .select(MonthlyMediaRollupsTable.mediaType, MonthlyMediaRollupsTable.mediaKey, playSum, watchSum)
                .where { cond }
                .groupBy(MonthlyMediaRollupsTable.mediaType, MonthlyMediaRollupsTable.mediaKey)
                .forEach { row ->
                    val target = if (row[MonthlyMediaRollupsTable.mediaType] == "movie") movieTotals else showTotals
                    addDimensionCounts(target, row[MonthlyMediaRollupsTable.mediaKey], row[playSum] ?: 0L, row[watchSum] ?: 0L)
                }
        }
        for (partial in listOfNotNull(split.partialStart, split.partialEnd)) {
            foldPartialMonthlyMedia(scope, partial, movieTotals, showTotals)
        }
        uniqueMovies = movieTotals.size
        uniqueShows = showTotals.size
        movieCandidates = selectTopWithTies(movieTotals, metric, limit)
        showCandidates = selectTopWithTies(showTotals, metric, limit)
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
                    )
                }.sortedWith(topCandidateComparator(metric))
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
                    TopMediaRollupCandidate(
                        ratingKey = resolvedRatingKey,
                        title = meta.title,
                        playCount = candidate.playCount,
                        watchDurationSec = candidate.watchDurationSec,
                        thumbPath = meta.thumbPath,
                    )
                }.sortedWith(topCandidateComparator(metric))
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
            )
        }.sortedWith(rewatchedCandidateComparator(metric))
        .take(limit)
}

private data class MonthlyRankedResult(
    val uniqueMoviesCount: Int,
    val uniqueShowsCount: Int,
    val movies: List<RankedMediaKey>,
    val shows: List<RankedMediaKey>,
)

private fun queryMonthlyRollupsRankedSql(
    jdbc: Connection,
    serverId: String?,
    userIds: Set<String>?,
    fromMonth: Int?,
    toMonth: Int?,
    metric: TopMediaSortMetric,
    limit: Int,
): MonthlyRankedResult {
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
    val orderSql =
        when (metric) {
            TopMediaSortMetric.PLAYS -> "pc DESC, wd DESC"
            TopMediaSortMetric.DURATION -> "wd DESC, pc DESC"
        }
    val sql =
        """
        WITH agg AS (
            SELECT media_type, media_key, SUM(play_count) AS pc, SUM(watch_duration_sec) AS wd
            FROM monthly_media_rollups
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
    return MonthlyRankedResult(uniqueMovies, uniqueShows, movies, shows)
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
        "SELECT rating_key, media_type, title, grandparent_title, thumb_path " +
            "FROM playback_history WHERE $baseWhere ORDER BY stopped_at_ms DESC, id DESC LIMIT 1"
    jdbc.prepareStatement(latestSql).use { latestStmt ->
        for (ratingKey in ratingKeys) {
            latestStmt.setString(1, ratingKey)
            bindParams(latestStmt, baseParams, startIndex = 2)
            latestStmt.executeQuery().use { rs ->
                if (rs.next()) {
                    val rk = rs.getString(1)
                    val thumb = rs.getString(5)?.takeIf { it.isNotBlank() }
                    result[ratingKey] =
                        LatestPlayMeta(rk, rs.getString(2), rs.getString(3), rs.getString(4), if (thumb != null) rk else null, thumb)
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
        "SELECT rating_key, thumb_path " +
            "FROM playback_history WHERE $baseWhere AND $NON_BLANK_THUMB_SQL ORDER BY stopped_at_ms DESC, id DESC"
    jdbc.prepareStatement(thumbSql).use { thumbStmt ->
        for (key in missingKeys) {
            thumbStmt.setString(1, key)
            bindParams(thumbStmt, baseParams, startIndex = 2)
            val foundThumb = findFirstNonBlankThumb(thumbStmt)
            if (foundThumb != null) {
                val existing = result.getValue(key)
                result[key] = existing.copy(thumbRatingKey = foundThumb.first, thumbPath = foundThumb.second)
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
        SELECT k.key, latest.rating_key, latest.media_type, latest.title, latest.grandparent_title, latest.thumb_path
        FROM UNNEST(?::text[]) AS k(key)
        CROSS JOIN LATERAL (
            SELECT p.rating_key, p.media_type, p.title, p.grandparent_title, p.thumb_path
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
                    val rk = rs.getString(2)
                    val thumb = rs.getString(6)?.takeIf { it.isNotBlank() }
                    result[key] =
                        LatestPlayMeta(rk, rs.getString(3), rs.getString(4), rs.getString(5), if (thumb != null) rk else null, thumb)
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
        "SELECT rating_key, media_type, title, grandparent_title, thumb_path " +
            "FROM playback_history WHERE $baseWhere ORDER BY stopped_at_ms DESC, id DESC LIMIT 1"
    jdbc.prepareStatement(latestSql).use { latestStmt ->
        for (showKey in showKeys) {
            latestStmt.setString(1, showKey)
            bindParams(latestStmt, baseParams, startIndex = 2)
            latestStmt.executeQuery().use { rs ->
                if (rs.next()) {
                    val rk = rs.getString(1)
                    val rawTitle = rs.getString(3)
                    val gp = rs.getString(4)
                    val thumb = rs.getString(5)?.takeIf { it.isNotBlank() }
                    result[showKey] =
                        LatestPlayMeta(
                            ratingKey = rk,
                            mediaType = rs.getString(2),
                            title = normalizeShowTitle(gp, rawTitle),
                            grandparentTitle = gp,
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
        SELECT k.key, latest.rating_key, latest.media_type, latest.title, latest.grandparent_title, latest.thumb_path
        FROM UNNEST(?::text[]) AS k(key)
        CROSS JOIN LATERAL (
            SELECT p.rating_key, p.media_type, p.title, p.grandparent_title, p.thumb_path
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
                    val rk = rs.getString(2)
                    val rawTitle = rs.getString(4)
                    val gp = rs.getString(5)
                    val thumb = rs.getString(6)?.takeIf { it.isNotBlank() }
                    result[key] =
                        LatestPlayMeta(
                            ratingKey = rk,
                            mediaType = rs.getString(3),
                            title = normalizeShowTitle(gp, rawTitle),
                            grandparentTitle = gp,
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

            val rk = row[PlaybackHistoryTable.ratingKey]
            val thumb = row[PlaybackHistoryTable.thumbPath]?.takeIf { it.isNotBlank() }
            if (remainingLatest.remove(showKey)) {
                result[showKey] =
                    LatestPlayMeta(
                        ratingKey = rk,
                        mediaType = row[PlaybackHistoryTable.mediaType],
                        title = normalizeShowTitle(gp, rawTitle),
                        grandparentTitle = gp,
                        thumbRatingKey = if (thumb != null) rk else null,
                        thumbPath = thumb,
                    )
                if (thumb != null) {
                    remainingThumb.remove(showKey)
                }
            } else if (thumb != null && remainingThumb.remove(showKey)) {
                val existing = result[showKey]
                if (existing != null) {
                    result[showKey] = existing.copy(thumbRatingKey = rk, thumbPath = thumb)
                }
            }
        }
}

private fun findFirstNonBlankThumb(stmt: PreparedStatement): Pair<String, String>? {
    stmt.executeQuery().use { rs ->
        while (rs.next()) {
            val rk = rs.getString(1)
            val thumb = rs.getString(2)
            if (!thumb.isNullOrBlank()) {
                return rk to thumb
            }
        }
    }
    return null
}

private fun foldPartialDailyPlayback(
    scope: StatsQueryScope,
    partial: TimeRange,
    includePerDayUsers: Boolean,
    decisions: MutableMap<Pair<String, Boolean>, LongArray>,
    daily: MutableMap<Pair<Long, String?>, LongArray>,
) {
    val cond = buildHistoryCondition(scope.serverId, scope.userIds, partial.fromMs, partial.toMs)
    PlaybackHistoryTable
        .select(
            PlaybackHistoryTable.stoppedAtMs,
            PlaybackHistoryTable.userId,
            PlaybackHistoryTable.streamDecision,
            PlaybackHistoryTable.hwTranscode,
            PlaybackHistoryTable.watchedDurationSec,
            PlaybackHistoryTable.isWatched,
            PlaybackHistoryTable.completionPercent,
        ).where { cond }
        .forEach { row ->
            val watchSec = row[PlaybackHistoryTable.watchedDurationSec].toLong()
            val completed = if (row[PlaybackHistoryTable.isWatched]) 1L else 0L
            val bp = completionPercentToBp(row[PlaybackHistoryTable.completionPercent])
            addDecisionCounts(
                target = decisions,
                decision = row[PlaybackHistoryTable.streamDecision].lowercase(),
                hwTranscode = row[PlaybackHistoryTable.hwTranscode],
                plays = 1L,
                watchSec = watchSec,
                completed = completed,
                bp = bp,
            )
            addDailyCounts(
                target = daily,
                utcDay = rollupUtcDay(row[PlaybackHistoryTable.stoppedAtMs]),
                userId = if (includePerDayUsers) row[PlaybackHistoryTable.userId] else null,
                plays = 1L,
                watchSec = watchSec,
            )
        }
}

private fun foldPartialDailyDimensions(
    scope: StatsQueryScope,
    partial: TimeRange,
    includeLibraries: Boolean,
    includeClients: Boolean,
    platforms: MutableMap<String, LongArray>,
    clients: MutableMap<String, LongArray>,
    libraries: MutableMap<Pair<String, String?>, LongArray>,
) {
    val cond = buildHistoryCondition(scope.serverId, scope.userIds, partial.fromMs, partial.toMs)
    PlaybackHistoryTable
        .select(
            PlaybackHistoryTable.serverId,
            PlaybackHistoryTable.librarySectionKey,
            PlaybackHistoryTable.playerPlatform,
            PlaybackHistoryTable.playerProduct,
            PlaybackHistoryTable.playerName,
            PlaybackHistoryTable.watchedDurationSec,
        ).where { cond }
        .forEach { row ->
            val watchSec = row[PlaybackHistoryTable.watchedDurationSec].toLong()
            val platformKey = normalizePlatformKey(row[PlaybackHistoryTable.playerPlatform], row[PlaybackHistoryTable.playerProduct])
            addDimensionCounts(platforms, platformKey, 1L, watchSec)
            if (includeClients) {
                val clientKey = normalizeClientKey(row[PlaybackHistoryTable.playerProduct], row[PlaybackHistoryTable.playerName])
                addDimensionCounts(clients, clientKey, 1L, watchSec)
            }
            if (includeLibraries) {
                val sectionKey = row[PlaybackHistoryTable.librarySectionKey]?.takeIf { it.isNotBlank() }
                addDimensionCounts(libraries, row[PlaybackHistoryTable.serverId] to sectionKey, 1L, watchSec)
            }
        }
}

private fun foldPartialMonthlyMedia(
    scope: StatsQueryScope,
    partial: TimeRange,
    movieTotals: MutableMap<String, LongArray>,
    showTotals: MutableMap<String, LongArray>,
) {
    val cond = buildHistoryCondition(scope.serverId, scope.userIds, partial.fromMs, partial.toMs)
    val playCountExpr = PlaybackHistoryTable.id.count()
    val watchSumExpr = PlaybackHistoryTable.watchedDurationSec.castTo(LongColumnType()).sum()
    PlaybackHistoryTable
        .select(
            PlaybackHistoryTable.mediaType,
            PlaybackHistoryTable.ratingKey,
            PlaybackHistoryTable.grandparentTitle,
            PlaybackHistoryTable.title,
            playCountExpr,
            watchSumExpr,
        ).where { cond }
        .groupBy(
            PlaybackHistoryTable.mediaType,
            PlaybackHistoryTable.ratingKey,
            PlaybackHistoryTable.grandparentTitle,
            PlaybackHistoryTable.title,
        ).forEach { row ->
            val mediaType = row[PlaybackHistoryTable.mediaType]
            val plays = row[playCountExpr]
            val watchSec = row[watchSumExpr] ?: 0L
            if (mediaType.equals("movie", ignoreCase = true)) {
                addDimensionCounts(movieTotals, row[PlaybackHistoryTable.ratingKey], plays, watchSec)
            } else if (mediaType.equals("episode", ignoreCase = true)) {
                val showKey = normalizeShowKey(row[PlaybackHistoryTable.grandparentTitle], row[PlaybackHistoryTable.title])
                addDimensionCounts(showTotals, showKey, plays, watchSec)
            }
        }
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

private fun buildMonthlyMediaCondition(
    serverId: String?,
    userIds: Set<String>?,
    fromMonth: Int?,
    toMonth: Int?,
): Op<Boolean> {
    val predicates = mutableListOf<Op<Boolean>>()
    serverId?.let { predicates += MonthlyMediaRollupsTable.serverId eq it }
    userIds?.let {
        predicates +=
            if (it.size == 1) {
                MonthlyMediaRollupsTable.userId eq it.single()
            } else {
                MonthlyMediaRollupsTable.userId inList it
            }
    }
    fromMonth?.let { predicates += MonthlyMediaRollupsTable.utcMonth greaterEq it }
    toMonth?.let { predicates += MonthlyMediaRollupsTable.utcMonth lessEq it }
    return if (predicates.isEmpty()) Op.TRUE else predicates.reduce { acc, next -> acc and next }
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
