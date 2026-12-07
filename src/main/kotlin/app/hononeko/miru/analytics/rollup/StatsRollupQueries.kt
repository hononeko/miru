@file:Suppress("TooManyFunctions")

package app.hononeko.miru.analytics.rollup

import app.hononeko.miru.persistence.model.DailyDimensionStatsRollup
import app.hononeko.miru.persistence.model.DailyPlaybackStatsRollup
import app.hononeko.miru.persistence.model.DailyUserRollupBucket
import app.hononeko.miru.persistence.model.DecisionRollupBucket
import app.hononeko.miru.persistence.model.DimensionCountDuration
import app.hononeko.miru.persistence.model.EffectiveStreamDecision
import app.hononeko.miru.persistence.model.MovieImportDayBucket
import app.hononeko.miru.persistence.model.PersonalMoviePlayRow
import app.hononeko.miru.persistence.model.RewatchedMediaRollupCandidate
import app.hononeko.miru.persistence.model.TopMediaRankingStrategy
import app.hononeko.miru.persistence.model.TopMediaRollupCandidate
import app.hononeko.miru.persistence.model.TopMediaSortMetric
import app.hononeko.miru.persistence.model.TopMediaStatsRollup
import app.hononeko.miru.persistence.model.TopMoviesRankingMode
import app.hononeko.miru.persistence.model.TopMusicStatsRollup
import app.hononeko.miru.persistence.model.TopTrackRollupCandidate
import app.hononeko.miru.persistence.model.classifyStreamDecision
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection
import java.sql.PreparedStatement

private const val SHOW_KEY_SQL_EXPR =
    "LOWER(COALESCE(NULLIF(TRIM(grandparent_title), ''), TRIM(title)))"
private const val NON_BLANK_THUMB_SQL = "thumb_path IS NOT NULL AND TRIM(thumb_path) <> ''"
private const val ASCII_MAX = 127
private const val SECONDS_PER_HOUR = 3_600.0
private const val REWATCH_RATING_KEY_CHUNK_SIZE = 500
private const val MEDIA_DIM_LOOKUP_CHUNK_SIZE = 500
private const val RECENT_META_SCAN_LIMIT = 2_500
private const val RECENT_META_FETCH_SIZE = 250
private const val PERSONAL_VIEWER_KEY = "__personal__"

private fun effMedia(
    col: String,
    p: String = "p",
    m: String = "m",
): String = "CASE WHEN $p.media_dim_id IS NOT NULL THEN $m.$col ELSE $p.$col END"

private fun effDevice(
    col: String,
    p: String = "p",
    d: String = "d",
): String = "CASE WHEN $p.device_dim_id IS NOT NULL THEN $d.$col ELSE $p.$col END"

private fun effProfile(
    col: String,
    p: String = "p",
    s: String = "s",
): String = "CASE WHEN $p.stream_profile_dim_id IS NOT NULL THEN $s.$col ELSE $p.$col END"

private fun hasMissingMediaDimSql(jdbc: Connection): Boolean =
    jdbc.prepareStatement("SELECT 1 FROM playback_history WHERE media_dim_id IS NULL LIMIT 1").use { stmt ->
        stmt.executeQuery().use { rs -> rs.next() }
    }

private fun hasAnyMediaDimSql(jdbc: Connection): Boolean =
    jdbc.prepareStatement("SELECT 1 FROM history_media_dim LIMIT 1").use { stmt ->
        stmt.executeQuery().use { rs -> rs.next() }
    }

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
    val completedPlays: Long = 0L,
    val watchRatioBp: Long = 0L,
    val effectiveCompletions: Long = 0L,
    val uniqueViewers: Int? = null,
    val hybridScore: Double = 0.0,
)

private data class RankedRewatchKey(
    val key: String,
    val isMovie: Boolean,
    val playCount: Long,
    val watchDurationSec: Long,
    val completedPlayCount: Long,
    val rewatchCount: Long,
    val uniqueRewatchers: Int?,
)

internal data class LatestPlayMeta(
    val serverId: String,
    val ratingKey: String,
    val mediaType: String,
    val title: String,
    val grandparentTitle: String?,
    val thumbServerId: String?,
    val thumbRatingKey: String?,
    val thumbPath: String?,
    val year: Int? = null,
)

private fun isPostgresConnection(jdbc: Connection): Boolean =
    jdbc.metaData.databaseProductName.equals("PostgreSQL", ignoreCase = true)

private fun bigintCast(jdbc: Connection): String = if (isPostgresConnection(jdbc)) "::bigint" else ""

private fun watchedTrueSql(jdbc: Connection): String = if (isPostgresConnection(jdbc)) "TRUE" else "1"

internal fun queryDailyPlaybackRollup(
    tx: JdbcTransaction,
    scope: StatsQueryScope,
    includePerDayUsers: Boolean,
    includeDailyBuckets: Boolean = true,
): DailyPlaybackStatsRollup {
    val daySplit = splitRangeByUtcDay(scope.fromMs, scope.toMs)
    if (daySplit.isEmpty) return DailyPlaybackStatsRollup.EMPTY

    val monthSplit = splitRangeByUtcMonth(scope.fromMs, scope.toMs)
    val jdbc = tx.connection.connection as Connection
    val cast = bigintCast(jdbc)

    val decisions = queryDecisionsRollup(jdbc, cast, scope, monthSplit)
    val dailyBuckets =
        if (includeDailyBuckets) {
            queryDailyBucketsRollup(jdbc, cast, scope, daySplit, includePerDayUsers)
        } else {
            emptyList()
        }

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
    val filter = buildHistorySqlFilter(scope.copy(fromMs = partial.fromMs, toMs = partial.toMs), prefix = "p.")
    val sql =
        "SELECT ${effProfile("stream_decision")}, ${effProfile("video_decision")}, " +
            "${effProfile("audio_decision")}, ${effProfile("hw_transcode")}, ${effProfile("media_type")}, " +
            "p.watched_duration_sec, p.is_watched, p.completion_percent " +
            "FROM playback_history p " +
            "LEFT JOIN history_stream_profile_dim s ON s.id = p.stream_profile_dim_id " +
            filter.whereSql
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, filter.params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val effective =
                    classifyStreamDecision(
                        streamDecision = rs.getString(1),
                        videoDecision = rs.getString(2),
                        audioDecision = rs.getString(3),
                        hwTranscode = rs.getBoolean(4),
                        mediaType = rs.getString(5),
                    )
                val watchSec = rs.getInt(6).toLong()
                val completed = if (rs.getBoolean(7)) 1L else 0L
                val bp = completionPercentToBp(rs.getDouble(8))
                addDecisionCounts(
                    target = decisions,
                    decision = effective.rollupKey,
                    hwTranscode = effective == EffectiveStreamDecision.HW_TRANSCODE,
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
    includePlayerPlatforms: Boolean = false,
): DailyDimensionStatsRollup {
    val split = splitRangeByUtcMonth(scope.fromMs, scope.toMs)
    if (split.isEmpty) return DailyDimensionStatsRollup.EMPTY

    val jdbc = tx.connection.connection as Connection
    val cast = bigintCast(jdbc)
    val platforms = HashMap<String, LongArray>()
    val clients = HashMap<String, LongArray>()
    val libraries = HashMap<Pair<String, String?>, LongArray>()
    val playerPlatforms = HashMap<Pair<String, String?>, LongArray>()

    if (split.hasFullMonths) {
        val requestedTypes =
            buildList(4) {
                add(ROLLUP_DIM_PLATFORM)
                if (includeClients) add(ROLLUP_DIM_CLIENT)
                if (includeLibraries) add(ROLLUP_DIM_LIBRARY)
                if (includePlayerPlatforms) add(ROLLUP_DIM_PLAYER_PLATFORM)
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
            playerPlatforms = playerPlatforms,
        )
    }

    for (partial in listOfNotNull(split.partialStart, split.partialEnd)) {
        foldPartialMonthlyDimensionsSql(
            jdbc = jdbc,
            scope = scope,
            partial = partial,
            includeLibraries = includeLibraries,
            includeClients = includeClients,
            includePlayerPlatforms = includePlayerPlatforms,
            platforms = platforms,
            clients = clients,
            libraries = libraries,
            playerPlatforms = playerPlatforms,
        )
    }

    return DailyDimensionStatsRollup(
        platforms = platforms.mapValues { (_, v) -> DimensionCountDuration(v[0], v[1]) },
        clients = clients.mapValues { (_, v) -> DimensionCountDuration(v[0], v[1]) },
        libraries = libraries.mapValues { (_, v) -> DimensionCountDuration(v[0], v[1]) },
        playerPlatforms = playerPlatforms.mapValues { (_, v) -> DimensionCountDuration(v[0], v[1]) },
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
    playerPlatforms: MutableMap<Pair<String, String?>, LongArray>,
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
                    ROLLUP_DIM_PLAYER_PLATFORM -> addDimensionCounts(playerPlatforms, parsePlayerPlatformKey(dimKey), plays, watchSec)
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
    includePlayerPlatforms: Boolean,
    platforms: MutableMap<String, LongArray>,
    clients: MutableMap<String, LongArray>,
    libraries: MutableMap<Pair<String, String?>, LongArray>,
    playerPlatforms: MutableMap<Pair<String, String?>, LongArray>,
) {
    val filter = buildHistorySqlFilter(scope.copy(fromMs = partial.fromMs, toMs = partial.toMs), prefix = "p.")
    val sql =
        "SELECT p.server_id, ${effMedia("library_section_key")}, " +
            "${effDevice("player_platform")}, ${effDevice("player_product")}, ${effDevice("player_name")}, " +
            "p.watched_duration_sec " +
            "FROM playback_history p " +
            "LEFT JOIN history_media_dim m ON m.id = p.media_dim_id " +
            "LEFT JOIN history_device_dim d ON d.id = p.device_dim_id " +
            filter.whereSql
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
                if (includePlayerPlatforms) {
                    val pairKey = parsePlayerPlatformKey(normalizePlayerPlatformKey(playerPlatform, playerProduct, playerName))
                    addDimensionCounts(playerPlatforms, pairKey, 1L, watchSec)
                }
            }
        }
    }
}

@Suppress("LongParameterList")
internal fun queryTopMediaRollup(
    tx: JdbcTransaction,
    scope: StatsQueryScope,
    movieMetric: TopMediaSortMetric,
    showMetric: TopMediaSortMetric = movieMetric,
    limit: Int,
    rankingStrategy: TopMediaRankingStrategy = TopMediaRankingStrategy.OVERVIEW,
    watchedThresholdPercent: Int = DEFAULT_WATCHED_THRESHOLD_PERCENT,
): TopMediaStatsRollup {
    val split = splitRangeByUtcMonth(scope.fromMs, scope.toMs)
    if (split.isEmpty) return TopMediaStatsRollup.EMPTY

    val jdbc = tx.connection.connection as Connection
    val cast = bigintCast(jdbc)
    val ranked =
        when (rankingStrategy) {
            TopMediaRankingStrategy.OVERVIEW ->
                queryTopMediaOverview(jdbc, cast, scope, split, movieMetric, showMetric, limit, watchedThresholdPercent)
            TopMediaRankingStrategy.WRAPPED ->
                if (scope.userIds != null) {
                    queryTopMediaWrappedPersonal(jdbc, cast, scope, split, showMetric, limit, watchedThresholdPercent)
                } else {
                    queryTopMediaWrappedServerWide(jdbc, cast, scope, split, showMetric, limit, watchedThresholdPercent)
                }
        }

    val topMovies = resolveMovieCandidates(jdbc, scope, ranked.movies, ranked.movieComparator, limit)
    val topShows = resolveShowCandidates(jdbc, scope, ranked.shows, ranked.showComparator, limit)

    return TopMediaStatsRollup(
        uniqueMoviesCount = ranked.uniqueMoviesCount,
        uniqueShowsCount = ranked.uniqueShowsCount,
        topMovies = topMovies,
        topShows = topShows,
        topMoviesRankingMode = ranked.topMoviesRankingMode,
    )
}

private data class RankedTopMediaOutcome(
    val uniqueMoviesCount: Int,
    val uniqueShowsCount: Int,
    val movies: List<RankedMediaKey>,
    val shows: List<RankedMediaKey>,
    val movieComparator: Comparator<Pair<RankedMediaKey, TopMediaRollupCandidate>>,
    val showComparator: Comparator<Pair<RankedMediaKey, TopMediaRollupCandidate>>,
    val topMoviesRankingMode: TopMoviesRankingMode? = null,
)

@Suppress("LongParameterList")
private fun queryTopMediaOverview(
    jdbc: Connection,
    cast: String,
    scope: StatsQueryScope,
    split: MonthlyRangeSplit,
    movieMetric: TopMediaSortMetric,
    showMetric: TopMediaSortMetric,
    limit: Int,
    watchedThresholdPercent: Int,
): RankedTopMediaOutcome {
    val canUseYearlyRollup =
        scope.userIds == null &&
            limit > 0 &&
            split.isFullMonthsOnly &&
            (split.fullFromMonth == null || Math.floorMod(split.fullFromMonth, MONTHS_PER_YEAR) == 0) &&
            (split.fullToMonth == null || Math.floorMod(split.fullToMonth, MONTHS_PER_YEAR) == MONTHS_PER_YEAR - 1)

    val ranked =
        if (canUseYearlyRollup) {
            queryYearlyRollupsRankedSql(
                jdbc = jdbc,
                cast = cast,
                serverId = scope.serverId,
                fromYear = split.fullFromMonth?.let { Math.floorDiv(it, MONTHS_PER_YEAR) },
                toYear = split.fullToMonth?.let { Math.floorDiv(it, MONTHS_PER_YEAR) },
                movieMetric = movieMetric,
                showMetric = showMetric,
                limit = limit,
                watchedThresholdPercent = watchedThresholdPercent,
            )
        } else if (split.isFullMonthsOnly && limit > 0) {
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
                watchedThresholdPercent = watchedThresholdPercent,
            )
        } else {
            val movieTotals = HashMap<String, LongArray>()
            val showTotals = HashMap<String, LongArray>()
            if (split.hasFullMonths) {
                foldFullMonthlyMediaSql(jdbc, cast, scope, split, movieTotals, showTotals)
            }
            for (partial in listOfNotNull(split.partialStart, split.partialEnd)) {
                foldPartialMonthlyMediaSql(jdbc, scope, partial, movieTotals, showTotals)
            }
            RankedMediaRollupResult(
                uniqueMoviesCount = movieTotals.size,
                uniqueShowsCount = showTotals.size,
                movies = selectTopOverviewWithTies(movieTotals, movieMetric, limit, watchedThresholdPercent),
                shows = selectTopOverviewWithTies(showTotals, showMetric, limit, watchedThresholdPercent),
            )
        }
    return RankedTopMediaOutcome(
        uniqueMoviesCount = ranked.uniqueMoviesCount,
        uniqueShowsCount = ranked.uniqueShowsCount,
        movies = ranked.movies,
        shows = ranked.shows,
        movieComparator = compareBy(topCandidateComparator(movieMetric)) { it.second },
        showComparator = compareBy(topCandidateComparator(showMetric)) { it.second },
    )
}

@Suppress("LongParameterList")
private fun queryTopMediaWrappedPersonal(
    jdbc: Connection,
    cast: String,
    scope: StatsQueryScope,
    split: MonthlyRangeSplit,
    showMetric: TopMediaSortMetric,
    limit: Int,
    watchedThresholdPercent: Int,
): RankedTopMediaOutcome {
    val movieTotals = HashMap<String, LongArray>()
    val showTotals = HashMap<String, LongArray>()
    if (split.hasFullMonths) {
        foldFullMonthlyMediaSql(jdbc, cast, scope, split, movieTotals, showTotals)
    }
    for (partial in listOfNotNull(split.partialStart, split.partialEnd)) {
        foldPartialMonthlyMediaSql(jdbc, scope, partial, movieTotals, showTotals)
    }

    val allMovies =
        movieTotals.entries.map { (key, vals) ->
            RankedMediaKey(
                key = key,
                playCount = vals[0],
                watchDurationSec = vals[1],
                completedPlays = vals[2],
                watchRatioBp = vals[3],
                effectiveCompletions = effectiveCompletions(vals[2], vals[3], watchedThresholdPercent),
            )
        }
    val allShows =
        showTotals.entries.map { (key, vals) ->
            RankedMediaKey(
                key = key,
                playCount = vals[0],
                watchDurationSec = vals[1],
                completedPlays = vals[2],
                watchRatioBp = vals[3],
                effectiveCompletions = effectiveCompletions(vals[2], vals[3], watchedThresholdPercent),
            )
        }

    val maxMovieE = allMovies.maxOfOrNull { it.effectiveCompletions } ?: 0L
    val movieMode =
        when {
            allMovies.isEmpty() -> null
            maxMovieE <= 1L -> TopMoviesRankingMode.LONGEST
            else -> TopMoviesRankingMode.WATCHES
        }
    val movieKeyComp = wrappedPersonalMovieKeyComparator(movieMode ?: TopMoviesRankingMode.WATCHES)
    val showKeyComp = wrappedPersonalShowKeyComparator(showMetric)

    return RankedTopMediaOutcome(
        uniqueMoviesCount = allMovies.size,
        uniqueShowsCount = allShows.size,
        movies = selectTopKeysWithTies(allMovies, movieKeyComp, limit),
        shows = selectTopKeysWithTies(allShows, showKeyComp, limit),
        movieComparator =
            compareBy<Pair<RankedMediaKey, TopMediaRollupCandidate>, RankedMediaKey>(movieKeyComp) { it.first }
                .thenBy { it.second.title.lowercase() },
        showComparator =
            compareBy<Pair<RankedMediaKey, TopMediaRollupCandidate>, RankedMediaKey>(showKeyComp) { it.first }
                .thenBy { it.second.title.lowercase() },
        topMoviesRankingMode = movieMode,
    )
}

@Suppress("LongParameterList")
private fun queryTopMediaWrappedServerWide(
    jdbc: Connection,
    cast: String,
    scope: StatsQueryScope,
    split: MonthlyRangeSplit,
    showMetric: TopMediaSortMetric,
    limit: Int,
    watchedThresholdPercent: Int,
): RankedTopMediaOutcome {
    if (split.isFullMonthsOnly && limit > 0) {
        return queryTopMediaWrappedServerWideFullMonthsSql(jdbc, cast, scope, split, showMetric, limit, watchedThresholdPercent)
    }

    val movieByKeyAndViewer = HashMap<String, MutableMap<String, LongArray>>()
    val showByKeyAndViewer = HashMap<String, MutableMap<String, LongArray>>()
    val distinctMovieViewers = HashSet<String>()

    if (split.hasFullMonths) {
        foldFullMonthlyMediaByViewerSql(jdbc, cast, scope, split, movieByKeyAndViewer, showByKeyAndViewer, distinctMovieViewers)
    }
    for (partial in listOfNotNull(split.partialStart, split.partialEnd)) {
        foldPartialMonthlyMediaByViewerSql(jdbc, scope, partial, movieByKeyAndViewer, showByKeyAndViewer, distinctMovieViewers)
    }

    val allMovies =
        movieByKeyAndViewer.entries.map { (key, viewers) ->
            aggregateServerWideMediaKey(
                key = key,
                viewers = viewers,
                isShow = false,
                showMetric = showMetric,
                watchedThresholdPercent = watchedThresholdPercent,
            )
        }
    val allShows =
        showByKeyAndViewer.entries.map { (key, viewers) ->
            aggregateServerWideMediaKey(
                key = key,
                viewers = viewers,
                isShow = true,
                showMetric = showMetric,
                watchedThresholdPercent = watchedThresholdPercent,
            )
        }

    val movieMode =
        when {
            allMovies.isEmpty() -> null
            distinctMovieViewers.size <= 1 -> {
                val maxMovieE = allMovies.maxOfOrNull { it.effectiveCompletions } ?: 0L
                if (maxMovieE <= 1L) TopMoviesRankingMode.LONGEST else TopMoviesRankingMode.WATCHES
            }
            else -> TopMoviesRankingMode.VIEWERS
        }
    val movieKeyComp =
        if (movieMode == TopMoviesRankingMode.VIEWERS) {
            wrappedServerWideMovieKeyComparator()
        } else {
            wrappedPersonalMovieKeyComparator(movieMode ?: TopMoviesRankingMode.WATCHES)
        }
    val showKeyComp = wrappedHybridShowKeyComparator(showMetric)

    return RankedTopMediaOutcome(
        uniqueMoviesCount = allMovies.size,
        uniqueShowsCount = allShows.size,
        movies = selectTopKeysWithTies(allMovies, movieKeyComp, limit),
        shows = selectTopKeysWithTies(allShows, showKeyComp, limit),
        movieComparator =
            compareBy<Pair<RankedMediaKey, TopMediaRollupCandidate>, RankedMediaKey>(movieKeyComp) { it.first }
                .thenBy { it.second.title.lowercase() },
        showComparator =
            compareBy<Pair<RankedMediaKey, TopMediaRollupCandidate>, RankedMediaKey>(showKeyComp) { it.first }
                .thenBy { it.second.title.lowercase() },
        topMoviesRankingMode = movieMode,
    )
}

@Suppress("LongParameterList", "LongMethod")
private fun queryTopMediaWrappedServerWideFullMonthsSql(
    jdbc: Connection,
    cast: String,
    scope: StatsQueryScope,
    split: MonthlyRangeSplit,
    showMetric: TopMediaSortMetric,
    limit: Int,
    watchedThresholdPercent: Int,
): RankedTopMediaOutcome {
    val divisor = effectiveCompletionsDivisor(watchedThresholdPercent)
    val baseClauses = mutableListOf<String>()
    val baseParams = mutableListOf<Any>()
    scope.serverId?.let {
        baseClauses += "r.server_id = ?"
        baseParams += it
    }
    split.fullFromMonth?.let {
        baseClauses += "r.utc_month >= ?"
        baseParams += it
    }
    split.fullToMonth?.let {
        baseClauses += "r.utc_month <= ?"
        baseParams += it
    }

    val movieClauses = listOf("r.media_type = 'movie'") + baseClauses
    val movieWhere = "WHERE ${movieClauses.joinToString(" AND ")}"
    val movieSql =
        """
        WITH per_viewer AS (
            SELECT r.media_key,
                   COALESCE(amu.account_id, r.user_id) AS viewer_id,
                   SUM(r.play_count)$cast AS pc,
                   SUM(r.watch_duration_sec)$cast AS wd,
                   SUM(r.completed_plays)$cast AS cp,
                   SUM(r.watch_ratio_bp)$cast AS wr
            FROM monthly_media_rollups r
            LEFT JOIN auth_account_media_users amu ON amu.media_user_id = r.user_id
            $movieWhere
            GROUP BY r.media_key, COALESCE(amu.account_id, r.user_id)
        ),
        with_e AS (
            SELECT media_key, viewer_id, pc, wd, cp, wr,
                   CASE WHEN cp <= 0 OR wr <= 0 THEN 0
                        WHEN cp < ((wr + $EFFECTIVE_COMPLETIONS_OFFSET_BP) / $divisor) THEN cp
                        ELSE ((wr + $EFFECTIVE_COMPLETIONS_OFFSET_BP) / $divisor)
                   END AS eff
            FROM per_viewer
        ),
        agg AS (
            SELECT media_key,
                   SUM(pc)$cast AS pc,
                   SUM(wd)$cast AS wd,
                   SUM(cp)$cast AS cp,
                   SUM(wr)$cast AS wr,
                   SUM(eff)$cast AS eff,
                   SUM(CASE WHEN eff >= 1 THEN 1 ELSE 0 END) AS uv
            FROM with_e
            GROUP BY media_key
        ),
        meta AS (
            SELECT COUNT(DISTINCT viewer_id) AS total_viewers,
                   (SELECT MAX(eff) FROM agg) AS max_eff,
                   (SELECT COUNT(*) FROM agg) AS unique_movies
            FROM per_viewer
        ),
        ranked AS (
            SELECT a.media_key, a.pc, a.wd, a.cp, a.wr, a.eff, a.uv,
                   m.total_viewers, m.max_eff, m.unique_movies,
                   RANK() OVER (
                       ORDER BY
                           CASE WHEN m.total_viewers > 1 THEN a.uv ELSE 0 END DESC,
                           a.eff DESC,
                           CASE WHEN m.total_viewers <= 1 AND m.max_eff <= 1 THEN a.wd ELSE a.wr END DESC,
                           CASE WHEN m.total_viewers <= 1 AND m.max_eff <= 1 THEN a.wr ELSE a.wd END DESC,
                           a.pc DESC
                   ) AS rnk
            FROM agg a
            CROSS JOIN meta m
        )
        SELECT media_key, pc, wd, cp, wr, eff, uv, total_viewers, max_eff, unique_movies
        FROM ranked
        WHERE rnk <= ?
        """.trimIndent()

    val movieCandidates = ArrayList<RankedMediaKey>()
    var uniqueMovies = 0
    var totalMovieViewers = 0
    var maxMovieEff = 0L
    jdbc.prepareStatement(movieSql).use { stmt ->
        val idx = bindParams(stmt, baseParams, startIndex = 1)
        stmt.setInt(idx, limit)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                movieCandidates +=
                    RankedMediaKey(
                        key = rs.getString(1),
                        playCount = rs.getLong(2),
                        watchDurationSec = rs.getLong(3),
                        completedPlays = rs.getLong(4),
                        watchRatioBp = rs.getLong(5),
                        effectiveCompletions = rs.getLong(6),
                        uniqueViewers = rs.getInt(7),
                    )
                totalMovieViewers = rs.getInt(8)
                maxMovieEff = rs.getLong(9)
                uniqueMovies = rs.getInt(10)
            }
        }
    }

    val showClauses = listOf("r.media_type = 'episode'") + baseClauses
    val showWhere = "WHERE ${showClauses.joinToString(" AND ")}"
    val showSql =
        "SELECT r.media_key, COALESCE(amu.account_id, r.user_id), " +
            "SUM(r.play_count)$cast, SUM(r.watch_duration_sec)$cast, " +
            "SUM(r.completed_plays)$cast, SUM(r.watch_ratio_bp)$cast " +
            "FROM monthly_media_rollups r " +
            "LEFT JOIN auth_account_media_users amu ON amu.media_user_id = r.user_id " +
            "$showWhere GROUP BY r.media_key, COALESCE(amu.account_id, r.user_id)"
    val showByKeyAndViewer = HashMap<String, MutableMap<String, LongArray>>()
    jdbc.prepareStatement(showSql).use { stmt ->
        bindParams(stmt, baseParams, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                addMediaCounts4(
                    target = showByKeyAndViewer.getOrPut(rs.getString(1)) { HashMap() },
                    key = rs.getString(2),
                    plays = rs.getLong(3),
                    watchSec = rs.getLong(4),
                    completed = rs.getLong(5),
                    ratioBp = rs.getLong(6),
                )
            }
        }
    }
    val allShows =
        showByKeyAndViewer.entries.map { (key, viewers) ->
            aggregateServerWideMediaKey(
                key = key,
                viewers = viewers,
                isShow = true,
                showMetric = showMetric,
                watchedThresholdPercent = watchedThresholdPercent,
            )
        }

    val movieMode =
        when {
            uniqueMovies == 0 -> null
            totalMovieViewers <= 1 -> if (maxMovieEff <= 1L) TopMoviesRankingMode.LONGEST else TopMoviesRankingMode.WATCHES
            else -> TopMoviesRankingMode.VIEWERS
        }
    val movieKeyComp =
        if (movieMode == TopMoviesRankingMode.VIEWERS) {
            wrappedServerWideMovieKeyComparator()
        } else {
            wrappedPersonalMovieKeyComparator(movieMode ?: TopMoviesRankingMode.WATCHES)
        }
    val showKeyComp = wrappedHybridShowKeyComparator(showMetric)

    return RankedTopMediaOutcome(
        uniqueMoviesCount = uniqueMovies,
        uniqueShowsCount = allShows.size,
        movies = movieCandidates,
        shows = selectTopKeysWithTies(allShows, showKeyComp, limit),
        movieComparator =
            compareBy<Pair<RankedMediaKey, TopMediaRollupCandidate>, RankedMediaKey>(movieKeyComp) { it.first }
                .thenBy { it.second.title.lowercase() },
        showComparator =
            compareBy<Pair<RankedMediaKey, TopMediaRollupCandidate>, RankedMediaKey>(showKeyComp) { it.first }
                .thenBy { it.second.title.lowercase() },
        topMoviesRankingMode = movieMode,
    )
}

private fun aggregateServerWideMediaKey(
    key: String,
    viewers: Map<String, LongArray>,
    isShow: Boolean,
    showMetric: TopMediaSortMetric,
    watchedThresholdPercent: Int,
): RankedMediaKey {
    var totalPlays = 0L
    var totalWatchSec = 0L
    var totalCompleted = 0L
    var totalRatioBp = 0L
    var totalEffective = 0L
    var uniqueCompletedViewers = 0
    var hybridScore = 0.0
    for (vals in viewers.values) {
        totalPlays += vals[0]
        totalWatchSec += vals[1]
        totalCompleted += vals[2]
        totalRatioBp += vals[3]
        val viewerE = effectiveCompletions(vals[2], vals[3], watchedThresholdPercent)
        totalEffective += viewerE
        if (viewerE >= 1L) {
            uniqueCompletedViewers++
            if (isShow) {
                val weightInput =
                    when (showMetric) {
                        TopMediaSortMetric.PLAYS -> viewerE.toDouble()
                        TopMediaSortMetric.DURATION -> vals[1].toDouble() / SECONDS_PER_HOUR
                    }
                hybridScore += hybridSublinearWeight(weightInput)
            }
        }
    }
    return RankedMediaKey(
        key = key,
        playCount = totalPlays,
        watchDurationSec = totalWatchSec,
        completedPlays = totalCompleted,
        watchRatioBp = totalRatioBp,
        effectiveCompletions = totalEffective,
        uniqueViewers = uniqueCompletedViewers,
        hybridScore = hybridScore,
    )
}

private fun resolveMovieCandidates(
    jdbc: Connection,
    scope: StatsQueryScope,
    candidates: List<RankedMediaKey>,
    comparator: Comparator<Pair<RankedMediaKey, TopMediaRollupCandidate>>,
    limit: Int,
): List<TopMediaRollupCandidate> {
    if (candidates.isEmpty() || limit <= 0) return emptyList()
    val metaByKey = lookupLatestMovieMetadata(jdbc, scope, candidates.map { it.key })
    return candidates
        .mapNotNull { candidate ->
            val meta = metaByKey[candidate.key] ?: return@mapNotNull null
            val (_, parsedYear) = parseMovieKey(candidate.key)
            val resolvedRatingKey = meta.thumbRatingKey ?: meta.ratingKey
            val resolvedServerId = if (meta.thumbRatingKey != null) meta.thumbServerId ?: meta.serverId else meta.serverId
            val resolved =
                TopMediaRollupCandidate(
                    ratingKey = resolvedRatingKey,
                    title = meta.title,
                    playCount = candidate.playCount,
                    watchDurationSec = candidate.watchDurationSec,
                    thumbPath = meta.thumbPath,
                    serverId = resolvedServerId,
                    completedPlayCount = candidate.effectiveCompletions,
                    uniqueViewers = candidate.uniqueViewers,
                    year = meta.year ?: parsedYear,
                )
            candidate to resolved
        }.sortedWith(comparator)
        .take(limit)
        .map { it.second }
}

private fun resolveShowCandidates(
    jdbc: Connection,
    scope: StatsQueryScope,
    candidates: List<RankedMediaKey>,
    comparator: Comparator<Pair<RankedMediaKey, TopMediaRollupCandidate>>,
    limit: Int,
): List<TopMediaRollupCandidate> {
    if (candidates.isEmpty() || limit <= 0) return emptyList()
    val metaByKey = lookupLatestShowMetadata(jdbc, scope, candidates.map { it.key })
    return candidates
        .mapNotNull { candidate ->
            val meta = metaByKey[candidate.key] ?: return@mapNotNull null
            val resolvedRatingKey = meta.thumbRatingKey ?: meta.ratingKey
            val resolvedServerId = if (meta.thumbRatingKey != null) meta.thumbServerId ?: meta.serverId else meta.serverId
            val resolved =
                TopMediaRollupCandidate(
                    ratingKey = resolvedRatingKey,
                    title = meta.title,
                    playCount = candidate.playCount,
                    watchDurationSec = candidate.watchDurationSec,
                    thumbPath = meta.thumbPath,
                    serverId = resolvedServerId,
                    completedPlayCount = candidate.effectiveCompletions,
                    uniqueViewers = candidate.uniqueViewers,
                )
            candidate to resolved
        }.sortedWith(comparator)
        .take(limit)
        .map { it.second }
}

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
    val cast = bigintCast(jdbc)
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

@Suppress("LongParameterList")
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
    appendUserFilter(clauses, params, scope.userIds, prefix = "r.")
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
    val clauses = mutableListOf("LOWER(${effMedia("media_type")}) = 'movie'")
    val params = mutableListOf<Any>()
    appendHistoryScopeClauses(clauses, params, scope.copy(fromMs = partial.fromMs, toMs = partial.toMs), prefix = "p.")
    val whereSql = "WHERE ${clauses.joinToString(" AND ")}"
    val sql =
        if (isPersonal) {
            "SELECT ${effMedia("title")}, ${effMedia("year")}, ${effMedia("duration_ms")}, p.watched_duration_sec, p.is_watched " +
                "FROM playback_history p " +
                "LEFT JOIN history_media_dim m ON m.id = p.media_dim_id $whereSql"
        } else {
            "SELECT ${effMedia("title")}, ${effMedia("year")}, COALESCE(amu.account_id, p.user_id), " +
                "${effMedia("duration_ms")}, p.watched_duration_sec, p.is_watched " +
                "FROM playback_history p " +
                "LEFT JOIN history_media_dim m ON m.id = p.media_dim_id " +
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
    val watchedTrue = watchedTrueSql(jdbc)
    val mode = resolveMediaDimReadMode(jdbc)
    val mediaTypeFilter = "LOWER(${mode.mediaColSql("media_type")}) NOT IN ('movie', 'track')"
    val mediaJoinSql =
        when (mode) {
            MediaDimReadMode.DIM_ONLY -> "JOIN history_media_dim m ON m.id = p.media_dim_id "
            MediaDimReadMode.LEGACY_ONLY -> ""
            MediaDimReadMode.MIXED -> "LEFT JOIN history_media_dim m ON m.id = p.media_dim_id "
        }

    // Stage 1: Partial covering index scan on is_watched = TRUE for non-movie video media (music is not "rewatched")
    val stage1Clauses = mutableListOf("p.is_watched = $watchedTrue", mediaTypeFilter)
    val stage1Params = mutableListOf<Any>()
    appendHistoryScopeClauses(stage1Clauses, stage1Params, scope, prefix = "p.")
    val stage1Where = "WHERE ${stage1Clauses.joinToString(" AND ")}"
    val stage1Sql =
        if (isPersonal) {
            "SELECT p.server_id, p.rating_key FROM playback_history p " +
                mediaJoinSql +
                "$stage1Where GROUP BY p.server_id, p.rating_key HAVING COUNT(*) >= 2"
        } else {
            "SELECT p.server_id, p.rating_key, COALESCE(amu.account_id, p.user_id) " +
                "FROM playback_history p " +
                mediaJoinSql +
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

    // Stage 2: Full watch_ratio_bp verification per server using idx_playback_history_server_rating_stopped
    val totals = HashMap<String, MutableMap<String, LongArray>>()
    for ((serverId, ratingKeys) in ratingKeysByServer) {
        for (chunk in ratingKeys.chunked(REWATCH_RATING_KEY_CHUNK_SIZE)) {
            foldRewatchedNonMovieChunk(jdbc, scope, serverId, mode, isPersonal, chunk, candidatePairs, totals)
        }
    }

    return buildRewatchKeysFromViewerMap(totals, isMovie = false, isPersonal = isPersonal, watchedThresholdPercent)
}

@Suppress("LongParameterList")
private fun foldRewatchedNonMovieChunk(
    jdbc: Connection,
    scope: StatsQueryScope,
    serverId: String,
    mode: MediaDimReadMode,
    isPersonal: Boolean,
    chunk: List<String>,
    candidatePairs: Map<String, Set<String>>,
    totals: MutableMap<String, MutableMap<String, LongArray>>,
) {
    val mediaJoinSql =
        when (mode) {
            MediaDimReadMode.DIM_ONLY -> "JOIN history_media_dim m ON m.id = p.media_dim_id "
            MediaDimReadMode.LEGACY_ONLY -> ""
            MediaDimReadMode.MIXED -> "LEFT JOIN history_media_dim m ON m.id = p.media_dim_id "
        }
    val stage2Clauses =
        mutableListOf(
            "p.server_id = ?",
            "p.rating_key IN (${chunk.joinToString(",") { "?" }})",
            "LOWER(${mode.mediaColSql("media_type")}) NOT IN ('movie', 'track')",
        )
    val stage2Params = mutableListOf<Any>(serverId)
    stage2Params.addAll(chunk)
    appendHistoryScopeClauses(stage2Clauses, stage2Params, scope.copy(serverId = null), prefix = "p.")
    val stage2Where = "WHERE ${stage2Clauses.joinToString(" AND ")}"
    val durationExpr = mode.mediaColSql("duration_ms")
    val stage2Sql =
        if (isPersonal) {
            "SELECT p.server_id, p.rating_key, $durationExpr, p.watched_duration_sec, p.is_watched " +
                "FROM playback_history p " +
                "$mediaJoinSql$stage2Where"
        } else {
            "SELECT p.server_id, p.rating_key, COALESCE(amu.account_id, p.user_id), " +
                "$durationExpr, p.watched_duration_sec, p.is_watched " +
                "FROM playback_history p " +
                mediaJoinSql +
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
                val durationMs = rs.getLong(offset)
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
    watchedThresholdPercent: Int,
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
    return executeRankedMediaRollupQuery(
        jdbc = jdbc,
        cast = cast,
        tableName = "yearly_media_rollups",
        whereSql = whereSql,
        params = params,
        movieMetric = movieMetric,
        showMetric = showMetric,
        limit = limit,
        watchedThresholdPercent = watchedThresholdPercent,
    )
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
    watchedThresholdPercent: Int,
): RankedMediaRollupResult {
    val tableName = if (userIds == null) "server_monthly_media_rollups" else "monthly_media_rollups"
    val filter = buildMonthlyRollupSqlFilter(serverId, userIds, fromMonth, toMonth)
    return executeRankedMediaRollupQuery(
        jdbc = jdbc,
        cast = cast,
        tableName = tableName,
        whereSql = filter.whereSql,
        params = filter.params,
        movieMetric = movieMetric,
        showMetric = showMetric,
        limit = limit,
        watchedThresholdPercent = watchedThresholdPercent,
    )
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
    watchedThresholdPercent: Int,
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
            SELECT media_type, media_key,
                   SUM(play_count)$cast AS pc,
                   SUM(watch_duration_sec)$cast AS wd,
                   SUM(completed_plays)$cast AS cp,
                   SUM(watch_ratio_bp)$cast AS wr
            FROM $tableName
            $whereSql
            GROUP BY media_type, media_key
        ),
        ranked AS (
            SELECT media_type, media_key, pc, wd, cp, wr,
                   COUNT(*) OVER (PARTITION BY media_type) AS unique_count,
                   RANK() OVER (PARTITION BY media_type ORDER BY $orderSql) AS rnk
            FROM agg
        )
        SELECT media_type, media_key, pc, wd, cp, wr, unique_count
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
                val cp = rs.getLong(5)
                val wr = rs.getLong(6)
                val entry =
                    RankedMediaKey(
                        key = rs.getString(2),
                        playCount = rs.getLong(3),
                        watchDurationSec = rs.getLong(4),
                        completedPlays = cp,
                        watchRatioBp = wr,
                        effectiveCompletions = effectiveCompletions(cp, wr, watchedThresholdPercent),
                    )
                val uniqueCount = rs.getInt(7)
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
        "SELECT media_type, media_key, SUM(play_count)$cast, SUM(watch_duration_sec)$cast, " +
            "SUM(completed_plays)$cast, SUM(watch_ratio_bp)$cast " +
            "FROM $tableName ${filter.whereSql} GROUP BY media_type, media_key"
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, filter.params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val target = if (rs.getString(1) == "movie") movieTotals else showTotals
                addMediaCounts4(target, rs.getString(2), rs.getLong(3), rs.getLong(4), rs.getLong(5), rs.getLong(6))
            }
        }
    }
}

private fun foldPartialMonthlyMediaSql(
    jdbc: Connection,
    scope: StatsQueryScope,
    partial: TimeRange,
    movieTotals: MutableMap<String, LongArray>,
    showTotals: MutableMap<String, LongArray>,
) {
    val filter = buildHistorySqlFilter(scope.copy(fromMs = partial.fromMs, toMs = partial.toMs), prefix = "p.")
    val sql =
        "SELECT ${effMedia("media_type")}, ${effMedia("title")}, ${effMedia("grandparent_title")}, " +
            "${effMedia("year")}, ${effMedia("duration_ms")}, p.watched_duration_sec, p.is_watched " +
            "FROM playback_history p " +
            "LEFT JOIN history_media_dim m ON m.id = p.media_dim_id " +
            filter.whereSql
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, filter.params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val mediaType = rs.getString(1)
                val title = rs.getString(2)
                val grandparentTitle = rs.getString(3)
                val year = rs.getObject(4)?.let { (it as Number).toInt() }
                val durationMs = rs.getLong(5)
                val watchedSec = rs.getInt(6)
                val isWatched = rs.getBoolean(7)
                val completed = if (isWatched) 1L else 0L
                val ratioBp = watchRatioToBp(watchedSec, durationMs, isWatched)
                if (mediaType.equals("movie", ignoreCase = true)) {
                    addMediaCounts4(movieTotals, normalizeMovieKey(title, year), 1L, watchedSec.toLong(), completed, ratioBp)
                } else if (mediaType.equals("episode", ignoreCase = true)) {
                    addMediaCounts4(showTotals, normalizeShowKey(grandparentTitle, title), 1L, watchedSec.toLong(), completed, ratioBp)
                }
            }
        }
    }
}

@Suppress("LongParameterList")
private fun foldFullMonthlyMediaByViewerSql(
    jdbc: Connection,
    cast: String,
    scope: StatsQueryScope,
    split: MonthlyRangeSplit,
    movieByKeyAndViewer: MutableMap<String, MutableMap<String, LongArray>>,
    showByKeyAndViewer: MutableMap<String, MutableMap<String, LongArray>>,
    distinctMovieViewers: MutableSet<String>,
) {
    val clauses = mutableListOf<String>()
    val params = mutableListOf<Any>()
    scope.serverId?.let {
        clauses += "r.server_id = ?"
        params += it
    }
    split.fullFromMonth?.let {
        clauses += "r.utc_month >= ?"
        params += it
    }
    split.fullToMonth?.let {
        clauses += "r.utc_month <= ?"
        params += it
    }
    val whereSql = if (clauses.isEmpty()) "" else "WHERE ${clauses.joinToString(" AND ")}"
    val sql =
        "SELECT r.media_type, r.media_key, COALESCE(amu.account_id, r.user_id), " +
            "SUM(r.play_count)$cast, SUM(r.watch_duration_sec)$cast, " +
            "SUM(r.completed_plays)$cast, SUM(r.watch_ratio_bp)$cast " +
            "FROM monthly_media_rollups r " +
            "LEFT JOIN auth_account_media_users amu ON amu.media_user_id = r.user_id " +
            "$whereSql GROUP BY r.media_type, r.media_key, COALESCE(amu.account_id, r.user_id)"
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val mediaType = rs.getString(1)
                val key = rs.getString(2)
                val viewerId = rs.getString(3)
                val plays = rs.getLong(4)
                val watchSec = rs.getLong(5)
                val completed = rs.getLong(6)
                val ratioBp = rs.getLong(7)
                if (mediaType == "movie") {
                    distinctMovieViewers += viewerId
                    addMediaCounts4(movieByKeyAndViewer.getOrPut(key) { HashMap() }, viewerId, plays, watchSec, completed, ratioBp)
                } else {
                    addMediaCounts4(showByKeyAndViewer.getOrPut(key) { HashMap() }, viewerId, plays, watchSec, completed, ratioBp)
                }
            }
        }
    }
}

@Suppress("LongParameterList")
private fun foldPartialMonthlyMediaByViewerSql(
    jdbc: Connection,
    scope: StatsQueryScope,
    partial: TimeRange,
    movieByKeyAndViewer: MutableMap<String, MutableMap<String, LongArray>>,
    showByKeyAndViewer: MutableMap<String, MutableMap<String, LongArray>>,
    distinctMovieViewers: MutableSet<String>,
) {
    val clauses = mutableListOf<String>()
    val params = mutableListOf<Any>()
    appendHistoryScopeClauses(clauses, params, scope.copy(fromMs = partial.fromMs, toMs = partial.toMs), prefix = "p.")
    val whereSql = if (clauses.isEmpty()) "" else "WHERE ${clauses.joinToString(" AND ")}"
    val sql =
        "SELECT ${effMedia("media_type")}, ${effMedia("title")}, ${effMedia("grandparent_title")}, " +
            "${effMedia("year")}, COALESCE(amu.account_id, p.user_id), " +
            "${effMedia("duration_ms")}, p.watched_duration_sec, p.is_watched " +
            "FROM playback_history p " +
            "LEFT JOIN history_media_dim m ON m.id = p.media_dim_id " +
            "LEFT JOIN auth_account_media_users amu ON amu.media_user_id = p.user_id $whereSql"
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val mediaType = rs.getString(1)
                val title = rs.getString(2)
                val grandparentTitle = rs.getString(3)
                val year = rs.getObject(4)?.let { (it as Number).toInt() }
                val viewerId = rs.getString(5)
                val durationMs = rs.getLong(6)
                val watchedSec = rs.getInt(7)
                val isWatched = rs.getBoolean(8)
                val completed = if (isWatched) 1L else 0L
                val ratioBp = watchRatioToBp(watchedSec, durationMs, isWatched)
                if (mediaType.equals("movie", ignoreCase = true)) {
                    distinctMovieViewers += viewerId
                    val key = normalizeMovieKey(title, year)
                    addMediaCounts4(movieByKeyAndViewer.getOrPut(key) { HashMap() }, viewerId, 1L, watchedSec.toLong(), completed, ratioBp)
                } else if (mediaType.equals("episode", ignoreCase = true)) {
                    val key = normalizeShowKey(grandparentTitle, title)
                    addMediaCounts4(showByKeyAndViewer.getOrPut(key) { HashMap() }, viewerId, 1L, watchedSec.toLong(), completed, ratioBp)
                }
            }
        }
    }
}

private const val SERVER_RATING_KEY_SEPARATOR = '\u0000'

private fun encodeServerRatingKey(
    serverId: String,
    ratingKey: String,
): String = "$serverId$SERVER_RATING_KEY_SEPARATOR$ratingKey"

private fun decodeServerRatingKey(scopedKey: String): Pair<String, String> {
    val sep = scopedKey.indexOf(SERVER_RATING_KEY_SEPARATOR)
    return if (sep >= 0) {
        scopedKey.substring(0, sep) to scopedKey.substring(sep + 1)
    } else {
        "" to scopedKey
    }
}

private fun lookupLatestScopedRatingKeyMetadata(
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
        clauses += "LOWER(${effMedia("media_type")}) = ?"
        baseParams += mediaTypeLower
    } else if (excludeMovie) {
        clauses += "LOWER(${effMedia("media_type")}) NOT IN ('movie', 'track')"
    }
    appendHistoryScopeClauses(clauses, baseParams, scope, prefix = "p.")
    val baseWhere = clauses.joinToString(" AND ")

    val result = HashMap<String, LatestPlayMeta>(scopedKeys.size)
    if (isPostgresConnection(jdbc)) {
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
        "SELECT p.server_id, p.rating_key, ${effMedia("media_type")}, ${effMedia("title")}, " +
            "${effMedia("grandparent_title")}, ${effMedia("thumb_path")} " +
            "FROM playback_history p " +
            "LEFT JOIN history_media_dim m ON m.id = p.media_dim_id " +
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
    val thumbExpr = effMedia("thumb_path")
    val thumbSql =
        "SELECT p.server_id, p.rating_key, $thumbExpr " +
            "FROM playback_history p " +
            "LEFT JOIN history_media_dim m ON m.id = p.media_dim_id " +
            "WHERE $baseWhere AND ($thumbExpr) IS NOT NULL AND TRIM($thumbExpr) <> '' " +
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

@Suppress("LongParameterList")
private fun lookupLatestScopedRatingKeysLateralPg(
    jdbc: Connection,
    decodedKeys: List<Pair<String, Pair<String, String>>>,
    mediaTypeLower: String?,
    excludeMovie: Boolean,
    scope: StatsQueryScope,
    result: MutableMap<String, LatestPlayMeta>,
) {
    val legacyOnly = resolveMediaDimReadMode(jdbc) == MediaDimReadMode.LEGACY_ONLY
    val mediaCol: (String) -> String = if (legacyOnly) { c -> "p.$c" } else { c -> effMedia(c) }
    val joinSql = if (legacyOnly) "" else "LEFT JOIN history_media_dim m ON m.id = p.media_dim_id"
    val clauses = mutableListOf("p.server_id = k.sid", "p.rating_key = k.rk")
    val params = mutableListOf<Any>()
    if (mediaTypeLower != null) {
        clauses += "LOWER(${mediaCol("media_type")}) = ?"
        params += mediaTypeLower
    } else if (excludeMovie) {
        clauses += "LOWER(${mediaCol("media_type")}) NOT IN ('movie', 'track')"
    }
    appendHistoryScopeClauses(clauses, params, scope, prefix = "p.")
    val sql =
        """
        SELECT k.sid, k.rk, latest.server_id, latest.rating_key, latest.media_type,
               latest.title, latest.grandparent_title, latest.thumb_path
        FROM UNNEST(?::text[], ?::text[]) AS k(sid, rk)
        CROSS JOIN LATERAL (
            SELECT p.server_id,
                   p.rating_key,
                   ${mediaCol("media_type")} AS media_type,
                   ${mediaCol("title")} AS title,
                   ${mediaCol("grandparent_title")} AS grandparent_title,
                   ${mediaCol("thumb_path")} AS thumb_path
            FROM playback_history p
            $joinSql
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

private fun lookupLatestShowMetadata(
    jdbc: Connection,
    scope: StatsQueryScope,
    showKeys: List<String>,
): Map<String, LatestPlayMeta> {
    if (showKeys.isEmpty()) return emptyMap()
    if (!hasMissingMediaDimSql(jdbc)) {
        return lookupLatestShowMetadataFromDims(jdbc, scope, showKeys)
    }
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
        lookupShowMetadataKotlinFallback(jdbc, scope, fallbackKeys, result)
    }
    return result
}

private data class DimIdBuckets(
    val allIds: MutableList<Long> = ArrayList(),
    val thumbIds: MutableList<Long> = ArrayList(),
)

private fun collectDimBucketsFromQuery(
    stmt: PreparedStatement,
    key: String,
    bucketsByKey: MutableMap<String, DimIdBuckets>,
) {
    stmt.executeQuery().use { rs ->
        while (rs.next()) {
            val id = rs.getLong(1)
            val thumb = rs.getString(2)?.takeIf { it.isNotBlank() }
            val bucket = bucketsByKey.getOrPut(key) { DimIdBuckets() }
            bucket.allIds += id
            if (thumb != null) bucket.thumbIds += id
        }
    }
}

@Suppress("LongParameterList")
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
    val clauses = mutableListOf("p.media_dim_id IS NOT NULL")
    val params = mutableListOf<Any>()
    appendHistoryScopeClauses(clauses, params, scope, prefix = "p.")
    val sql =
        "SELECT p.server_id, m.rating_key, m.media_type, m.title, m.grandparent_title, m.thumb_path, m.year " +
            "FROM playback_history p " +
            "JOIN history_media_dim m ON m.id = p.media_dim_id " +
            "WHERE ${clauses.joinToString(" AND ")} " +
            "ORDER BY p.stopped_at_ms DESC, p.id DESC LIMIT ?"
    jdbc.prepareStatement(sql).use { stmt ->
        stmt.fetchSize = RECENT_META_FETCH_SIZE
        val nextIdx = bindParams(stmt, params, startIndex = 1)
        stmt.setInt(nextIdx, scanLimit)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                applyRecentDimMetaRow(rs, isShow, remainingLatest, remainingThumb, result)
                if (remainingLatest.isEmpty() && remainingThumb.isEmpty()) break
            }
        }
    }
}

@Suppress("LongParameterList")
private fun applyRecentDimMetaRow(
    rs: java.sql.ResultSet,
    isShow: Boolean,
    remainingLatest: MutableSet<String>,
    remainingThumb: MutableSet<String>,
    result: MutableMap<String, LatestPlayMeta>,
) {
    val mediaType = rs.getString(3)
    val expectedType = if (isShow) "episode" else "movie"
    if (!mediaType.equals(expectedType, ignoreCase = true)) return
    val rawTitle = rs.getString(4)
    val gp = rs.getString(5)
    val year = rs.getObject(7)?.let { (it as Number).toInt() }
    val key = if (isShow) normalizeShowKey(gp, rawTitle) else normalizeMovieKey(rawTitle, year)
    if (key !in remainingLatest && key !in remainingThumb) return
    val sid = rs.getString(1)
    val rk = rs.getString(2)
    val thumb = rs.getString(6)?.takeIf { it.isNotBlank() }
    if (remainingLatest.remove(key)) {
        result[key] =
            LatestPlayMeta(
                serverId = sid,
                ratingKey = rk,
                mediaType = mediaType,
                title = if (isShow) normalizeShowTitle(gp, rawTitle) else rawTitle,
                grandparentTitle = gp,
                thumbServerId = if (thumb != null) sid else null,
                thumbRatingKey = if (thumb != null) rk else null,
                thumbPath = thumb,
                year = if (isShow) null else year,
            )
        if (thumb != null) remainingThumb.remove(key)
    } else if (thumb != null && remainingThumb.remove(key)) {
        result[key]?.let { existing ->
            result[key] = existing.copy(thumbServerId = sid, thumbRatingKey = rk, thumbPath = thumb)
        }
    }
}

@Suppress("LongParameterList")
private fun resolveUnresolvedWithThumbFallback(
    jdbc: Connection,
    scope: StatsQueryScope,
    bucketsByKey: Map<String, DimIdBuckets>,
    isShow: Boolean,
    result: MutableMap<String, LatestPlayMeta>,
    remainingLatest: Set<String>,
    remainingThumb: Set<String>,
) {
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

internal fun lookupLatestShowMetadataFromDims(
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

    val asciiKeys = ArrayList<String>()
    val fallbackKeys = LinkedHashSet<String>()
    for (key in unresolved) {
        if (key.all { it.code <= ASCII_MAX }) asciiKeys += key else fallbackKeys += key
    }

    val bucketsByKey = HashMap<String, DimIdBuckets>(unresolved.size)
    if (asciiKeys.isNotEmpty()) {
        val sql =
            "SELECT id, thumb_path FROM history_media_dim " +
                "WHERE LOWER(media_type) = 'episode' AND $SHOW_KEY_SQL_EXPR = ?"
        jdbc.prepareStatement(sql).use { stmt ->
            for (showKey in asciiKeys) {
                stmt.setString(1, showKey)
                collectDimBucketsFromQuery(stmt, showKey, bucketsByKey)
            }
        }
        asciiKeys.filterTo(fallbackKeys) { it !in bucketsByKey }
    }

    if (fallbackKeys.isNotEmpty()) {
        collectFallbackShowDimBuckets(jdbc, fallbackKeys, bucketsByKey)
    }

    resolveUnresolvedWithThumbFallback(jdbc, scope, bucketsByKey, isShow = true, result, remainingLatest, remainingThumb)
    return result
}

private fun collectFallbackShowDimBuckets(
    jdbc: Connection,
    fallbackKeys: Set<String>,
    bucketsByKey: MutableMap<String, DimIdBuckets>,
) {
    val sql = "SELECT id, title, grandparent_title, thumb_path FROM history_media_dim WHERE LOWER(media_type) = 'episode'"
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
): DatedLatestPlayMeta {
    val sid = rs.getString(3)
    val rk = rs.getString(4)
    val rawTitle = rs.getString(6)
    val gp = rs.getString(7)
    val thumb = rs.getString(8)?.takeIf { it.isNotBlank() }
    val year = rs.getObject(9)?.let { (it as Number).toInt() }
    return DatedLatestPlayMeta(
        stoppedAtMs = rs.getLong(1),
        playId = rs.getString(2),
        meta =
            LatestPlayMeta(
                serverId = sid,
                ratingKey = rk,
                mediaType = rs.getString(5),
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
    val clauses = mutableListOf("p.media_dim_id IS NOT NULL", "p.media_dim_id IN ($placeholders)")
    val params = ArrayList<Any>(chunk.size + 4)
    params.addAll(chunk)
    appendHistoryScopeClauses(clauses, params, scope, prefix = "p.")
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

private fun findLatestPlayMetaForMediaDimIdsPg(
    jdbc: Connection,
    scope: StatsQueryScope,
    mediaDimIds: List<Long>,
    isShow: Boolean,
): LatestPlayMeta? {
    val clauses = mutableListOf("p.media_dim_id IS NOT NULL", "p.media_dim_id = d.id")
    val params = mutableListOf<Any>()
    appendHistoryScopeClauses(clauses, params, scope, prefix = "p.")
    val sql =
        """
        SELECT latest.stopped_at_ms, latest.id, latest.server_id,
               m.rating_key, m.media_type, m.title, m.grandparent_title, m.thumb_path, m.year
        FROM UNNEST(?::bigint[]) AS d(id)
        CROSS JOIN LATERAL (
            SELECT p.stopped_at_ms, p.id, p.server_id, p.media_dim_id
            FROM playback_history p
            WHERE ${clauses.joinToString(" AND ")}
            ORDER BY p.stopped_at_ms DESC, p.id DESC
            LIMIT 1
        ) latest
        JOIN history_media_dim m ON m.id = latest.media_dim_id
        ORDER BY latest.stopped_at_ms DESC, latest.id DESC
        LIMIT 1
        """.trimIndent()
    val pgArray = jdbc.createArrayOf("bigint", mediaDimIds.toTypedArray())
    try {
        jdbc.prepareStatement(sql).use { stmt ->
            stmt.setArray(1, pgArray)
            bindParams(stmt, params, startIndex = 2)
            stmt.executeQuery().use { rs ->
                if (!rs.next()) return null
                return readDatedLatestPlayMeta(rs, isShow).meta
            }
        }
    } finally {
        pgArray.free()
    }
}

private fun findLatestPlayMetaForMediaDimIds(
    jdbc: Connection,
    scope: StatsQueryScope,
    mediaDimIds: List<Long>,
    isShow: Boolean,
): LatestPlayMeta? {
    if (mediaDimIds.isEmpty()) return null
    if (isPostgresConnection(jdbc)) {
        return findLatestPlayMetaForMediaDimIdsPg(jdbc, scope, mediaDimIds, isShow)
    }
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
    jdbc: Connection,
    scope: StatsQueryScope,
    targetShowKeys: Set<String>,
    result: MutableMap<String, LatestPlayMeta>,
) {
    val clauses = mutableListOf("LOWER(media_type) = 'episode'")
    val params = mutableListOf<Any>()
    appendHistoryScopeClauses(clauses, params, scope)
    val sql =
        "SELECT server_id, rating_key, media_type, title, grandparent_title, thumb_path " +
            "FROM playback_history WHERE ${clauses.joinToString(" AND ")} " +
            "ORDER BY stopped_at_ms DESC, id DESC"
    val remainingLatest = HashSet(targetShowKeys)
    val remainingThumb = HashSet(targetShowKeys)

    jdbc.prepareStatement(sql).use { stmt ->
        stmt.fetchSize = REWATCH_RATING_KEY_CHUNK_SIZE
        bindParams(stmt, params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                applyFallbackShowRow(rs, targetShowKeys, remainingLatest, remainingThumb, result)
                if (remainingLatest.isEmpty() && remainingThumb.isEmpty()) break
            }
        }
    }
}

private fun applyFallbackShowRow(
    rs: java.sql.ResultSet,
    targetShowKeys: Set<String>,
    remainingLatest: MutableSet<String>,
    remainingThumb: MutableSet<String>,
    result: MutableMap<String, LatestPlayMeta>,
) {
    val rawTitle = rs.getString(4)
    val gp = rs.getString(5)
    val showKey = normalizeShowKey(gp, rawTitle)
    if (showKey !in targetShowKeys) return

    val sid = rs.getString(1)
    val rk = rs.getString(2)
    val thumb = rs.getString(6)?.takeIf { it.isNotBlank() }
    if (remainingLatest.remove(showKey)) {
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
        if (thumb != null) remainingThumb.remove(showKey)
    } else if (thumb != null && remainingThumb.remove(showKey)) {
        result[showKey]?.let { existing ->
            result[showKey] = existing.copy(thumbServerId = sid, thumbRatingKey = rk, thumbPath = thumb)
        }
    }
}

private fun lookupLatestMovieMetadata(
    jdbc: Connection,
    scope: StatsQueryScope,
    movieKeys: List<String>,
): Map<String, LatestPlayMeta> {
    if (movieKeys.isEmpty()) return emptyMap()
    if (!hasMissingMediaDimSql(jdbc)) {
        return lookupLatestMovieMetadataFromDims(jdbc, scope, movieKeys)
    }
    val asciiKeys = ArrayList<Pair<String, Pair<String, Int?>>>()
    val fallbackKeys = LinkedHashSet<String>()
    for (key in movieKeys) {
        val parsed = parseMovieKey(key)
        if (parsed.first.all { it.code <= ASCII_MAX }) {
            asciiKeys += key to parsed
        } else {
            fallbackKeys += key
        }
    }

    val result = HashMap<String, LatestPlayMeta>(movieKeys.size)
    if (asciiKeys.isNotEmpty()) {
        val clauses =
            mutableListOf(
                "LOWER(media_type) = 'movie'",
                "LOWER(TRIM(title)) = ?",
                "COALESCE(year, 0) = ?",
            )
        val baseParams = mutableListOf<Any>()
        appendHistoryScopeClauses(clauses, baseParams, scope)
        val baseWhere = clauses.joinToString(" AND ")

        if (isPostgresConnection(jdbc)) {
            lookupLatestMoviesLateralPg(jdbc, asciiKeys, scope, result)
        } else {
            lookupLatestMoviesPerKey(jdbc, baseWhere, baseParams, asciiKeys, result)
        }
        asciiKeys.map { it.first }.filterTo(fallbackKeys) { it !in result }
        val missingThumbs = asciiKeys.filter { (key, _) -> result[key]?.let { it.thumbPath == null } == true }
        fillMissingMovieThumbs(jdbc, baseWhere, baseParams, missingThumbs, result)
    }

    if (fallbackKeys.isNotEmpty()) {
        lookupMovieMetadataKotlinFallback(jdbc, scope, fallbackKeys, result)
    }
    return result
}

internal fun lookupLatestMovieMetadataFromDims(
    jdbc: Connection,
    scope: StatsQueryScope,
    movieKeys: List<String>,
    recentScanLimit: Int = RECENT_META_SCAN_LIMIT,
): Map<String, LatestPlayMeta> {
    val result = HashMap<String, LatestPlayMeta>(movieKeys.size)
    val remainingLatest = LinkedHashSet(movieKeys)
    val remainingThumb = LinkedHashSet(movieKeys)
    scanRecentMediaMetadataFromDims(jdbc, scope, isShow = false, remainingLatest, remainingThumb, result, recentScanLimit)
    val unresolved = remainingLatest + remainingThumb
    if (unresolved.isEmpty()) return result

    val asciiKeys = ArrayList<Pair<String, Pair<String, Int?>>>()
    val fallbackKeys = LinkedHashSet<String>()
    for (key in unresolved) {
        val parsed = parseMovieKey(key)
        if (parsed.first.all { it.code <= ASCII_MAX }) asciiKeys += key to parsed else fallbackKeys += key
    }

    val bucketsByKey = HashMap<String, DimIdBuckets>(unresolved.size)
    if (asciiKeys.isNotEmpty()) {
        val sql =
            "SELECT id, thumb_path FROM history_media_dim " +
                "WHERE LOWER(media_type) = 'movie' AND LOWER(TRIM(title)) = ? AND COALESCE(year, 0) = ?"
        jdbc.prepareStatement(sql).use { stmt ->
            for ((movieKey, parsed) in asciiKeys) {
                stmt.setString(1, parsed.first)
                stmt.setInt(2, parsed.second ?: 0)
                collectDimBucketsFromQuery(stmt, movieKey, bucketsByKey)
            }
        }
        asciiKeys.map { it.first }.filterTo(fallbackKeys) { it !in bucketsByKey }
    }

    if (fallbackKeys.isNotEmpty()) {
        collectFallbackMovieDimBuckets(jdbc, fallbackKeys, bucketsByKey)
    }

    resolveUnresolvedWithThumbFallback(jdbc, scope, bucketsByKey, isShow = false, result, remainingLatest, remainingThumb)
    return result
}

private fun collectFallbackMovieDimBuckets(
    jdbc: Connection,
    fallbackKeys: Set<String>,
    bucketsByKey: MutableMap<String, DimIdBuckets>,
) {
    val sql = "SELECT id, title, year, thumb_path FROM history_media_dim WHERE LOWER(media_type) = 'movie'"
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

private fun readMovieLatestMeta(
    rs: java.sql.ResultSet,
    startCol: Int,
): LatestPlayMeta {
    val sid = rs.getString(startCol)
    val rk = rs.getString(startCol + 1)
    val thumb = rs.getString(startCol + 5)?.takeIf { it.isNotBlank() }
    val year = rs.getObject(startCol + 6)?.let { (it as Number).toInt() }
    return LatestPlayMeta(
        serverId = sid,
        ratingKey = rk,
        mediaType = rs.getString(startCol + 2),
        title = rs.getString(startCol + 3),
        grandparentTitle = rs.getString(startCol + 4),
        thumbServerId = if (thumb != null) sid else null,
        thumbRatingKey = if (thumb != null) rk else null,
        thumbPath = thumb,
        year = year,
    )
}

private fun lookupLatestMoviesPerKey(
    jdbc: Connection,
    baseWhere: String,
    baseParams: List<Any>,
    movieKeys: List<Pair<String, Pair<String, Int?>>>,
    result: MutableMap<String, LatestPlayMeta>,
) {
    val latestSql =
        "SELECT server_id, rating_key, media_type, title, grandparent_title, thumb_path, year " +
            "FROM playback_history WHERE $baseWhere ORDER BY stopped_at_ms DESC, id DESC LIMIT 1"
    jdbc.prepareStatement(latestSql).use { latestStmt ->
        for ((movieKey, parsed) in movieKeys) {
            latestStmt.setString(1, parsed.first)
            latestStmt.setInt(2, parsed.second ?: 0)
            bindParams(latestStmt, baseParams, startIndex = 3)
            latestStmt.executeQuery().use { rs ->
                if (rs.next()) {
                    result[movieKey] = readMovieLatestMeta(rs, startCol = 1)
                }
            }
        }
    }
}

private fun lookupLatestMoviesLateralPg(
    jdbc: Connection,
    movieKeys: List<Pair<String, Pair<String, Int?>>>,
    scope: StatsQueryScope,
    result: MutableMap<String, LatestPlayMeta>,
) {
    val clauses =
        mutableListOf(
            "LOWER(p.media_type) = 'movie'",
            "LOWER(TRIM(p.title)) = k.norm_title",
            "COALESCE(p.year, 0) = k.norm_year",
        )
    val params = mutableListOf<Any>()
    appendHistoryScopeClauses(clauses, params, scope, prefix = "p.")
    val sql =
        """
        SELECT k.media_key, latest.server_id, latest.rating_key, latest.media_type,
               latest.title, latest.grandparent_title, latest.thumb_path, latest.year
        FROM UNNEST(?::text[], ?::text[], ?::int[]) AS k(media_key, norm_title, norm_year)
        CROSS JOIN LATERAL (
            SELECT p.server_id, p.rating_key, p.media_type, p.title, p.grandparent_title, p.thumb_path, p.year
            FROM playback_history p
            WHERE ${clauses.joinToString(" AND ")}
            ORDER BY p.stopped_at_ms DESC, p.id DESC
            LIMIT 1
        ) latest
        """.trimIndent()
    val keysArr = jdbc.createArrayOf("text", movieKeys.map { it.first }.toTypedArray())
    val titlesArr = jdbc.createArrayOf("text", movieKeys.map { it.second.first }.toTypedArray())
    val yearsArr = jdbc.createArrayOf("int4", movieKeys.map { it.second.second ?: 0 }.toTypedArray())
    try {
        jdbc.prepareStatement(sql).use { stmt ->
            stmt.setArray(1, keysArr)
            stmt.setArray(2, titlesArr)
            stmt.setArray(3, yearsArr)
            bindParams(stmt, params, startIndex = 4)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    result[rs.getString(1)] = readMovieLatestMeta(rs, startCol = 2)
                }
            }
        }
    } finally {
        keysArr.free()
        titlesArr.free()
        yearsArr.free()
    }
}

private fun fillMissingMovieThumbs(
    jdbc: Connection,
    baseWhere: String,
    baseParams: List<Any>,
    missingKeys: List<Pair<String, Pair<String, Int?>>>,
    result: MutableMap<String, LatestPlayMeta>,
) {
    if (missingKeys.isEmpty()) return
    val thumbSql =
        "SELECT server_id, rating_key, thumb_path " +
            "FROM playback_history WHERE $baseWhere AND $NON_BLANK_THUMB_SQL ORDER BY stopped_at_ms DESC, id DESC"
    jdbc.prepareStatement(thumbSql).use { thumbStmt ->
        for ((key, parsed) in missingKeys) {
            thumbStmt.setString(1, parsed.first)
            thumbStmt.setInt(2, parsed.second ?: 0)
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

private fun lookupMovieMetadataKotlinFallback(
    jdbc: Connection,
    scope: StatsQueryScope,
    targetMovieKeys: Set<String>,
    result: MutableMap<String, LatestPlayMeta>,
) {
    val clauses = mutableListOf("LOWER(media_type) = 'movie'")
    val params = mutableListOf<Any>()
    appendHistoryScopeClauses(clauses, params, scope)
    val sql =
        "SELECT server_id, rating_key, media_type, title, grandparent_title, thumb_path, year " +
            "FROM playback_history WHERE ${clauses.joinToString(" AND ")} " +
            "ORDER BY stopped_at_ms DESC, id DESC"
    val remainingLatest = HashSet(targetMovieKeys)
    val remainingThumb = HashSet(targetMovieKeys)

    jdbc.prepareStatement(sql).use { stmt ->
        stmt.fetchSize = REWATCH_RATING_KEY_CHUNK_SIZE
        bindParams(stmt, params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                applyFallbackMovieRow(rs, targetMovieKeys, remainingLatest, remainingThumb, result)
                if (remainingLatest.isEmpty() && remainingThumb.isEmpty()) break
            }
        }
    }
}

private fun applyFallbackMovieRow(
    rs: java.sql.ResultSet,
    targetMovieKeys: Set<String>,
    remainingLatest: MutableSet<String>,
    remainingThumb: MutableSet<String>,
    result: MutableMap<String, LatestPlayMeta>,
) {
    val rawTitle = rs.getString(4)
    val year = rs.getObject(7)?.let { (it as Number).toInt() }
    val movieKey = normalizeMovieKey(rawTitle, year)
    if (movieKey !in targetMovieKeys) return

    val sid = rs.getString(1)
    val rk = rs.getString(2)
    val thumb = rs.getString(6)?.takeIf { it.isNotBlank() }
    if (remainingLatest.remove(movieKey)) {
        result[movieKey] =
            LatestPlayMeta(
                serverId = sid,
                ratingKey = rk,
                mediaType = rs.getString(3),
                title = rawTitle,
                grandparentTitle = rs.getString(5),
                thumbServerId = if (thumb != null) sid else null,
                thumbRatingKey = if (thumb != null) rk else null,
                thumbPath = thumb,
                year = year,
            )
        if (thumb != null) remainingThumb.remove(movieKey)
    } else if (thumb != null && remainingThumb.remove(movieKey)) {
        result[movieKey]?.let { existing ->
            result[movieKey] = existing.copy(thumbServerId = sid, thumbRatingKey = rk, thumbPath = thumb)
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

private fun selectTopOverviewWithTies(
    totals: Map<String, LongArray>,
    metric: TopMediaSortMetric,
    limit: Int,
    watchedThresholdPercent: Int,
): List<RankedMediaKey> {
    if (limit <= 0 || totals.isEmpty()) return emptyList()
    val comparator =
        when (metric) {
            TopMediaSortMetric.PLAYS ->
                compareByDescending<RankedMediaKey> { it.playCount }.thenByDescending { it.watchDurationSec }
            TopMediaSortMetric.DURATION ->
                compareByDescending<RankedMediaKey> { it.watchDurationSec }.thenByDescending { it.playCount }
        }
    val all =
        totals.entries.map { (key, vals) ->
            RankedMediaKey(
                key = key,
                playCount = vals[0],
                watchDurationSec = vals[1],
                completedPlays = vals[2],
                watchRatioBp = vals[3],
                effectiveCompletions = effectiveCompletions(vals[2], vals[3], watchedThresholdPercent),
            )
        }
    return selectTopKeysWithTies(all, comparator, limit)
}

private fun <T> selectTopKeysWithTies(
    items: List<T>,
    comparator: Comparator<T>,
    limit: Int,
): List<T> {
    if (limit <= 0 || items.isEmpty()) return emptyList()
    val sorted = items.sortedWith(comparator)
    if (sorted.size <= limit) return sorted
    val boundary = sorted[limit - 1]
    val result = ArrayList<T>(limit)
    for (entry in sorted) {
        if (result.size < limit || comparator.compare(entry, boundary) == 0) {
            result += entry
        } else {
            break
        }
    }
    return result
}

private fun selectTopRewatchKeysWithTies(
    items: List<RankedRewatchKey>,
    comparator: Comparator<RankedRewatchKey>,
    limit: Int,
): List<RankedRewatchKey> = selectTopKeysWithTies(items, comparator, limit)

private fun wrappedPersonalMovieKeyComparator(mode: TopMoviesRankingMode): Comparator<RankedMediaKey> =
    when (mode) {
        TopMoviesRankingMode.LONGEST ->
            compareByDescending<RankedMediaKey> { it.effectiveCompletions }
                .thenByDescending { it.watchDurationSec }
                .thenByDescending { it.watchRatioBp }
                .thenByDescending { it.playCount }
        TopMoviesRankingMode.WATCHES, TopMoviesRankingMode.VIEWERS ->
            compareByDescending<RankedMediaKey> { it.effectiveCompletions }
                .thenByDescending { it.watchRatioBp }
                .thenByDescending { it.watchDurationSec }
                .thenByDescending { it.playCount }
    }

private fun wrappedServerWideMovieKeyComparator(): Comparator<RankedMediaKey> =
    compareByDescending<RankedMediaKey> { it.uniqueViewers ?: 0 }
        .thenByDescending { it.effectiveCompletions }
        .thenByDescending { it.watchRatioBp }
        .thenByDescending { it.watchDurationSec }
        .thenByDescending { it.playCount }

private fun wrappedPersonalShowKeyComparator(metric: TopMediaSortMetric): Comparator<RankedMediaKey> =
    when (metric) {
        TopMediaSortMetric.PLAYS ->
            compareByDescending<RankedMediaKey> { it.effectiveCompletions }
                .thenByDescending { it.watchRatioBp }
                .thenByDescending { it.watchDurationSec }
                .thenByDescending { it.playCount }
        TopMediaSortMetric.DURATION ->
            compareByDescending<RankedMediaKey> { if (it.effectiveCompletions > 0L) 1 else 0 }
                .thenByDescending { it.watchDurationSec }
                .thenByDescending { it.effectiveCompletions }
                .thenByDescending { it.watchRatioBp }
                .thenByDescending { it.playCount }
    }

private fun wrappedHybridShowKeyComparator(metric: TopMediaSortMetric): Comparator<RankedMediaKey> =
    when (metric) {
        TopMediaSortMetric.PLAYS ->
            compareByDescending<RankedMediaKey> { it.hybridScore }
                .thenByDescending { it.effectiveCompletions }
                .thenByDescending { it.watchRatioBp }
                .thenByDescending { it.watchDurationSec }
                .thenByDescending { it.playCount }
        TopMediaSortMetric.DURATION ->
            compareByDescending<RankedMediaKey> { it.hybridScore }
                .thenByDescending { it.watchDurationSec }
                .thenByDescending { it.effectiveCompletions }
                .thenByDescending { it.watchRatioBp }
                .thenByDescending { it.playCount }
    }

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

private fun buildHistorySqlFilter(
    scope: StatsQueryScope,
    prefix: String = "",
): SqlFilterClause {
    val clauses = mutableListOf<String>()
    val params = mutableListOf<Any>()
    appendHistoryScopeClauses(clauses, params, scope, prefix = prefix)
    val whereSql = if (clauses.isEmpty()) "" else "WHERE ${clauses.joinToString(" AND ")}"
    return SqlFilterClause(whereSql, params)
}

internal fun appendHistoryScopeClauses(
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

internal fun bindParams(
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

private fun <K> addMediaCounts4(
    target: MutableMap<K, LongArray>,
    key: K,
    plays: Long,
    watchSec: Long,
    completed: Long,
    ratioBp: Long,
) {
    val arr = target.getOrPut(key) { LongArray(4) }
    arr[0] += plays
    arr[1] += watchSec
    arr[2] += completed
    arr[3] += ratioBp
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
            compareByDescending<RewatchedMediaRollupCandidate> { it.rewatchCount ?: 0L }
                .thenByDescending { it.completedPlayCount ?: 0L }
                .thenByDescending { it.watchDurationSec }
                .thenByDescending { it.playCount }
                .thenBy { it.title.lowercase() }
        TopMediaSortMetric.DURATION ->
            compareByDescending<RewatchedMediaRollupCandidate> { it.watchDurationSec }
                .thenByDescending { it.rewatchCount ?: 0L }
                .thenByDescending { it.completedPlayCount ?: 0L }
                .thenByDescending { it.playCount }
                .thenBy { it.title.lowercase() }
    }

internal fun topTrackCandidateComparator(metric: TopMediaSortMetric): Comparator<TopTrackRollupCandidate> =
    when (metric) {
        TopMediaSortMetric.PLAYS ->
            compareByDescending<TopTrackRollupCandidate> { it.playCount }
                .thenByDescending { it.listenDurationSec }
                .thenBy { it.title.lowercase() }
                .thenBy { it.artist.orEmpty().lowercase() }
        TopMediaSortMetric.DURATION ->
            compareByDescending<TopTrackRollupCandidate> { it.listenDurationSec }
                .thenByDescending { it.playCount }
                .thenBy { it.title.lowercase() }
                .thenBy { it.artist.orEmpty().lowercase() }
    }

private class TrackAggregationBucket(
    var serverId: String,
    var ratingKey: String,
    var title: String,
    var artist: String?,
    var album: String?,
) {
    var thumbPath: String? = null
    var latestThumbServerId: String? = null
    var latestThumbRatingKey: String? = null
    var playCount: Long = 0L
    var listenDurationSec: Long = 0L
    val listeners = HashSet<String>()
}

private const val TRACK_COL_SERVER_ID = 1
private const val TRACK_COL_RATING_KEY = 2
private const val TRACK_COL_TITLE = 3
private const val TRACK_COL_PARENT_TITLE = 4
private const val TRACK_COL_GRANDPARENT_TITLE = 5
private const val TRACK_COL_THUMB_PATH = 6
private const val TRACK_COL_WATCHED_SEC = 7
private const val TRACK_COL_VIEWER_ID = 8

private fun resolveMediaDimReadMode(jdbc: Connection): MediaDimReadMode {
    val missingMediaDim = hasMissingMediaDimSql(jdbc)
    return when {
        !missingMediaDim -> MediaDimReadMode.DIM_ONLY
        !hasAnyMediaDimSql(jdbc) -> MediaDimReadMode.LEGACY_ONLY
        else -> MediaDimReadMode.MIXED
    }
}

private enum class MediaDimReadMode {
    DIM_ONLY,
    LEGACY_ONLY,
    MIXED,
}

private fun MediaDimReadMode.mediaJoinSql(): String =
    when (this) {
        MediaDimReadMode.DIM_ONLY -> "JOIN history_media_dim m ON m.id = p.media_dim_id "
        MediaDimReadMode.LEGACY_ONLY -> ""
        MediaDimReadMode.MIXED -> "LEFT JOIN history_media_dim m ON m.id = p.media_dim_id "
    }

private fun MediaDimReadMode.mediaColSql(col: String): String =
    when (this) {
        MediaDimReadMode.DIM_ONLY -> "m.$col"
        MediaDimReadMode.LEGACY_ONLY -> "p.$col"
        MediaDimReadMode.MIXED -> effMedia(col)
    }

private fun buildTopMusicTracksQuery(
    jdbc: Connection,
    scope: StatsQueryScope,
    isPersonal: Boolean,
): Pair<String, List<Any>>? {
    val mode = resolveMediaDimReadMode(jdbc)
    if (mode == MediaDimReadMode.DIM_ONLY) {
        val hasAnyTrackDim =
            jdbc
                .prepareStatement("SELECT 1 FROM history_media_dim WHERE LOWER(media_type) = 'track' LIMIT 1")
                .use { stmt -> stmt.executeQuery().use { rs -> rs.next() } }
        if (!hasAnyTrackDim) return null
    }
    val clauses = mutableListOf("LOWER(${mode.mediaColSql("media_type")}) = 'track'")
    val params = mutableListOf<Any>()
    appendHistoryScopeClauses(clauses, params, scope, prefix = "p.")
    val whereSql = "WHERE ${clauses.joinToString(" AND ")}"
    val selectCols =
        "p.server_id, p.rating_key, ${mode.mediaColSql("title")}, ${mode.mediaColSql("parent_title")}, " +
            "${mode.mediaColSql("grandparent_title")}, ${mode.mediaColSql("thumb_path")}, p.watched_duration_sec"
    val sql =
        if (isPersonal) {
            "SELECT $selectCols FROM playback_history p ${mode.mediaJoinSql()}$whereSql ORDER BY p.stopped_at_ms ASC, p.id ASC"
        } else {
            "SELECT $selectCols, COALESCE(amu.account_id, p.user_id) " +
                "FROM playback_history p ${mode.mediaJoinSql()}" +
                "LEFT JOIN auth_account_media_users amu ON amu.media_user_id = p.user_id " +
                "$whereSql ORDER BY p.stopped_at_ms ASC, p.id ASC"
        }
    return sql to params
}

/**
 * Aggregates music (`media_type = 'track'`) plays across [scope] into listening totals and ranked top tracks,
 * normalized by `(artist, title)` so cross-server plays of the same song merge cleanly.
 */
internal fun queryTopMusicTracks(
    tx: JdbcTransaction,
    scope: StatsQueryScope,
    metric: TopMediaSortMetric,
    limit: Int,
): TopMusicStatsRollup {
    if (scope.fromMs != null && scope.toMs != null && scope.fromMs > scope.toMs) return TopMusicStatsRollup.EMPTY

    val jdbc = tx.connection.connection as Connection
    val isPersonal = scope.userIds != null
    val (sql, params) = buildTopMusicTracksQuery(jdbc, scope, isPersonal) ?: return TopMusicStatsRollup.EMPTY

    var totalPlays = 0L
    var totalListenDurationSec = 0L
    val buckets = HashMap<String, TrackAggregationBucket>()
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val serverId = rs.getString(TRACK_COL_SERVER_ID)
                val ratingKey = rs.getString(TRACK_COL_RATING_KEY)
                val title = rs.getString(TRACK_COL_TITLE)
                val album = rs.getString(TRACK_COL_PARENT_TITLE)?.trim()?.takeIf { it.isNotEmpty() }
                val artist = rs.getString(TRACK_COL_GRANDPARENT_TITLE)?.trim()?.takeIf { it.isNotEmpty() }
                val thumbPath = rs.getString(TRACK_COL_THUMB_PATH)?.trim()?.takeIf { it.isNotEmpty() }
                val listenSec = rs.getInt(TRACK_COL_WATCHED_SEC).coerceAtLeast(0).toLong()

                totalPlays++
                totalListenDurationSec += listenSec
                val trackKey = normalizeTrackKey(artist, title)
                val bucket =
                    buckets.getOrPut(trackKey) {
                        TrackAggregationBucket(
                            serverId = serverId,
                            ratingKey = ratingKey,
                            title = title,
                            artist = artist,
                            album = album,
                        )
                    }
                bucket.serverId = serverId
                bucket.ratingKey = ratingKey
                bucket.title = title
                if (artist != null) bucket.artist = artist
                if (album != null) bucket.album = album
                if (thumbPath != null) {
                    bucket.thumbPath = thumbPath
                    bucket.latestThumbServerId = serverId
                    bucket.latestThumbRatingKey = ratingKey
                }
                bucket.playCount++
                bucket.listenDurationSec += listenSec
                if (!isPersonal) {
                    bucket.listeners += rs.getString(TRACK_COL_VIEWER_ID)
                }
            }
        }
    }

    if (buckets.isEmpty()) return TopMusicStatsRollup.EMPTY
    val safeLimit = limit.coerceAtLeast(0)
    val ranked =
        if (safeLimit == 0) {
            emptyList()
        } else {
            buckets.values
                .map { bucket ->
                    val resolvedServerId = bucket.latestThumbServerId ?: bucket.serverId
                    val resolvedRatingKey = bucket.latestThumbRatingKey ?: bucket.ratingKey
                    TopTrackRollupCandidate(
                        ratingKey = resolvedRatingKey,
                        title = bucket.title,
                        artist = bucket.artist,
                        album = bucket.album,
                        playCount = bucket.playCount,
                        listenDurationSec = bucket.listenDurationSec,
                        thumbPath = bucket.thumbPath,
                        serverId = resolvedServerId,
                        uniqueListeners = if (isPersonal) null else bucket.listeners.size,
                    )
                }.sortedWith(topTrackCandidateComparator(metric))
                .take(safeLimit)
        }
    return TopMusicStatsRollup(
        totalPlays = totalPlays,
        totalListenDurationSec = totalListenDurationSec,
        uniqueTracksCount = buckets.size,
        topTracks = ranked,
    )
}

internal const val BULK_IMPORT_MOVIE_DAY_THRESHOLD = 20

private const val COL_SERVER_ID = 1
private const val COL_RATING_KEY = 2
private const val COL_TITLE = 3
private const val COL_YEAR = 4
private const val COL_THUMB_PATH = 5
private const val COL_DURATION_MS = 6
private const val COL_WATCHED_DURATION_SEC = 7
private const val COL_PAUSED_DURATION_SEC = 8
private const val COL_COMPLETION_PERCENT = 9
private const val COL_IS_WATCHED = 10
private const val COL_STARTED_AT_MS = 11
private const val COL_STOPPED_AT_MS = 12
private const val COL_ADDED_AT_MS = 13
private const val COL_CACHED_SECTION_KEY = 14

private const val BULK_PARAM_SERVER_ID = 1
private const val BULK_PARAM_SECTION_KEY = 2
private const val BULK_PARAM_DAY_START_MS = 3
private const val BULK_PARAM_DAY_END_MS = 4

/**
 * Fetches personal movie plays for Wrapped highlights, left-joining `media_items_cache` for library arrival timestamps.
 * Bounded to a single canonical viewer's [userIds] and `[fromMs, toMs]` window via existing indexes.
 */
internal fun queryPersonalMoviePlaysForHighlights(
    tx: JdbcTransaction,
    serverId: String?,
    userIds: Set<String>,
    fromMs: Long,
    toMs: Long,
): List<PersonalMoviePlayRow> {
    if (userIds.isEmpty() || fromMs > toMs) return emptyList()
    val jdbc = tx.connection.connection as Connection
    val clauses = mutableListOf<String>()
    val params = mutableListOf<Any>()
    appendHistoryScopeClauses(
        clauses = clauses,
        params = params,
        scope = StatsQueryScope(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs),
        prefix = "ph.",
    )
    clauses += "LOWER(${effMedia("media_type", p = "ph")}) = 'movie'"
    val whereSql = "WHERE ${clauses.joinToString(" AND ")}"
    val sql =
        """
        SELECT ph.server_id,
               ph.rating_key,
               ${effMedia("title", p = "ph")},
               ${effMedia("year", p = "ph")},
               ${effMedia("thumb_path", p = "ph")},
               ${effMedia("duration_ms", p = "ph")},
               ph.watched_duration_sec,
               ph.paused_duration_sec,
               ph.completion_percent,
               ph.is_watched,
               ph.started_at_ms,
               ph.stopped_at_ms,
               mic.added_at_ms,
               mic.section_key
        FROM playback_history ph
        LEFT JOIN history_media_dim m ON m.id = ph.media_dim_id
        LEFT JOIN media_items_cache mic
               ON mic.server_id = ph.server_id
              AND mic.rating_key = ph.rating_key
        $whereSql
        ORDER BY ph.stopped_at_ms ASC, ph.id ASC
        """.trimIndent()
    val rows = ArrayList<PersonalMoviePlayRow>()
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                rows +=
                    PersonalMoviePlayRow(
                        serverId = rs.getString(COL_SERVER_ID),
                        ratingKey = rs.getString(COL_RATING_KEY),
                        title = rs.getString(COL_TITLE),
                        year = rs.getObject(COL_YEAR)?.let { (it as Number).toInt() },
                        thumbPath = rs.getString(COL_THUMB_PATH),
                        durationMs = rs.getLong(COL_DURATION_MS),
                        watchedDurationSec = rs.getInt(COL_WATCHED_DURATION_SEC),
                        pausedDurationSec = rs.getInt(COL_PAUSED_DURATION_SEC),
                        completionPercent = rs.getDouble(COL_COMPLETION_PERCENT),
                        isWatched = rs.getBoolean(COL_IS_WATCHED),
                        startedAtMs = rs.getLong(COL_STARTED_AT_MS),
                        stoppedAtMs = rs.getLong(COL_STOPPED_AT_MS),
                        addedAtMs = rs.getObject(COL_ADDED_AT_MS)?.let { (it as Number).toLong() },
                        cachedSectionKey = rs.getString(COL_CACHED_SECTION_KEY),
                    )
            }
        }
    }
    return rows
}

/**
 * Identifies `(serverId, sectionKey, utcAddedDay)` buckets whose cached movie count in `media_items_cache`
 * exceeds [threshold], protecting `instantWatch` from NAS/library migrations. Uses `idx_media_items_cache_section_added`.
 */
internal fun queryBulkImportedMovieDays(
    tx: JdbcTransaction,
    buckets: Set<MovieImportDayBucket>,
    threshold: Int = BULK_IMPORT_MOVIE_DAY_THRESHOLD,
): Set<MovieImportDayBucket> {
    if (buckets.isEmpty()) return emptySet()
    val jdbc = tx.connection.connection as Connection
    val sql =
        """
        SELECT COUNT(*)
        FROM media_items_cache
        WHERE server_id = ?
          AND section_key = ?
          AND added_at_ms >= ?
          AND added_at_ms <= ?
          AND LOWER(media_type) = 'movie'
        """.trimIndent()
    val bulkDays = HashSet<MovieImportDayBucket>()
    jdbc.prepareStatement(sql).use { stmt ->
        for (bucket in buckets) {
            val dayStartMs = bucket.utcAddedDay * MILLIS_PER_UTC_DAY
            val dayEndMs = (bucket.utcAddedDay + 1L) * MILLIS_PER_UTC_DAY - 1L
            stmt.setString(BULK_PARAM_SERVER_ID, bucket.serverId)
            stmt.setString(BULK_PARAM_SECTION_KEY, bucket.sectionKey)
            stmt.setLong(BULK_PARAM_DAY_START_MS, dayStartMs)
            stmt.setLong(BULK_PARAM_DAY_END_MS, dayEndMs)
            stmt.executeQuery().use { rs ->
                if (rs.next() && rs.getLong(1) > threshold.toLong()) {
                    bulkDays += bucket
                }
            }
        }
    }
    return bulkDays
}
