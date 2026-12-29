package app.hononeko.miru.persistence.rollup

import app.hononeko.miru.analytics.rollup.DEFAULT_WATCHED_THRESHOLD_PERCENT
import app.hononeko.miru.analytics.rollup.EFFECTIVE_COMPLETIONS_OFFSET_BP
import app.hononeko.miru.analytics.rollup.MONTHS_PER_YEAR
import app.hononeko.miru.analytics.rollup.effectiveCompletions
import app.hononeko.miru.analytics.rollup.effectiveCompletionsDivisor
import app.hononeko.miru.analytics.rollup.hybridSublinearWeight
import app.hononeko.miru.analytics.rollup.topCandidateComparator
import app.hononeko.miru.analytics.rollup.watchRatioToBp
import app.hononeko.miru.domain.MediaPlaybackSemantics
import app.hononeko.miru.domain.normalizeMovieKey
import app.hononeko.miru.domain.normalizeShowKey
import app.hononeko.miru.domain.parseMovieKey
import app.hononeko.miru.persistence.PreparedQuery
import app.hononeko.miru.persistence.SqlDialectOps
import app.hononeko.miru.persistence.buildSql
import app.hononeko.miru.persistence.buildWhere
import app.hononeko.miru.persistence.jdbcConnection
import app.hononeko.miru.persistence.model.TopMediaRankingStrategy
import app.hononeko.miru.persistence.model.TopMediaRollupCandidate
import app.hononeko.miru.persistence.model.TopMediaSortMetric
import app.hononeko.miru.persistence.model.TopMediaStatsRollup
import app.hononeko.miru.persistence.model.TopMoviesRankingMode
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection

private const val SECONDS_PER_HOUR = 3_600.0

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

    val jdbc = tx.jdbcConnection()
    val dialect = SqlDialectOps.forConnection(jdbc)
    val rollupsReady = isRollupStateReady(jdbc)
    val ranked =
        when (rankingStrategy) {
            TopMediaRankingStrategy.OVERVIEW ->
                queryTopMediaOverview(jdbc, dialect, scope, split, movieMetric, showMetric, limit, watchedThresholdPercent, rollupsReady)
            TopMediaRankingStrategy.WRAPPED ->
                if (scope.userIds != null) {
                    queryTopMediaWrappedPersonal(jdbc, dialect, scope, split, showMetric, limit, watchedThresholdPercent, rollupsReady)
                } else {
                    queryTopMediaWrappedServerWide(jdbc, dialect, scope, split, showMetric, limit, watchedThresholdPercent, rollupsReady)
                }
        }

    val topMovies = resolveMovieCandidates(jdbc, scope, ranked.movies, ranked.movieComparator, limit)
    val topShows = resolveShowCandidates(jdbc, scope, ranked.shows, ranked.showComparator, limit)
    val topChannels = resolveChannelCandidates(jdbc, scope, ranked.channels, ranked.channelComparator, limit)

    return TopMediaStatsRollup(
        uniqueMoviesCount = ranked.uniqueMoviesCount,
        uniqueShowsCount = ranked.uniqueShowsCount,
        topMovies = topMovies,
        topShows = topShows,
        topMoviesRankingMode = ranked.topMoviesRankingMode,
        uniqueChannelsCount = ranked.uniqueChannelsCount,
        topChannels = topChannels,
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
    val uniqueChannelsCount: Int = 0,
    val channels: List<RankedMediaKey> = emptyList(),
    val channelComparator: Comparator<Pair<RankedMediaKey, TopMediaRollupCandidate>> = showComparator,
)

@Suppress("LongParameterList")
private fun queryTopMediaOverview(
    jdbc: Connection,
    dialect: SqlDialectOps,
    scope: StatsQueryScope,
    split: MonthlyRangeSplit,
    movieMetric: TopMediaSortMetric,
    showMetric: TopMediaSortMetric,
    limit: Int,
    watchedThresholdPercent: Int,
    rollupsReady: Boolean,
): RankedTopMediaOutcome {
    val canUseYearlyRollup =
        rollupsReady &&
            scope.userIds == null &&
            limit > 0 &&
            split.isFullMonthsOnly &&
            (split.fullFromMonth == null || Math.floorMod(split.fullFromMonth, MONTHS_PER_YEAR) == 0) &&
            (split.fullToMonth == null || Math.floorMod(split.fullToMonth, MONTHS_PER_YEAR) == MONTHS_PER_YEAR - 1)

    val ranked =
        if (canUseYearlyRollup) {
            queryYearlyRollupsRankedSql(
                jdbc = jdbc,
                dialect = dialect,
                serverId = scope.serverId,
                fromYear = split.fullFromMonth?.let { Math.floorDiv(it, MONTHS_PER_YEAR) },
                toYear = split.fullToMonth?.let { Math.floorDiv(it, MONTHS_PER_YEAR) },
                movieMetric = movieMetric,
                showMetric = showMetric,
                limit = limit,
                watchedThresholdPercent = watchedThresholdPercent,
            )
        } else if (rollupsReady && split.isFullMonthsOnly && limit > 0) {
            queryMonthlyRollupsRankedSql(
                jdbc = jdbc,
                dialect = dialect,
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
            val channelTotals = HashMap<String, LongArray>()
            if (!rollupsReady) {
                foldPartialMonthlyMediaSql(jdbc, dialect, scope, scope.fromMs, scope.toMs, movieTotals, showTotals, channelTotals)
            } else {
                if (split.hasFullMonths) {
                    foldFullMonthlyMediaSql(jdbc, dialect, scope, split, movieTotals, showTotals, channelTotals)
                }
                for (partial in listOfNotNull(split.partialStart, split.partialEnd)) {
                    foldPartialMediaViaDailyRollups(jdbc, dialect, scope, partial, movieTotals, showTotals, channelTotals)
                }
            }
            RankedMediaRollupResult(
                uniqueMoviesCount = movieTotals.size,
                uniqueShowsCount = showTotals.size,
                movies = selectTopOverviewWithTies(movieTotals, movieMetric, limit, watchedThresholdPercent),
                shows = selectTopOverviewWithTies(showTotals, showMetric, limit, watchedThresholdPercent),
                uniqueChannelsCount = channelTotals.size,
                channels = selectTopOverviewWithTies(channelTotals, showMetric, limit, watchedThresholdPercent),
            )
        }
    return RankedTopMediaOutcome(
        uniqueMoviesCount = ranked.uniqueMoviesCount,
        uniqueShowsCount = ranked.uniqueShowsCount,
        movies = ranked.movies,
        shows = ranked.shows,
        movieComparator = compareBy(topCandidateComparator(movieMetric)) { it.second },
        showComparator = compareBy(topCandidateComparator(showMetric)) { it.second },
        uniqueChannelsCount = ranked.uniqueChannelsCount,
        channels = ranked.channels,
        channelComparator = compareBy(topCandidateComparator(showMetric)) { it.second },
    )
}

@Suppress("LongParameterList")
private fun queryTopMediaWrappedPersonal(
    jdbc: Connection,
    dialect: SqlDialectOps,
    scope: StatsQueryScope,
    split: MonthlyRangeSplit,
    showMetric: TopMediaSortMetric,
    limit: Int,
    watchedThresholdPercent: Int,
    rollupsReady: Boolean,
): RankedTopMediaOutcome {
    val movieTotals = HashMap<String, LongArray>()
    val showTotals = HashMap<String, LongArray>()
    if (!rollupsReady) {
        foldPartialMonthlyMediaSql(jdbc, dialect, scope, scope.fromMs, scope.toMs, movieTotals, showTotals)
    } else {
        if (split.hasFullMonths) {
            foldFullMonthlyMediaSql(jdbc, dialect, scope, split, movieTotals, showTotals)
        }
        for (partial in listOfNotNull(split.partialStart, split.partialEnd)) {
            foldPartialMediaViaDailyRollups(jdbc, dialect, scope, partial, movieTotals, showTotals)
        }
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
    dialect: SqlDialectOps,
    scope: StatsQueryScope,
    split: MonthlyRangeSplit,
    showMetric: TopMediaSortMetric,
    limit: Int,
    watchedThresholdPercent: Int,
    rollupsReady: Boolean,
): RankedTopMediaOutcome {
    if (rollupsReady && split.isFullMonthsOnly && limit > 0) {
        return queryTopMediaWrappedServerWideFullMonthsSql(jdbc, dialect, scope, split, showMetric, limit, watchedThresholdPercent)
    }

    val movieByKeyAndViewer = HashMap<String, MutableMap<String, LongArray>>()
    val showByKeyAndViewer = HashMap<String, MutableMap<String, LongArray>>()
    val distinctMovieViewers = HashSet<String>()

    if (!rollupsReady) {
        foldPartialMonthlyMediaByViewerSql(
            jdbc,
            dialect,
            scope,
            scope.fromMs,
            scope.toMs,
            movieByKeyAndViewer,
            showByKeyAndViewer,
            distinctMovieViewers,
        )
    } else {
        if (split.hasFullMonths) {
            foldFullMonthlyMediaByViewerSql(jdbc, dialect, scope, split, movieByKeyAndViewer, showByKeyAndViewer, distinctMovieViewers)
        }
        for (partial in listOfNotNull(split.partialStart, split.partialEnd)) {
            foldPartialMonthlyMediaByViewerSql(
                jdbc,
                dialect,
                scope,
                partial.fromMs,
                partial.toMs,
                movieByKeyAndViewer,
                showByKeyAndViewer,
                distinctMovieViewers,
            )
        }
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

@Suppress("LongMethod")
private fun queryTopMediaWrappedServerWideFullMonthsSql(
    jdbc: Connection,
    dialect: SqlDialectOps,
    scope: StatsQueryScope,
    split: MonthlyRangeSplit,
    showMetric: TopMediaSortMetric,
    limit: Int,
    watchedThresholdPercent: Int,
): RankedTopMediaOutcome {
    val cast = dialect.bigintCastSuffix
    val divisor = effectiveCompletionsDivisor(watchedThresholdPercent)
    val movieWhere =
        buildWhere(dialect) {
            andRaw("r.media_type = 'movie'")
            andMonthlyRollupScope(scope.serverId, userIds = null, split.fullFromMonth, split.fullToMonth, prefix = SqlColumnPrefix.R)
        }
    val movieQuery =
        buildSql(dialect) {
            append(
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
                """.trimIndent(),
            )
            append("\n")
            appendQuery(movieWhere)
            append(
                """

                    GROUP BY r.media_key, COALESCE(amu.account_id, r.user_id)
                ),
                with_e AS (
                    SELECT media_key, viewer_id, pc, wd, cp, wr,
                           CASE WHEN cp <= 0 OR wr <= 0 THEN 0
                                WHEN cp < ((wr + $EFFECTIVE_COMPLETIONS_OFFSET_BP) / :divisor) THEN cp
                                ELSE ((wr + $EFFECTIVE_COMPLETIONS_OFFSET_BP) / :divisor)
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
                WHERE rnk <= :limit
                """.trimIndent(),
            )
            bind("divisor", divisor)
            bind("limit", limit)
        }

    val movieCandidates = ArrayList<RankedMediaKey>()
    var uniqueMovies = 0
    var totalMovieViewers = 0
    var maxMovieEff = 0L
    movieQuery.forEachRow(jdbc, dialect) { rs ->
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

    val showWhere =
        buildWhere(dialect) {
            andRaw("r.media_type = 'episode'")
            andMonthlyRollupScope(scope.serverId, userIds = null, split.fullFromMonth, split.fullToMonth, prefix = SqlColumnPrefix.R)
        }
    val showQuery =
        buildSql(dialect) {
            append(
                "SELECT r.media_key, COALESCE(amu.account_id, r.user_id), " +
                    "SUM(r.play_count)$cast, SUM(r.watch_duration_sec)$cast, " +
                    "SUM(r.completed_plays)$cast, SUM(r.watch_ratio_bp)$cast " +
                    "FROM monthly_media_rollups r " +
                    "LEFT JOIN auth_account_media_users amu ON amu.media_user_id = r.user_id ",
            )
            appendQuery(showWhere)
            append(" GROUP BY r.media_key, COALESCE(amu.account_id, r.user_id)")
        }
    val showByKeyAndViewer = HashMap<String, MutableMap<String, LongArray>>()
    showQuery.forEachRow(jdbc, dialect) { rs ->
        addMediaCounts4(
            target = showByKeyAndViewer.getOrPut(rs.getString(1)) { HashMap() },
            key = rs.getString(2),
            plays = rs.getLong(3),
            watchSec = rs.getLong(4),
            completed = rs.getLong(5),
            ratioBp = rs.getLong(6),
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

private fun resolveChannelCandidates(
    jdbc: Connection,
    scope: StatsQueryScope,
    candidates: List<RankedMediaKey>,
    comparator: Comparator<Pair<RankedMediaKey, TopMediaRollupCandidate>>,
    limit: Int,
): List<TopMediaRollupCandidate> {
    if (candidates.isEmpty() || limit <= 0) return emptyList()
    val metaByKey = lookupLatestChannelMetadataFromDims(jdbc, scope, candidates.map { it.key })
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
                    completedPlayCount = 0L,
                    uniqueViewers = candidate.uniqueViewers,
                )
            candidate to resolved
        }.sortedWith(comparator)
        .take(limit)
        .map { it.second }
}


private data class RankedMediaRollupResult(
    val uniqueMoviesCount: Int,
    val uniqueShowsCount: Int,
    val movies: List<RankedMediaKey>,
    val shows: List<RankedMediaKey>,
    val uniqueChannelsCount: Int = 0,
    val channels: List<RankedMediaKey> = emptyList(),
)

private fun queryYearlyRollupsRankedSql(
    jdbc: Connection,
    dialect: SqlDialectOps,
    serverId: String?,
    fromYear: Int?,
    toYear: Int?,
    movieMetric: TopMediaSortMetric,
    showMetric: TopMediaSortMetric,
    limit: Int,
    watchedThresholdPercent: Int,
): RankedMediaRollupResult {
    val where =
        buildWhere(dialect) {
            serverId?.let {
                and {
                    append("server_id = ")
                    param(it)
                }
            }
            fromYear?.let {
                and {
                    append("utc_year >= ")
                    param(it)
                }
            }
            toYear?.let {
                and {
                    append("utc_year <= ")
                    param(it)
                }
            }
            andRaw("media_type IN ('movie', 'episode', 'live_tv')")
        }
    return executeRankedMediaRollupQuery(
        jdbc = jdbc,
        dialect = dialect,
        table = RankedMediaRollupTable.YEARLY,
        where = where,
        movieMetric = movieMetric,
        showMetric = showMetric,
        limit = limit,
        watchedThresholdPercent = watchedThresholdPercent,
    )
}

private fun queryMonthlyRollupsRankedSql(
    jdbc: Connection,
    dialect: SqlDialectOps,
    serverId: String?,
    userIds: Set<String>?,
    fromMonth: Int?,
    toMonth: Int?,
    movieMetric: TopMediaSortMetric,
    showMetric: TopMediaSortMetric,
    limit: Int,
    watchedThresholdPercent: Int,
): RankedMediaRollupResult {
    val table = if (userIds == null) RankedMediaRollupTable.SERVER_MONTHLY else RankedMediaRollupTable.USER_MONTHLY
    val where =
        buildWhere(dialect) {
            andMonthlyRollupScope(serverId, userIds, fromMonth, toMonth)
            andRaw("media_type IN ('movie', 'episode', 'live_tv')")
        }
    return executeRankedMediaRollupQuery(
        jdbc = jdbc,
        dialect = dialect,
        table = table,
        where = where,
        movieMetric = movieMetric,
        showMetric = showMetric,
        limit = limit,
        watchedThresholdPercent = watchedThresholdPercent,
    )
}

private enum class RankedMediaRollupTable(
    val tableName: String,
) {
    YEARLY("yearly_media_rollups"),
    SERVER_MONTHLY("server_monthly_media_rollups"),
    USER_MONTHLY("monthly_media_rollups"),
}

private fun executeRankedMediaRollupQuery(
    jdbc: Connection,
    dialect: SqlDialectOps,
    table: RankedMediaRollupTable,
    where: PreparedQuery,
    movieMetric: TopMediaSortMetric,
    showMetric: TopMediaSortMetric,
    limit: Int,
    watchedThresholdPercent: Int,
): RankedMediaRollupResult {
    val cast = dialect.bigintCastSuffix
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
    val query =
        buildSql(dialect) {
            append(
                """
                WITH agg AS (
                    SELECT media_type, media_key,
                           SUM(play_count)$cast AS pc,
                           SUM(watch_duration_sec)$cast AS wd,
                           SUM(completed_plays)$cast AS cp,
                           SUM(watch_ratio_bp)$cast AS wr
                    FROM ${table.tableName}
                """.trimIndent(),
            )
            append("\n")
            appendQuery(where)
            append(
                """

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
                WHERE rnk <= 
                """.trimIndent(),
            )
            param(limit)
        }

    var uniqueMovies = 0
    var uniqueShows = 0
    var uniqueChannels = 0
    val movies = ArrayList<RankedMediaKey>()
    val shows = ArrayList<RankedMediaKey>()
    val channels = ArrayList<RankedMediaKey>()
    query.forEachRow(jdbc, dialect) { rs ->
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
        when (mediaType) {
            "movie" -> {
                uniqueMovies = uniqueCount
                movies += entry
            }
            "episode" -> {
                uniqueShows = uniqueCount
                shows += entry
            }
            "live_tv" -> {
                uniqueChannels = uniqueCount
                channels += entry
            }
        }
    }
    return RankedMediaRollupResult(uniqueMovies, uniqueShows, movies, shows, uniqueChannels, channels)
}

private fun foldFullMonthlyMediaSql(
    jdbc: Connection,
    dialect: SqlDialectOps,
    scope: StatsQueryScope,
    split: MonthlyRangeSplit,
    movieTotals: MutableMap<String, LongArray>,
    showTotals: MutableMap<String, LongArray>,
    channelTotals: MutableMap<String, LongArray>? = null,
) {
    val cast = dialect.bigintCastSuffix
    val tableName = if (scope.userIds == null) "server_monthly_media_rollups" else "monthly_media_rollups"
    val mediaInClause =
        if (channelTotals != null) {
            "media_type IN ('movie', 'episode', 'live_tv')"
        } else {
            "media_type IN ('movie', 'episode')"
        }
    val where =
        buildWhere(dialect) {
            andMonthlyRollupScope(scope.serverId, scope.userIds, split.fullFromMonth, split.fullToMonth)
            andRaw(mediaInClause)
        }
    val query =
        buildSql(dialect) {
            append(
                "SELECT media_type, media_key, SUM(play_count)$cast, SUM(watch_duration_sec)$cast, " +
                    "SUM(completed_plays)$cast, SUM(watch_ratio_bp)$cast " +
                    "FROM $tableName ",
            )
            appendQuery(where)
            append(" GROUP BY media_type, media_key")
        }
    query.forEachRow(jdbc, dialect) { rs ->
        val target =
            when (rs.getString(1)) {
                "movie" -> movieTotals
                "episode" -> showTotals
                "live_tv" -> channelTotals
                else -> null
            } ?: return@forEachRow
        addMediaCounts4(target, rs.getString(2), rs.getLong(3), rs.getLong(4), rs.getLong(5), rs.getLong(6))
    }
}

private fun foldPartialMediaViaDailyRollups(
    jdbc: Connection,
    dialect: SqlDialectOps,
    scope: StatsQueryScope,
    partial: TimeRange,
    movieTotals: MutableMap<String, LongArray>,
    showTotals: MutableMap<String, LongArray>,
    channelTotals: MutableMap<String, LongArray>? = null,
) {
    val daySplit = splitRangeByUtcDay(partial.fromMs, partial.toMs)
    if (daySplit.hasFullDays) {
        foldFullDailyMediaSql(jdbc, dialect, scope, daySplit, movieTotals, showTotals, channelTotals)
    }
    for (dayPartial in listOfNotNull(daySplit.partialStart, daySplit.partialEnd)) {
        foldPartialMonthlyMediaSql(jdbc, dialect, scope, dayPartial.fromMs, dayPartial.toMs, movieTotals, showTotals, channelTotals)
    }
}

private fun foldFullDailyMediaSql(
    jdbc: Connection,
    dialect: SqlDialectOps,
    scope: StatsQueryScope,
    split: DailyRangeSplit,
    movieTotals: MutableMap<String, LongArray>,
    showTotals: MutableMap<String, LongArray>,
    channelTotals: MutableMap<String, LongArray>? = null,
) {
    val cast = dialect.bigintCastSuffix
    val tableName = if (scope.userIds == null) "server_daily_media_rollups" else "daily_media_rollups"
    val mediaInClause =
        if (channelTotals != null) {
            "media_type IN ('movie', 'episode', 'live_tv')"
        } else {
            "media_type IN ('movie', 'episode')"
        }
    val where =
        buildWhere(dialect) {
            andDailyRollupScope(scope.serverId, scope.userIds, split.fullFromDay, split.fullToDay)
            andRaw(mediaInClause)
        }
    val query =
        buildSql(dialect) {
            append(
                "SELECT media_type, media_key, SUM(play_count)$cast, SUM(watch_duration_sec)$cast, " +
                    "SUM(completed_plays)$cast, SUM(watch_ratio_bp)$cast " +
                    "FROM $tableName ",
            )
            appendQuery(where)
            append(" GROUP BY media_type, media_key")
        }
    query.forEachRow(jdbc, dialect) { rs ->
        val target =
            when (rs.getString(1)) {
                "movie" -> movieTotals
                "episode" -> showTotals
                "live_tv" -> channelTotals
                else -> null
            } ?: return@forEachRow
        addMediaCounts4(target, rs.getString(2), rs.getLong(3), rs.getLong(4), rs.getLong(5), rs.getLong(6))
    }
}

@Suppress("LongParameterList")
private fun foldPartialMonthlyMediaSql(
    jdbc: Connection,
    dialect: SqlDialectOps,
    scope: StatsQueryScope,
    fromMs: Long?,
    toMs: Long?,
    movieTotals: MutableMap<String, LongArray>,
    showTotals: MutableMap<String, LongArray>,
    channelTotals: MutableMap<String, LongArray>? = null,
) {
    val cast = dialect.bigintCastSuffix
    val ratioExpr = dialect.watchRatioBpExpr("p.watched_duration_sec", "m.duration_ms", "p.is_watched")
    val mediaFilter =
        if (channelTotals != null) {
            "LOWER(m.media_type) IN ('movie', 'episode', 'live_tv')"
        } else {
            "LOWER(m.media_type) IN ('movie', 'episode')"
        }
    val where =
        buildWhere(dialect) {
            andRaw(mediaFilter)
            andHistoryScope(scope.copy(fromMs = fromMs, toMs = toMs), prefix = SqlColumnPrefix.P)
        }
    val query =
        buildSql(dialect) {
            append(
                "SELECT m.media_type, m.title, m.grandparent_title, m.year, p.is_watched, " +
                    "COUNT(*)$cast, COALESCE(SUM(p.watched_duration_sec)$cast, 0), " +
                    "COALESCE(SUM(CASE WHEN p.watched_duration_sec > 0 THEN p.watched_duration_sec$cast ELSE 0 END), 0), " +
                    "COALESCE(SUM($ratioExpr)$cast, 0) " +
                    "FROM playback_history p " +
                    "JOIN history_media_dim m ON m.id = p.media_dim_id ",
            )
            appendQuery(where)
            append(" GROUP BY p.media_dim_id, p.is_watched, m.media_type, m.title, m.grandparent_title, m.year")
        }
    query.forEachRow(jdbc, dialect) { rs ->
        foldPartialMonthlyMediaRow(rs, movieTotals, showTotals, channelTotals)
    }
}

private fun foldPartialMonthlyMediaRow(
    rs: java.sql.ResultSet,
    movieTotals: MutableMap<String, LongArray>,
    showTotals: MutableMap<String, LongArray>,
    channelTotals: MutableMap<String, LongArray>?,
) {
    val mediaType = rs.getString(1)
    val title = rs.getString(2)
    val grandparentTitle = rs.getString(3)
    val year = rs.getObject(4)?.let { (it as Number).toInt() }
    val isWatched = rs.getBoolean(5)
    val playCount = rs.getLong(6)
    val watchSec = rs.getLong(7)
    val posWatchSec = rs.getLong(8)
    val ratioBp = rs.getLong(9)
    val completed = if (isWatched) playCount else 0L
    when {
        mediaType.equals("movie", ignoreCase = true) ->
            addMediaCounts4(movieTotals, normalizeMovieKey(title, year), playCount, watchSec, completed, ratioBp)
        mediaType.equals("episode", ignoreCase = true) ->
            addMediaCounts4(showTotals, normalizeShowKey(grandparentTitle, title), playCount, watchSec, completed, ratioBp)
        channelTotals != null && MediaPlaybackSemantics.isLiveTv(mediaType) ->
            MediaPlaybackSemantics.rollupGroupKey(mediaType, title, grandparentTitle, year)?.let { channelKey ->
                addMediaCounts4(channelTotals, channelKey, playCount, posWatchSec, 0L, 0L)
            }
    }
}

private fun foldFullMonthlyMediaByViewerSql(
    jdbc: Connection,
    dialect: SqlDialectOps,
    scope: StatsQueryScope,
    split: MonthlyRangeSplit,
    movieByKeyAndViewer: MutableMap<String, MutableMap<String, LongArray>>,
    showByKeyAndViewer: MutableMap<String, MutableMap<String, LongArray>>,
    distinctMovieViewers: MutableSet<String>,
) {
    val cast = dialect.bigintCastSuffix
    val where =
        buildWhere(dialect) {
            andRaw("r.media_type IN ('movie', 'episode')")
            andMonthlyRollupScope(scope.serverId, userIds = null, split.fullFromMonth, split.fullToMonth, prefix = SqlColumnPrefix.R)
        }
    val query =
        buildSql(dialect) {
            append(
                "SELECT r.media_type, r.media_key, COALESCE(amu.account_id, r.user_id), " +
                    "SUM(r.play_count)$cast, SUM(r.watch_duration_sec)$cast, " +
                    "SUM(r.completed_plays)$cast, SUM(r.watch_ratio_bp)$cast " +
                    "FROM monthly_media_rollups r " +
                    "LEFT JOIN auth_account_media_users amu ON amu.media_user_id = r.user_id ",
            )
            appendQuery(where)
            append(" GROUP BY r.media_type, r.media_key, COALESCE(amu.account_id, r.user_id)")
        }
    query.forEachRow(jdbc, dialect) { rs ->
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

@Suppress("LongParameterList")
private fun foldPartialMonthlyMediaByViewerSql(
    jdbc: Connection,
    dialect: SqlDialectOps,
    scope: StatsQueryScope,
    fromMs: Long?,
    toMs: Long?,
    movieByKeyAndViewer: MutableMap<String, MutableMap<String, LongArray>>,
    showByKeyAndViewer: MutableMap<String, MutableMap<String, LongArray>>,
    distinctMovieViewers: MutableSet<String>,
) {
    val where = buildHistoryWhereQuery(scope.copy(fromMs = fromMs, toMs = toMs), SqlColumnPrefix.P, dialect)
    val query =
        buildSql(dialect) {
            append(
                "SELECT m.media_type, m.title, m.grandparent_title, m.year, " +
                    "COALESCE(amu.account_id, p.user_id), m.duration_ms, p.watched_duration_sec, p.is_watched " +
                    "FROM playback_history p " +
                    "JOIN history_media_dim m ON m.id = p.media_dim_id " +
                    "LEFT JOIN auth_account_media_users amu ON amu.media_user_id = p.user_id ",
            )
            appendQuery(where)
        }
    query.forEachRow(jdbc, dialect) { rs ->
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

