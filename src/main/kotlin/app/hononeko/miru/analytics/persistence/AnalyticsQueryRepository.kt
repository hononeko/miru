@file:Suppress("TooManyFunctions")

package app.hononeko.miru.analytics.persistence

import app.hononeko.miru.analytics.rollup.BULK_IMPORT_MOVIE_DAY_THRESHOLD
import app.hononeko.miru.analytics.rollup.DEFAULT_WATCHED_THRESHOLD_PERCENT
import app.hononeko.miru.analytics.rollup.StatsQueryScope
import app.hononeko.miru.analytics.rollup.completionPercentToBp
import app.hononeko.miru.analytics.rollup.effectiveCompletions
import app.hononeko.miru.analytics.rollup.hybridSublinearWeight
import app.hononeko.miru.analytics.rollup.normalizeClientKey
import app.hononeko.miru.analytics.rollup.normalizeMovieKey
import app.hononeko.miru.analytics.rollup.normalizePlatformKey
import app.hononeko.miru.analytics.rollup.normalizePlayerPlatformKey
import app.hononeko.miru.analytics.rollup.normalizeShowTitle
import app.hononeko.miru.analytics.rollup.normalizeTrackKey
import app.hononeko.miru.analytics.rollup.parsePlayerPlatformKey
import app.hononeko.miru.analytics.rollup.queryActiveUserIdsInWindow
import app.hononeko.miru.analytics.rollup.queryBulkImportedMovieDays
import app.hononeko.miru.analytics.rollup.queryDailyDimensionRollup
import app.hononeko.miru.analytics.rollup.queryDailyPlaybackRollup
import app.hononeko.miru.analytics.rollup.queryMostRewatched
import app.hononeko.miru.analytics.rollup.queryPersonalMoviePlaysForHighlights
import app.hononeko.miru.analytics.rollup.queryPersonalPlaysForPatterns
import app.hononeko.miru.analytics.rollup.queryPersonalPriorHistoryForPatterns
import app.hononeko.miru.analytics.rollup.queryTopMediaRollup
import app.hononeko.miru.analytics.rollup.queryTopMusicTracks
import app.hononeko.miru.analytics.rollup.rewatchedCandidateComparator
import app.hononeko.miru.analytics.rollup.rollupUtcDay
import app.hononeko.miru.analytics.rollup.topCandidateComparator
import app.hononeko.miru.analytics.rollup.topTrackCandidateComparator
import app.hononeko.miru.analytics.rollup.watchRatioToBp
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.SqlCountAll
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.ClientStatsGroup
import app.hononeko.miru.persistence.model.ClientStatsRow
import app.hononeko.miru.persistence.model.DailyDimensionStatsRollup
import app.hononeko.miru.persistence.model.DailyMediaPlayRow
import app.hononeko.miru.persistence.model.DailyPlaybackStatsRollup
import app.hononeko.miru.persistence.model.DailyUserRollupBucket
import app.hononeko.miru.persistence.model.DecisionRollupBucket
import app.hononeko.miru.persistence.model.DimensionCountDuration
import app.hononeko.miru.persistence.model.EffectiveStreamDecision
import app.hononeko.miru.persistence.model.classifyStreamDecision
import app.hononeko.miru.persistence.model.HourlyPlayBucket
import app.hononeko.miru.persistence.model.HourlyUserPlayBucket
import app.hononeko.miru.persistence.model.MovieImportDayBucket
import app.hononeko.miru.persistence.model.OverviewStatsRow
import app.hononeko.miru.persistence.model.PersonalMoviePlayRow
import app.hononeko.miru.persistence.model.PersonalPatternPlayRow
import app.hononeko.miru.persistence.model.PlaybackHistoryStatsRow
import app.hononeko.miru.persistence.model.PriorMediaPlayRow
import app.hononeko.miru.persistence.model.RewatchedMediaRollupCandidate
import app.hononeko.miru.persistence.model.TopMediaRankingStrategy
import app.hononeko.miru.persistence.model.TopMediaRollupCandidate
import app.hononeko.miru.persistence.model.TopMediaSortMetric
import app.hononeko.miru.persistence.model.TopMediaStatsRollup
import app.hononeko.miru.persistence.model.TopMoviesRankingMode
import app.hononeko.miru.persistence.model.TopMusicStatsRollup
import app.hononeko.miru.persistence.model.TopTrackRollupCandidate
import app.hononeko.miru.persistence.model.TranscodeCauseStatsGroup
import app.hononeko.miru.persistence.model.TranscodeCauseStatsRow
import app.hononeko.miru.persistence.repository.HistoryDimensionStore
import app.hononeko.miru.persistence.repository.playbackHistoryWithDimensions
import app.hononeko.miru.persistence.repository.toClientStatsRow
import app.hononeko.miru.persistence.repository.toOverviewStatsRow
import app.hononeko.miru.persistence.repository.toPlaybackHistoryStatsRow
import app.hononeko.miru.persistence.table.AuthAccountMediaUsersTable
import app.hononeko.miru.persistence.table.HistoryDeviceDimTable
import app.hononeko.miru.persistence.table.HistoryMediaDimTable
import app.hononeko.miru.persistence.table.HistoryStreamProfileDimTable
import app.hononeko.miru.persistence.table.PlaybackHistoryTable
import arrow.core.Either
import arrow.core.raise.either
import org.jetbrains.exposed.v1.core.Expression
import org.jetbrains.exposed.v1.core.ExpressionWithColumnType
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.QueryBuilder
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.castTo
import org.jetbrains.exposed.v1.core.count
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.lowerCase
import org.jetbrains.exposed.v1.core.neq
import org.jetbrains.exposed.v1.core.sum
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll

private const val STATS_STREAM_FETCH_SIZE = 500
private const val MILLIS_PER_UTC_HOUR = 3_600_000L
private const val RAW_SECONDS_PER_HOUR = 3_600.0

interface AnalyticsQueryRepository {
    suspend fun listForStats(
        serverId: String? = null,
        userIds: Set<String>? = null,
        fromMs: Long? = null,
        toMs: Long? = null,
    ): Either<MiruError.PersistenceError, List<PlaybackHistoryStatsRow>>

    suspend fun forEachStatsRow(
        serverId: String? = null,
        userIds: Set<String>? = null,
        fromMs: Long? = null,
        toMs: Long? = null,
        onRow: (PlaybackHistoryStatsRow) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> =
        listForStats(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs).map { rows ->
            rows.forEach(onRow)
        }

    suspend fun forEachOverviewStatsRow(
        serverId: String? = null,
        userIds: Set<String>? = null,
        fromMs: Long? = null,
        toMs: Long? = null,
        onRow: (OverviewStatsRow) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> =
        listForStats(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs).map { rows ->
            for (row in rows) {
                onRow(
                    OverviewStatsRow(
                        userId = row.userId,
                        mediaType = row.mediaType,
                        ratingKey = row.ratingKey,
                        title = row.title,
                        grandparentTitle = row.grandparentTitle,
                        thumbPath = row.thumbPath,
                        watchedDurationSec = row.watchedDurationSec,
                        streamDecision = row.streamDecision,
                        hwTranscode = row.hwTranscode,
                        stoppedAtMs = row.stoppedAtMs,
                    ),
                )
            }
        }

    suspend fun forEachClientStatsRow(
        serverId: String? = null,
        userIds: Set<String>? = null,
        fromMs: Long? = null,
        toMs: Long? = null,
        onRow: (ClientStatsRow) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> =
        listForStats(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs).map { rows ->
            for (row in rows) {
                onRow(
                    ClientStatsRow(
                        watchedDurationSec = row.watchedDurationSec,
                        streamDecision = row.streamDecision,
                        videoDecision = row.videoDecision,
                        audioDecision = row.audioDecision,
                        subtitleDecision = row.subtitleDecision,
                        videoCodec = row.videoCodec,
                        audioCodec = row.audioCodec,
                        transcodeVideoCodec = row.transcodeVideoCodec,
                        transcodeAudioCodec = row.transcodeAudioCodec,
                        container = row.container,
                        transcodeContainer = row.transcodeContainer,
                        playerProduct = row.playerProduct,
                        playerName = row.playerName,
                        playerPlatform = row.playerPlatform,
                        mediaType = row.mediaType,
                    ),
                )
            }
        }

    suspend fun forEachHeatmapSample(
        serverId: String? = null,
        userIds: Set<String>? = null,
        fromMs: Long? = null,
        toMs: Long? = null,
        onRow: (stoppedAtMs: Long, watchedDurationSec: Int) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> =
        listForStats(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs).map { rows ->
            for (row in rows) {
                onRow(row.stoppedAtMs, row.watchedDurationSec)
            }
        }

    /** Plays and watch time per UTC hour, for plays that stopped within the range, in no particular order. */
    suspend fun aggregatePlaysByUtcHour(
        serverId: String? = null,
        userIds: Set<String>? = null,
        fromMs: Long? = null,
        toMs: Long? = null,
    ): Either<MiruError.PersistenceError, List<HourlyPlayBucket>> {
        val totalsByHour = LinkedHashMap<Long, LongArray>()
        return forEachHeatmapSample(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs) { stoppedAtMs, watchedSec ->
            val totals = totalsByHour.getOrPut(Math.floorDiv(stoppedAtMs, MILLIS_PER_UTC_HOUR)) { LongArray(2) }
            totals[0] += 1L
            totals[1] += watchedSec.toLong()
        }.map {
            totalsByHour.map { (utcHour, totals) -> HourlyPlayBucket(utcHour, playCount = totals[0], watchDurationSec = totals[1]) }
        }
    }

    /** Plays and watch time per UTC hour and raw media user id, in no particular order. */
    suspend fun aggregatePlaysByUtcHourAndUser(
        serverId: String? = null,
        userIds: Set<String>? = null,
        fromMs: Long? = null,
        toMs: Long? = null,
    ): Either<MiruError.PersistenceError, List<HourlyUserPlayBucket>> {
        val totalsByKey = LinkedHashMap<Pair<Long, String>, LongArray>()
        return forEachLocalDayUserSample(
            serverId = serverId,
            userIds = userIds,
            fromMs = fromMs,
            toMs = toMs,
        ) { stoppedAtMs, userId, watchedSec ->
            val key = Math.floorDiv(stoppedAtMs, MILLIS_PER_UTC_HOUR) to userId
            val totals = totalsByKey.getOrPut(key) { LongArray(2) }
            totals[0] += 1L
            totals[1] += watchedSec.toLong()
        }.map {
            totalsByKey.map { (key, totals) ->
                HourlyUserPlayBucket(
                    utcHour = key.first,
                    userId = key.second,
                    playCount = totals[0],
                    watchDurationSec = totals[1],
                )
            }
        }
    }

    /** Lightweight unordered stream of `(stoppedAtMs, userId, watchedDurationSec)` for fractional-hour local-day bucketing. */
    suspend fun forEachLocalDayUserSample(
        serverId: String? = null,
        userIds: Set<String>? = null,
        fromMs: Long? = null,
        toMs: Long? = null,
        onRow: (stoppedAtMs: Long, userId: String, watchedDurationSec: Int) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> =
        forEachStatsRow(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs) { row ->
            onRow(row.stoppedAtMs, row.userId, row.watchedDurationSec)
        }

    /** The plays [forEachClientStatsRow] streams, grouped where every column except the watch time is the same. */
    suspend fun forEachClientStatsGroup(
        serverId: String? = null,
        userIds: Set<String>? = null,
        fromMs: Long? = null,
        toMs: Long? = null,
        onGroup: (ClientStatsGroup) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> =
        forEachClientStatsRow(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs) { row ->
            onGroup(ClientStatsGroup(client = row, playCount = 1L, watchDurationSec = row.watchedDurationSec.toLong()))
        }

    /** Plays grouped by all telemetry & cause columns needed for root-cause transcode analytics. */
    suspend fun forEachTranscodeCauseStatsGroup(
        serverId: String? = null,
        userIds: Set<String>? = null,
        fromMs: Long? = null,
        toMs: Long? = null,
        excludeDirectPlay: Boolean = false,
        onGroup: (TranscodeCauseStatsGroup) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> =
        forEachStatsRow(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs) { row ->
            if (excludeDirectPlay) {
                val decision = row.streamDecision.trim().lowercase()
                if (decision == "direct_play" || decision == "directplay") return@forEachStatsRow
            }
            onGroup(
                TranscodeCauseStatsGroup(
                    row =
                        TranscodeCauseStatsRow(
                            streamDecision = row.streamDecision,
                            videoDecision = row.videoDecision,
                            audioDecision = row.audioDecision,
                            hwTranscode = row.hwTranscode,
                            mediaType = row.mediaType,
                            subtitleDecision = row.subtitleDecision,
                            subtitleCodec = row.subtitleCodec,
                            videoCodec = row.videoCodec,
                            transcodeVideoCodec = row.transcodeVideoCodec,
                            videoResolution = row.videoResolution,
                            transcodeVideoResolution = row.transcodeVideoResolution,
                            audioCodec = row.audioCodec,
                            transcodeAudioCodec = row.transcodeAudioCodec,
                            audioChannels = row.audioChannels,
                            transcodeAudioChannels = row.transcodeAudioChannels,
                            container = row.container,
                            transcodeContainer = row.transcodeContainer,
                            hdrToneMapped = row.hdrToneMapped,
                            serverTranscodeReasons = row.serverTranscodeReasons,
                            primaryTranscodeCause = row.primaryTranscodeCause,
                            transcodeCauses = row.transcodeCauses,
                            playerProduct = row.playerProduct,
                            playerName = row.playerName,
                            playerPlatform = row.playerPlatform,
                        ),
                    playCount = 1L,
                    watchDurationSec = row.watchedDurationSec.toLong(),
                ),
            )
        }

    /** Daily play/duration totals (optionally per raw user id) and decision/completion totals across the window. */
    suspend fun aggregateDailyPlaybackStats(
        serverId: String? = null,
        userIds: Set<String>? = null,
        fromMs: Long? = null,
        toMs: Long? = null,
        includePerDayUsers: Boolean = true,
        includeDailyBuckets: Boolean = true,
    ): Either<MiruError.PersistenceError, DailyPlaybackStatsRollup> {
        val decisions = HashMap<Pair<String, Boolean>, LongArray>()
        val daily = HashMap<Pair<Long, String?>, LongArray>()
        return forEachStatsRow(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs) { row ->
            val watchSec = row.watchedDurationSec.toLong()
            val effective =
                classifyStreamDecision(
                    streamDecision = row.streamDecision,
                    videoDecision = row.videoDecision,
                    audioDecision = row.audioDecision,
                    hwTranscode = row.hwTranscode,
                    mediaType = row.mediaType,
                )
            val dArr =
                decisions.getOrPut(effective.rollupKey to (effective == EffectiveStreamDecision.HW_TRANSCODE)) {
                    LongArray(4)
                }
            dArr[0] += 1L
            dArr[1] += watchSec
            if (row.isWatched) dArr[2] += 1L
            dArr[3] += completionPercentToBp(row.completionPercent)

            if (includeDailyBuckets) {
                val dayKey = rollupUtcDay(row.stoppedAtMs) to if (includePerDayUsers) row.userId else null
                val dayArr = daily.getOrPut(dayKey) { LongArray(2) }
                dayArr[0] += 1L
                dayArr[1] += watchSec
            }
        }.map {
            DailyPlaybackStatsRollup(
                decisions =
                    decisions.entries.map { (key, vals) ->
                        DecisionRollupBucket(key.first, key.second, vals[0], vals[1], vals[2], vals[3])
                    },
                dailyBuckets =
                    if (includeDailyBuckets) {
                        daily.entries.map { (key, vals) ->
                            DailyUserRollupBucket(key.first, key.second, vals[0], vals[1])
                        }
                    } else {
                        emptyList()
                    },
            )
        }
    }

    /** Platform, client, library, and `(player, platform)` breakdowns across the stats window. */
    @Suppress("LongParameterList")
    suspend fun aggregateDailyDimensionStats(
        serverId: String? = null,
        userIds: Set<String>? = null,
        fromMs: Long? = null,
        toMs: Long? = null,
        includeLibraries: Boolean = false,
        includeClients: Boolean = false,
        includePlayerPlatforms: Boolean = false,
    ): Either<MiruError.PersistenceError, DailyDimensionStatsRollup> {
        val platforms = HashMap<String, LongArray>()
        val clients = HashMap<String, LongArray>()
        val libraries = HashMap<Pair<String, String?>, LongArray>()
        val playerPlatforms = HashMap<Pair<String, String?>, LongArray>()
        return forEachStatsRow(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs) { row ->
            val watchSec = row.watchedDurationSec.toLong()
            val pArr = platforms.getOrPut(normalizePlatformKey(row.playerPlatform, row.playerProduct, row.playerName)) { LongArray(2) }
            pArr[0] += 1L
            pArr[1] += watchSec
            if (includeClients) {
                val cArr = clients.getOrPut(normalizeClientKey(row.playerProduct, row.playerName)) { LongArray(2) }
                cArr[0] += 1L
                cArr[1] += watchSec
            }
            if (includeLibraries) {
                val libKey = row.serverId to row.librarySectionKey?.takeIf { it.isNotBlank() }
                val lArr = libraries.getOrPut(libKey) { LongArray(2) }
                lArr[0] += 1L
                lArr[1] += watchSec
            }
            if (includePlayerPlatforms) {
                val pairKey =
                    parsePlayerPlatformKey(
                        normalizePlayerPlatformKey(row.playerPlatform, row.playerProduct, row.playerName),
                    )
                val ppArr = playerPlatforms.getOrPut(pairKey) { LongArray(2) }
                ppArr[0] += 1L
                ppArr[1] += watchSec
            }
        }.map {
            DailyDimensionStatsRollup(
                platforms = platforms.mapValues { (_, v) -> DimensionCountDuration(v[0], v[1]) },
                clients = clients.mapValues { (_, v) -> DimensionCountDuration(v[0], v[1]) },
                libraries = libraries.mapValues { (_, v) -> DimensionCountDuration(v[0], v[1]) },
                playerPlatforms = playerPlatforms.mapValues { (_, v) -> DimensionCountDuration(v[0], v[1]) },
            )
        }
    }

    /** Loads `media_user_id -> account_id` links for canonical viewer grouping in raw-row fallback queries. */
    suspend fun loadCanonicalViewerLinks(): Either<MiruError.PersistenceError, Map<String, String>> = Either.Right(emptyMap())

    /** Top movies, top shows, and unique movie/show counts across the stats window. */
    @Suppress("LongParameterList")
    suspend fun aggregateTopMediaStats(
        serverId: String? = null,
        userIds: Set<String>? = null,
        fromMs: Long? = null,
        toMs: Long? = null,
        metric: TopMediaSortMetric = TopMediaSortMetric.PLAYS,
        limit: Int = 10,
        movieMetric: TopMediaSortMetric = metric,
        showMetric: TopMediaSortMetric = metric,
        rankingStrategy: TopMediaRankingStrategy = TopMediaRankingStrategy.OVERVIEW,
        watchedThresholdPercent: Int = DEFAULT_WATCHED_THRESHOLD_PERCENT,
    ): Either<MiruError.PersistenceError, TopMediaStatsRollup> =
        either {
            val isServerWideWrapped = rankingStrategy == TopMediaRankingStrategy.WRAPPED && userIds == null
            val viewerLinks = if (isServerWideWrapped) loadCanonicalViewerLinks().bind() else emptyMap()
            val movies = HashMap<String, RawMovieRollupBucket>()
            val shows = HashMap<String, RawShowRollupBucket>()
            val distinctMovieViewers = HashSet<String>()

            forEachStatsRow(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs) { row ->
                val watchSec = row.watchedDurationSec.toLong()
                val completed = if (row.isWatched) 1L else 0L
                val ratioBp = watchRatioToBp(row.watchedDurationSec, row.durationMs, row.isWatched)
                val viewerKey = if (isServerWideWrapped) viewerLinks[row.userId] ?: row.userId else "__personal__"
                if (row.mediaType.equals("movie", ignoreCase = true)) {
                    val movieKey = normalizeMovieKey(row.title, row.year)
                    if (isServerWideWrapped) distinctMovieViewers += viewerKey
                    val bucket = movies.getOrPut(movieKey) { RawMovieRollupBucket(row.ratingKey, row.title, row.year, row.serverId) }
                    bucket.ratingKey = row.ratingKey
                    bucket.title = row.title
                    bucket.year = row.year
                    bucket.serverId = row.serverId
                    bucket.playCount++
                    bucket.watchDurationSec += watchSec
                    bucket.completedPlays += completed
                    bucket.watchRatioBp += ratioBp
                    bucket.addViewer(viewerKey, watchSec, completed, ratioBp)
                    if (!row.thumbPath.isNullOrBlank()) {
                        bucket.thumbPath = row.thumbPath
                        bucket.latestThumbServerId = row.serverId
                        bucket.latestThumbRatingKey = row.ratingKey
                    }
                } else if (row.mediaType.equals("episode", ignoreCase = true)) {
                    val showTitle = normalizeShowTitle(row.grandparentTitle, row.title)
                    val showKey = showTitle.lowercase()
                    val bucket = shows.getOrPut(showKey) { RawShowRollupBucket(showTitle, row.ratingKey, row.serverId) }
                    bucket.title = showTitle
                    bucket.lastRatingKey = row.ratingKey
                    bucket.lastServerId = row.serverId
                    bucket.playCount++
                    bucket.watchDurationSec += watchSec
                    bucket.completedPlays += completed
                    bucket.watchRatioBp += ratioBp
                    bucket.addViewer(viewerKey, watchSec, completed, ratioBp)
                    if (!row.thumbPath.isNullOrBlank()) {
                        bucket.latestThumbRatingKey = row.ratingKey
                        bucket.latestThumbServerId = row.serverId
                        bucket.latestThumbPath = row.thumbPath
                    }
                }
            }.bind()

            buildRawTopMediaStatsRollup(
                movies = movies,
                shows = shows,
                distinctMovieViewers = distinctMovieViewers,
                movieMetric = movieMetric,
                showMetric = showMetric,
                rankingStrategy = rankingStrategy,
                isServerWide = userIds == null,
                watchedThresholdPercent = watchedThresholdPercent,
                limit = limit.coerceAtLeast(0),
            )
        }

    /** Most rewatched items (per-canonical-viewer `E >= 2`) across the stats window. */
    suspend fun aggregateMostRewatched(
        serverId: String? = null,
        userIds: Set<String>? = null,
        fromMs: Long? = null,
        toMs: Long? = null,
        metric: TopMediaSortMetric = TopMediaSortMetric.PLAYS,
        limit: Int = 10,
        watchedThresholdPercent: Int = DEFAULT_WATCHED_THRESHOLD_PERCENT,
    ): Either<MiruError.PersistenceError, List<RewatchedMediaRollupCandidate>> =
        either {
            val safeLimit = limit.coerceAtLeast(0)
            if (safeLimit == 0) return@either emptyList()
            val isPersonal = userIds != null
            val viewerLinks = if (isPersonal) emptyMap() else loadCanonicalViewerLinks().bind()
            val buckets = HashMap<String, RawRewatchedRollupBucket>()

            forEachStatsRow(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs) { row ->
                if (row.mediaType.equals("track", ignoreCase = true)) return@forEachStatsRow
                val isMovie = row.mediaType.equals("movie", ignoreCase = true)
                val bucketKey = if (isMovie) "movie:${normalizeMovieKey(row.title, row.year)}" else "other:${row.serverId}:${row.ratingKey}"
                val bucket =
                    buckets.getOrPut(bucketKey) {
                        RawRewatchedRollupBucket(row.ratingKey, row.mediaType, row.title, row.grandparentTitle, row.serverId)
                    }
                bucket.ratingKey = row.ratingKey
                bucket.mediaType = row.mediaType
                bucket.title = row.title
                bucket.grandparentTitle = row.grandparentTitle
                bucket.serverId = row.serverId
                if (!row.thumbPath.isNullOrBlank()) {
                    bucket.thumbPath = row.thumbPath
                    bucket.latestThumbServerId = row.serverId
                    bucket.latestThumbRatingKey = row.ratingKey
                }
                val viewerKey = if (isPersonal) "__personal__" else viewerLinks[row.userId] ?: row.userId
                val ratioBp = watchRatioToBp(row.watchedDurationSec, row.durationMs, row.isWatched)
                bucket.addViewerPlay(
                    viewerKey = viewerKey,
                    watchSec = row.watchedDurationSec.toLong(),
                    completed = if (row.isWatched) 1L else 0L,
                    ratioBp = ratioBp,
                )
            }.bind()

            buckets.values
                .mapNotNull { bucket ->
                    var totalPlays = 0L
                    var totalWatchSec = 0L
                    var totalCompletedE = 0L
                    var totalRewatches = 0L
                    var uniqueRewatchers = 0
                    for (vals in bucket.viewers.values) {
                        val viewerE = effectiveCompletions(vals[2], vals[3], watchedThresholdPercent)
                        if (viewerE >= 2L) {
                            totalPlays += vals[0]
                            totalWatchSec += vals[1]
                            totalCompletedE += viewerE
                            totalRewatches += viewerE - 1L
                            uniqueRewatchers++
                        }
                    }
                    if (uniqueRewatchers == 0) return@mapNotNull null
                    val resolvedRatingKey = bucket.latestThumbRatingKey ?: bucket.ratingKey
                    val resolvedServerId =
                        if (bucket.latestThumbRatingKey != null) {
                            bucket.latestThumbServerId ?: bucket.serverId
                        } else {
                            bucket.serverId
                        }
                    RewatchedMediaRollupCandidate(
                        ratingKey = resolvedRatingKey,
                        mediaType = bucket.mediaType,
                        title = bucket.title,
                        grandparentTitle = bucket.grandparentTitle,
                        playCount = totalPlays,
                        watchDurationSec = totalWatchSec,
                        thumbPath = bucket.thumbPath,
                        serverId = resolvedServerId,
                        completedPlayCount = totalCompletedE,
                        rewatchCount = totalRewatches,
                        uniqueRewatchers = if (isPersonal) null else uniqueRewatchers,
                    )
                }.sortedWith(rewatchedCandidateComparator(metric))
                .take(safeLimit)
        }

    /** Aggregated music listening totals and ranked top tracks across the stats window. */
    suspend fun aggregateTopMusicStats(
        serverId: String? = null,
        userIds: Set<String>? = null,
        fromMs: Long? = null,
        toMs: Long? = null,
        metric: TopMediaSortMetric = TopMediaSortMetric.PLAYS,
        limit: Int = 10,
    ): Either<MiruError.PersistenceError, TopMusicStatsRollup> =
        either {
            val isPersonal = userIds != null
            val viewerLinks = if (isPersonal) emptyMap() else loadCanonicalViewerLinks().bind()
            var totalPlays = 0L
            var totalListenDurationSec = 0L
            val buckets = HashMap<String, RawTrackRollupBucket>()

            forEachStatsRow(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs) { row ->
                if (!row.mediaType.equals("track", ignoreCase = true)) return@forEachStatsRow
                val artist = row.grandparentTitle?.trim()?.takeIf { it.isNotEmpty() }
                val album = row.parentTitle?.trim()?.takeIf { it.isNotEmpty() }
                val thumbPath = row.thumbPath?.trim()?.takeIf { it.isNotEmpty() }
                val listenSec = row.watchedDurationSec.coerceAtLeast(0).toLong()
                totalPlays++
                totalListenDurationSec += listenSec

                val key = normalizeTrackKey(artist, row.title)
                val bucket =
                    buckets.getOrPut(key) {
                        RawTrackRollupBucket(
                            serverId = row.serverId,
                            ratingKey = row.ratingKey,
                            title = row.title,
                            artist = artist,
                            album = album,
                        )
                    }
                bucket.serverId = row.serverId
                bucket.ratingKey = row.ratingKey
                bucket.title = row.title
                if (artist != null) bucket.artist = artist
                if (album != null) bucket.album = album
                if (thumbPath != null) {
                    bucket.thumbPath = thumbPath
                    bucket.latestThumbServerId = row.serverId
                    bucket.latestThumbRatingKey = row.ratingKey
                }
                bucket.playCount++
                bucket.listenDurationSec += listenSec
                if (!isPersonal) {
                    bucket.listeners += viewerLinks[row.userId] ?: row.userId
                }
            }.bind()

            if (buckets.isEmpty()) return@either TopMusicStatsRollup.EMPTY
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
            TopMusicStatsRollup(
                totalPlays = totalPlays,
                totalListenDurationSec = totalListenDurationSec,
                uniqueTracksCount = buckets.size,
                topTracks = ranked,
            )
        }

    /** Streams plays needed to compute short-range (`7d`/`30d`/`90d`) per-day top media breakdowns. */
    suspend fun forEachDailyMediaPlay(
        serverId: String? = null,
        userIds: Set<String>? = null,
        fromMs: Long? = null,
        toMs: Long? = null,
        onRow: (DailyMediaPlayRow) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> =
        forEachStatsRow(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs) { row ->
            onRow(
                DailyMediaPlayRow(
                    userId = row.userId,
                    mediaType = row.mediaType,
                    ratingKey = row.ratingKey,
                    title = row.title,
                    grandparentTitle = row.grandparentTitle,
                    thumbPath = row.thumbPath,
                    watchedDurationSec = row.watchedDurationSec,
                    stoppedAtMs = row.stoppedAtMs,
                    serverId = row.serverId,
                ),
            )
        }

    /** Personal movie plays for Wrapped highlights, left-joined with `media_items_cache` for arrival timestamps. */
    suspend fun listPersonalMoviePlaysForHighlights(
        serverId: String? = null,
        userIds: Set<String>,
        fromMs: Long,
        toMs: Long,
    ): Either<MiruError.PersistenceError, List<PersonalMoviePlayRow>> = Either.Right(emptyList())

    /** Returns `(serverId, sectionKey, utcAddedDay)` buckets with more than [threshold] cached movies added that day. */
    suspend fun findBulkImportedMovieDays(
        buckets: Set<MovieImportDayBucket>,
        threshold: Int = BULK_IMPORT_MOVIE_DAY_THRESHOLD,
    ): Either<MiruError.PersistenceError, Set<MovieImportDayBucket>> = Either.Right(emptySet())

    /** All personal plays across linked servers in `[fromMs, toMs]` for the Wrapped Patterns engine. */
    suspend fun listPersonalPlaysForPatterns(
        userIds: Set<String>,
        fromMs: Long,
        toMs: Long,
    ): Either<MiruError.PersistenceError, List<PersonalPatternPlayRow>> = Either.Right(emptyList())

    /** Lightweight prior-year plays (`stopped_at_ms < beforeMs`) for multi-year Wrapped pattern detectors. */
    suspend fun listPersonalPriorHistoryForPatterns(
        userIds: Set<String>,
        beforeMs: Long,
    ): Either<MiruError.PersistenceError, List<PriorMediaPlayRow>> = Either.Right(emptyList())

    /** Distinct `user_id` values with at least one play in `[fromMs, toMs]`. */
    suspend fun findActiveUserIdsInWindow(
        fromMs: Long,
        toMs: Long,
    ): Either<MiruError.PersistenceError, Set<String>> = Either.Right(emptySet())
}

class ExposedAnalyticsQueryRepository(
    private val readDatabase: Database,
    private val dimensionStore: HistoryDimensionStore = HistoryDimensionStore(),
) : AnalyticsQueryRepository {
    constructor(handle: DatabaseHandle) : this(readDatabase = handle.readDatabase)

    override suspend fun listForStats(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        toMs: Long?,
    ): Either<MiruError.PersistenceError, List<PlaybackHistoryStatsRow>> {
        val rows = mutableListOf<PlaybackHistoryStatsRow>()
        return forEachStatsRow(
            serverId = serverId,
            userIds = userIds,
            fromMs = fromMs,
            toMs = toMs,
        ) { row ->
            rows += row
        }.map { rows }
    }

    override suspend fun forEachStatsRow(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        toMs: Long?,
        onRow: (PlaybackHistoryStatsRow) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> {
        if (userIds != null && userIds.isEmpty()) {
            return Either.Right(Unit)
        }

        return readDatabase.exposedReadQuery("playback_history_stream_stats") {
            val condition = buildStatsCondition(serverId, userIds, fromMs, toMs)
            playbackHistoryWithDimensions()
                .selectAll()
                .where { condition }
                .orderBy(PlaybackHistoryTable.stoppedAtMs to SortOrder.ASC, PlaybackHistoryTable.id to SortOrder.ASC)
                .fetchSize(STATS_STREAM_FETCH_SIZE)
                .forEach { row -> onRow(row.toPlaybackHistoryStatsRow()) }
        }
    }

    override suspend fun forEachOverviewStatsRow(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        toMs: Long?,
        onRow: (OverviewStatsRow) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> {
        if (userIds != null && userIds.isEmpty()) {
            return Either.Right(Unit)
        }

        return readDatabase.exposedReadQuery("playback_history_stream_overview_stats") {
            val condition = buildStatsCondition(serverId, userIds, fromMs, toMs)
            PlaybackHistoryTable
                .join(HistoryMediaDimTable, JoinType.LEFT, PlaybackHistoryTable.mediaDimId, HistoryMediaDimTable.id)
                .join(
                    HistoryStreamProfileDimTable,
                    JoinType.LEFT,
                    PlaybackHistoryTable.streamProfileDimId,
                    HistoryStreamProfileDimTable.id,
                ).select(
                    PlaybackHistoryTable.userId,
                    PlaybackHistoryTable.mediaType,
                    PlaybackHistoryTable.ratingKey,
                    PlaybackHistoryTable.title,
                    PlaybackHistoryTable.grandparentTitle,
                    PlaybackHistoryTable.thumbPath,
                    PlaybackHistoryTable.watchedDurationSec,
                    PlaybackHistoryTable.streamDecision,
                    PlaybackHistoryTable.hwTranscode,
                    PlaybackHistoryTable.stoppedAtMs,
                    HistoryMediaDimTable.id,
                    HistoryMediaDimTable.mediaType,
                    HistoryMediaDimTable.ratingKey,
                    HistoryMediaDimTable.title,
                    HistoryMediaDimTable.grandparentTitle,
                    HistoryMediaDimTable.thumbPath,
                    HistoryStreamProfileDimTable.id,
                    HistoryStreamProfileDimTable.streamDecision,
                    HistoryStreamProfileDimTable.hwTranscode,
                ).where { condition }
                .orderBy(PlaybackHistoryTable.stoppedAtMs to SortOrder.ASC, PlaybackHistoryTable.id to SortOrder.ASC)
                .fetchSize(STATS_STREAM_FETCH_SIZE)
                .forEach { row -> onRow(row.toOverviewStatsRow()) }
        }
    }

    override suspend fun forEachClientStatsRow(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        toMs: Long?,
        onRow: (ClientStatsRow) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> {
        if (userIds != null && userIds.isEmpty()) {
            return Either.Right(Unit)
        }

        return readDatabase.exposedReadQuery("playback_history_stream_client_stats") {
            val condition = buildStatsCondition(serverId, userIds, fromMs, toMs)
            PlaybackHistoryTable
                .join(HistoryDeviceDimTable, JoinType.LEFT, PlaybackHistoryTable.deviceDimId, HistoryDeviceDimTable.id)
                .join(
                    HistoryStreamProfileDimTable,
                    JoinType.LEFT,
                    PlaybackHistoryTable.streamProfileDimId,
                    HistoryStreamProfileDimTable.id,
                ).select(
                    PlaybackHistoryTable.watchedDurationSec,
                    PlaybackHistoryTable.streamDecision,
                    PlaybackHistoryTable.videoDecision,
                    PlaybackHistoryTable.audioDecision,
                    PlaybackHistoryTable.subtitleDecision,
                    PlaybackHistoryTable.videoCodec,
                    PlaybackHistoryTable.audioCodec,
                    PlaybackHistoryTable.transcodeVideoCodec,
                    PlaybackHistoryTable.transcodeAudioCodec,
                    PlaybackHistoryTable.container,
                    PlaybackHistoryTable.transcodeContainer,
                    PlaybackHistoryTable.playerProduct,
                    PlaybackHistoryTable.playerName,
                    PlaybackHistoryTable.playerPlatform,
                    PlaybackHistoryTable.mediaType,
                    HistoryDeviceDimTable.id,
                    HistoryDeviceDimTable.playerProduct,
                    HistoryDeviceDimTable.playerName,
                    HistoryDeviceDimTable.playerPlatform,
                    HistoryStreamProfileDimTable.id,
                    HistoryStreamProfileDimTable.streamDecision,
                    HistoryStreamProfileDimTable.videoDecision,
                    HistoryStreamProfileDimTable.audioDecision,
                    HistoryStreamProfileDimTable.subtitleDecision,
                    HistoryStreamProfileDimTable.videoCodec,
                    HistoryStreamProfileDimTable.audioCodec,
                    HistoryStreamProfileDimTable.transcodeVideoCodec,
                    HistoryStreamProfileDimTable.transcodeAudioCodec,
                    HistoryStreamProfileDimTable.container,
                    HistoryStreamProfileDimTable.transcodeContainer,
                    HistoryStreamProfileDimTable.mediaType,
                ).where { condition }
                .fetchSize(STATS_STREAM_FETCH_SIZE)
                .forEach { row -> onRow(row.toClientStatsRow()) }
        }
    }

    override suspend fun forEachHeatmapSample(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        toMs: Long?,
        onRow: (stoppedAtMs: Long, watchedDurationSec: Int) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> {
        if (userIds != null && userIds.isEmpty()) {
            return Either.Right(Unit)
        }

        return readDatabase.exposedReadQuery("playback_history_stream_heatmap_stats") {
            val condition = buildStatsCondition(serverId, userIds, fromMs, toMs)
            PlaybackHistoryTable
                .select(
                    PlaybackHistoryTable.stoppedAtMs,
                    PlaybackHistoryTable.watchedDurationSec,
                ).where { condition }
                .fetchSize(STATS_STREAM_FETCH_SIZE)
                .forEach { row ->
                    onRow(row[PlaybackHistoryTable.stoppedAtMs], row[PlaybackHistoryTable.watchedDurationSec])
                }
        }
    }

    override suspend fun aggregatePlaysByUtcHour(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        toMs: Long?,
    ): Either<MiruError.PersistenceError, List<HourlyPlayBucket>> {
        if (userIds != null && userIds.isEmpty()) {
            return Either.Right(emptyList())
        }

        return readDatabase.exposedReadQuery("playback_history_aggregate_by_utc_hour") {
            val utcHour = UtcBucketIndex(PlaybackHistoryTable.stoppedAtMs, MILLIS_PER_UTC_HOUR)
            val plays = SqlCountAll
            val watchedSec = PlaybackHistoryTable.watchedDurationSec.castTo(LongColumnType()).sum()
            PlaybackHistoryTable
                .select(utcHour, plays, watchedSec)
                .where { buildStatsCondition(serverId, userIds, fromMs, toMs) }
                .groupBy(utcHour)
                .map { row -> HourlyPlayBucket(row[utcHour], playCount = row[plays], watchDurationSec = row[watchedSec] ?: 0L) }
        }
    }

    override suspend fun aggregatePlaysByUtcHourAndUser(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        toMs: Long?,
    ): Either<MiruError.PersistenceError, List<HourlyUserPlayBucket>> {
        if (userIds != null && userIds.isEmpty()) {
            return Either.Right(emptyList())
        }
        return readDatabase.exposedReadQuery("playback_history_aggregate_hourly_user_plays") {
            val utcHour = UtcBucketIndex(PlaybackHistoryTable.stoppedAtMs, MILLIS_PER_UTC_HOUR)
            val plays = SqlCountAll
            val watchedSec = PlaybackHistoryTable.watchedDurationSec.castTo(LongColumnType()).sum()
            PlaybackHistoryTable
                .select(utcHour, PlaybackHistoryTable.userId, plays, watchedSec)
                .where { buildStatsCondition(serverId, userIds, fromMs, toMs) }
                .groupBy(utcHour, PlaybackHistoryTable.userId)
                .map { row ->
                    HourlyUserPlayBucket(
                        utcHour = row[utcHour],
                        userId = row[PlaybackHistoryTable.userId],
                        playCount = row[plays],
                        watchDurationSec = row[watchedSec] ?: 0L,
                    )
                }
        }
    }

    override suspend fun forEachLocalDayUserSample(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        toMs: Long?,
        onRow: (stoppedAtMs: Long, userId: String, watchedDurationSec: Int) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> {
        if (userIds != null && userIds.isEmpty()) {
            return Either.Right(Unit)
        }
        return readDatabase.exposedReadQuery("playback_history_stream_local_day_user_samples") {
            PlaybackHistoryTable
                .select(
                    PlaybackHistoryTable.stoppedAtMs,
                    PlaybackHistoryTable.userId,
                    PlaybackHistoryTable.watchedDurationSec,
                ).where { buildStatsCondition(serverId, userIds, fromMs, toMs) }
                .fetchSize(STATS_STREAM_FETCH_SIZE)
                .forEach { row ->
                    onRow(
                        row[PlaybackHistoryTable.stoppedAtMs],
                        row[PlaybackHistoryTable.userId],
                        row[PlaybackHistoryTable.watchedDurationSec],
                    )
                }
        }
    }

    override suspend fun aggregateDailyPlaybackStats(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        toMs: Long?,
        includePerDayUsers: Boolean,
        includeDailyBuckets: Boolean,
    ): Either<MiruError.PersistenceError, DailyPlaybackStatsRollup> {
        if (userIds != null && userIds.isEmpty()) {
            return Either.Right(DailyPlaybackStatsRollup.EMPTY)
        }
        return readDatabase.exposedReadQuery("playback_history_aggregate_daily_playback_stats") {
            queryDailyPlaybackRollup(
                tx = this,
                scope = StatsQueryScope(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs),
                includePerDayUsers = includePerDayUsers,
                includeDailyBuckets = includeDailyBuckets,
            )
        }
    }

    override suspend fun aggregateDailyDimensionStats(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        toMs: Long?,
        includeLibraries: Boolean,
        includeClients: Boolean,
        includePlayerPlatforms: Boolean,
    ): Either<MiruError.PersistenceError, DailyDimensionStatsRollup> {
        if (userIds != null && userIds.isEmpty()) {
            return Either.Right(DailyDimensionStatsRollup.EMPTY)
        }
        return readDatabase.exposedReadQuery("playback_history_aggregate_daily_dimension_stats") {
            queryDailyDimensionRollup(
                tx = this,
                scope = StatsQueryScope(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs),
                includeLibraries = includeLibraries,
                includeClients = includeClients,
                includePlayerPlatforms = includePlayerPlatforms,
            )
        }
    }

    override suspend fun loadCanonicalViewerLinks(): Either<MiruError.PersistenceError, Map<String, String>> =
        readDatabase.exposedReadQuery("playback_history_load_canonical_viewer_links") {
            AuthAccountMediaUsersTable
                .select(AuthAccountMediaUsersTable.mediaUserId, AuthAccountMediaUsersTable.accountId)
                .associate { it[AuthAccountMediaUsersTable.mediaUserId] to it[AuthAccountMediaUsersTable.accountId] }
        }

    override suspend fun aggregateTopMediaStats(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        toMs: Long?,
        metric: TopMediaSortMetric,
        limit: Int,
        movieMetric: TopMediaSortMetric,
        showMetric: TopMediaSortMetric,
        rankingStrategy: TopMediaRankingStrategy,
        watchedThresholdPercent: Int,
    ): Either<MiruError.PersistenceError, TopMediaStatsRollup> {
        if (userIds != null && userIds.isEmpty()) {
            return Either.Right(TopMediaStatsRollup.EMPTY)
        }
        return readDatabase.exposedReadQuery("playback_history_aggregate_top_media_stats") {
            queryTopMediaRollup(
                tx = this,
                scope = StatsQueryScope(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs),
                movieMetric = movieMetric,
                showMetric = showMetric,
                limit = limit,
                rankingStrategy = rankingStrategy,
                watchedThresholdPercent = watchedThresholdPercent,
            )
        }
    }

    override suspend fun aggregateMostRewatched(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        toMs: Long?,
        metric: TopMediaSortMetric,
        limit: Int,
        watchedThresholdPercent: Int,
    ): Either<MiruError.PersistenceError, List<RewatchedMediaRollupCandidate>> {
        if (userIds != null && userIds.isEmpty()) {
            return Either.Right(emptyList())
        }
        return readDatabase.exposedReadQuery("playback_history_aggregate_most_rewatched") {
            queryMostRewatched(
                tx = this,
                scope = StatsQueryScope(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs),
                metric = metric,
                limit = limit,
                watchedThresholdPercent = watchedThresholdPercent,
            )
        }
    }

    override suspend fun aggregateTopMusicStats(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        toMs: Long?,
        metric: TopMediaSortMetric,
        limit: Int,
    ): Either<MiruError.PersistenceError, TopMusicStatsRollup> {
        if (userIds != null && userIds.isEmpty()) {
            return Either.Right(TopMusicStatsRollup.EMPTY)
        }
        return readDatabase.exposedReadQuery("playback_history_aggregate_top_music_stats") {
            queryTopMusicTracks(
                tx = this,
                scope = StatsQueryScope(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs),
                metric = metric,
                limit = limit,
            )
        }
    }

    override suspend fun forEachDailyMediaPlay(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        toMs: Long?,
        onRow: (DailyMediaPlayRow) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> {
        if (userIds != null && userIds.isEmpty()) {
            return Either.Right(Unit)
        }
        return readDatabase.exposedReadQuery("playback_history_stream_daily_media_plays") {
            val condition = buildStatsCondition(serverId, userIds, fromMs, toMs)
            PlaybackHistoryTable
                .join(HistoryMediaDimTable, JoinType.LEFT, PlaybackHistoryTable.mediaDimId, HistoryMediaDimTable.id)
                .select(
                    PlaybackHistoryTable.id,
                    PlaybackHistoryTable.serverId,
                    PlaybackHistoryTable.userId,
                    PlaybackHistoryTable.mediaType,
                    PlaybackHistoryTable.ratingKey,
                    PlaybackHistoryTable.title,
                    PlaybackHistoryTable.grandparentTitle,
                    PlaybackHistoryTable.thumbPath,
                    PlaybackHistoryTable.watchedDurationSec,
                    PlaybackHistoryTable.stoppedAtMs,
                    HistoryMediaDimTable.id,
                    HistoryMediaDimTable.mediaType,
                    HistoryMediaDimTable.ratingKey,
                    HistoryMediaDimTable.title,
                    HistoryMediaDimTable.grandparentTitle,
                    HistoryMediaDimTable.thumbPath,
                ).where { condition }
                .orderBy(PlaybackHistoryTable.stoppedAtMs to SortOrder.DESC, PlaybackHistoryTable.id to SortOrder.ASC)
                .fetchSize(STATS_STREAM_FETCH_SIZE)
                .forEach { row ->
                    val hasMedia = row.getOrNull(HistoryMediaDimTable.id) != null
                    onRow(
                        DailyMediaPlayRow(
                            userId = row[PlaybackHistoryTable.userId],
                            mediaType = if (hasMedia) row[HistoryMediaDimTable.mediaType] else row[PlaybackHistoryTable.mediaType],
                            ratingKey = if (hasMedia) row[HistoryMediaDimTable.ratingKey] else row[PlaybackHistoryTable.ratingKey],
                            title = if (hasMedia) row[HistoryMediaDimTable.title] else row[PlaybackHistoryTable.title],
                            grandparentTitle =
                                if (hasMedia) row[HistoryMediaDimTable.grandparentTitle] else row[PlaybackHistoryTable.grandparentTitle],
                            thumbPath = if (hasMedia) row[HistoryMediaDimTable.thumbPath] else row[PlaybackHistoryTable.thumbPath],
                            watchedDurationSec = row[PlaybackHistoryTable.watchedDurationSec],
                            stoppedAtMs = row[PlaybackHistoryTable.stoppedAtMs],
                            serverId = row[PlaybackHistoryTable.serverId],
                            id = row[PlaybackHistoryTable.id],
                        ),
                    )
                }
        }
    }

    override suspend fun listPersonalMoviePlaysForHighlights(
        serverId: String?,
        userIds: Set<String>,
        fromMs: Long,
        toMs: Long,
    ): Either<MiruError.PersistenceError, List<PersonalMoviePlayRow>> {
        if (userIds.isEmpty() || fromMs > toMs) return Either.Right(emptyList())
        return readDatabase.exposedReadQuery("playback_history_list_personal_movie_plays_for_highlights") {
            queryPersonalMoviePlaysForHighlights(
                tx = this,
                serverId = serverId,
                userIds = userIds,
                fromMs = fromMs,
                toMs = toMs,
            )
        }
    }

    override suspend fun findBulkImportedMovieDays(
        buckets: Set<MovieImportDayBucket>,
        threshold: Int,
    ): Either<MiruError.PersistenceError, Set<MovieImportDayBucket>> {
        if (buckets.isEmpty()) return Either.Right(emptySet())
        return readDatabase.exposedReadQuery("playback_history_find_bulk_imported_movie_days") {
            queryBulkImportedMovieDays(
                tx = this,
                buckets = buckets,
                threshold = threshold,
            )
        }
    }

    override suspend fun listPersonalPlaysForPatterns(
        userIds: Set<String>,
        fromMs: Long,
        toMs: Long,
    ): Either<MiruError.PersistenceError, List<PersonalPatternPlayRow>> {
        if (userIds.isEmpty() || fromMs > toMs) return Either.Right(emptyList())
        return readDatabase.exposedReadQuery("playback_history_list_personal_plays_for_patterns") {
            queryPersonalPlaysForPatterns(
                tx = this,
                userIds = userIds,
                fromMs = fromMs,
                toMs = toMs,
            )
        }
    }

    override suspend fun listPersonalPriorHistoryForPatterns(
        userIds: Set<String>,
        beforeMs: Long,
    ): Either<MiruError.PersistenceError, List<PriorMediaPlayRow>> {
        if (userIds.isEmpty()) return Either.Right(emptyList())
        return readDatabase.exposedReadQuery("playback_history_list_personal_prior_history_for_patterns") {
            queryPersonalPriorHistoryForPatterns(
                tx = this,
                userIds = userIds,
                beforeMs = beforeMs,
            )
        }
    }

    override suspend fun findActiveUserIdsInWindow(
        fromMs: Long,
        toMs: Long,
    ): Either<MiruError.PersistenceError, Set<String>> {
        if (fromMs > toMs) return Either.Right(emptySet())
        return readDatabase.exposedReadQuery("playback_history_find_active_user_ids_in_window") {
            queryActiveUserIdsInWindow(
                tx = this,
                fromMs = fromMs,
                toMs = toMs,
            )
        }
    }

    override suspend fun forEachClientStatsGroup(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        toMs: Long?,
        onGroup: (ClientStatsGroup) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> {
        if (userIds != null && userIds.isEmpty()) {
            return Either.Right(Unit)
        }

        return readDatabase.exposedReadQuery("playback_history_group_client_stats") {
            val baseCondition = buildStatsCondition(serverId, userIds, fromMs, toMs)
            if (!dimensionStore.hasMissingDimensionRows()) {
                val aggregates = queryDimensionStatsAggregates(baseCondition)
                if (aggregates.isNotEmpty()) {
                    val devices = dimensionStore.loadDevicesByIds(aggregates.mapTo(HashSet()) { it.deviceDimId })
                    val profiles = dimensionStore.loadStreamProfilesByIds(aggregates.mapTo(HashSet()) { it.streamProfileDimId })
                    for (agg in aggregates) {
                        val device = devices.getValue(agg.deviceDimId)
                        val profile = profiles.getValue(agg.streamProfileDimId)
                        onGroup(
                            ClientStatsGroup(
                                client = profile.toClientStatsRow(device),
                                playCount = agg.playCount,
                                watchDurationSec = agg.watchDurationSec,
                            ),
                        )
                    }
                }
            } else {
                forEachClientStatsGroupLegacy(baseCondition, onGroup)
            }
        }
    }

    override suspend fun forEachTranscodeCauseStatsGroup(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        toMs: Long?,
        excludeDirectPlay: Boolean,
        onGroup: (TranscodeCauseStatsGroup) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> {
        if (userIds != null && userIds.isEmpty()) {
            return Either.Right(Unit)
        }

        return readDatabase.exposedReadQuery("playback_history_group_transcode_cause_stats") {
            val baseCondition = buildStatsCondition(serverId, userIds, fromMs, toMs)
            if (!dimensionStore.hasMissingDimensionRows()) {
                val aggregates = queryDimensionStatsAggregates(baseCondition)
                if (aggregates.isNotEmpty()) {
                    val profiles = dimensionStore.loadStreamProfilesByIds(aggregates.mapTo(HashSet()) { it.streamProfileDimId })
                    val matchingAggregates =
                        if (excludeDirectPlay) {
                            aggregates.filter { !profiles.getValue(it.streamProfileDimId).key.isDirectPlay() }
                        } else {
                            aggregates
                        }
                    if (matchingAggregates.isNotEmpty()) {
                        val devices = dimensionStore.loadDevicesByIds(matchingAggregates.mapTo(HashSet()) { it.deviceDimId })
                        for (agg in matchingAggregates) {
                            val device = devices.getValue(agg.deviceDimId)
                            val profile = profiles.getValue(agg.streamProfileDimId)
                            onGroup(
                                TranscodeCauseStatsGroup(
                                    row = profile.toTranscodeCauseStatsRow(device),
                                    playCount = agg.playCount,
                                    watchDurationSec = agg.watchDurationSec,
                                ),
                            )
                        }
                    }
                }
            } else {
                forEachTranscodeCauseStatsGroupLegacy(baseCondition, excludeDirectPlay, onGroup)
            }
        }
    }

    private fun queryDimensionStatsAggregates(baseCondition: Op<Boolean>): List<DimStatsAggregate> {
        val plays = SqlCountAll
        val watchedSec = PlaybackHistoryTable.watchedDurationSec.castTo(LongColumnType()).sum()
        // Explicit IS NOT NULL predicates match SQLite/PostgreSQL partial covering index idx_playback_history_stopped_dims.
        val condition =
            baseCondition and
                PlaybackHistoryTable.deviceDimId.isNotNull() and
                PlaybackHistoryTable.streamProfileDimId.isNotNull()
        return PlaybackHistoryTable
            .select(
                PlaybackHistoryTable.deviceDimId,
                PlaybackHistoryTable.streamProfileDimId,
                plays,
                watchedSec,
            ).where { condition }
            .groupBy(PlaybackHistoryTable.deviceDimId, PlaybackHistoryTable.streamProfileDimId)
            .map { row ->
                DimStatsAggregate(
                    deviceDimId = requireNotNull(row[PlaybackHistoryTable.deviceDimId]),
                    streamProfileDimId = requireNotNull(row[PlaybackHistoryTable.streamProfileDimId]),
                    playCount = row[plays],
                    watchDurationSec = row[watchedSec] ?: 0L,
                )
            }
    }

    private fun forEachClientStatsGroupLegacy(
        baseCondition: Op<Boolean>,
        onGroup: (ClientStatsGroup) -> Unit,
    ) {
        // Exactly the columns the client breakdowns read, so plays in one group are counted alike
        val groupedBy =
            listOf(
                PlaybackHistoryTable.streamDecision,
                PlaybackHistoryTable.videoDecision,
                PlaybackHistoryTable.audioDecision,
                PlaybackHistoryTable.subtitleDecision,
                PlaybackHistoryTable.videoCodec,
                PlaybackHistoryTable.audioCodec,
                PlaybackHistoryTable.transcodeVideoCodec,
                PlaybackHistoryTable.transcodeAudioCodec,
                PlaybackHistoryTable.container,
                PlaybackHistoryTable.transcodeContainer,
                PlaybackHistoryTable.playerProduct,
                PlaybackHistoryTable.playerName,
                PlaybackHistoryTable.playerPlatform,
                PlaybackHistoryTable.mediaType,
            )
        val plays = PlaybackHistoryTable.id.count()
        val watchedSec = PlaybackHistoryTable.watchedDurationSec.castTo(LongColumnType()).sum()
        PlaybackHistoryTable
            .select(groupedBy + plays + watchedSec)
            .where { baseCondition }
            .let { query -> groupedBy.fold(query) { grouped, column -> grouped.groupBy(column) } }
            .fetchSize(STATS_STREAM_FETCH_SIZE)
            .forEach { row ->
                onGroup(
                    ClientStatsGroup(
                        client = row.toGroupedClientStatsRow(),
                        playCount = row[plays],
                        watchDurationSec = row[watchedSec] ?: 0L,
                    ),
                )
            }
    }

    private fun forEachTranscodeCauseStatsGroupLegacy(
        baseCondition: Op<Boolean>,
        excludeDirectPlay: Boolean,
        onGroup: (TranscodeCauseStatsGroup) -> Unit,
    ) {
        val condition =
            if (excludeDirectPlay) {
                baseCondition and
                    (PlaybackHistoryTable.streamDecision.lowerCase() neq "direct_play") and
                    (PlaybackHistoryTable.streamDecision.lowerCase() neq "directplay")
            } else {
                baseCondition
            }
        val groupedBy =
            listOf(
                PlaybackHistoryTable.streamDecision,
                PlaybackHistoryTable.videoDecision,
                PlaybackHistoryTable.audioDecision,
                PlaybackHistoryTable.hwTranscode,
                PlaybackHistoryTable.mediaType,
                PlaybackHistoryTable.subtitleDecision,
                PlaybackHistoryTable.subtitleCodec,
                PlaybackHistoryTable.videoCodec,
                PlaybackHistoryTable.transcodeVideoCodec,
                PlaybackHistoryTable.videoResolution,
                PlaybackHistoryTable.transcodeVideoResolution,
                PlaybackHistoryTable.audioCodec,
                PlaybackHistoryTable.transcodeAudioCodec,
                PlaybackHistoryTable.audioChannels,
                PlaybackHistoryTable.transcodeAudioChannels,
                PlaybackHistoryTable.container,
                PlaybackHistoryTable.transcodeContainer,
                PlaybackHistoryTable.hdrToneMapped,
                PlaybackHistoryTable.serverTranscodeReasons,
                PlaybackHistoryTable.primaryTranscodeCause,
                PlaybackHistoryTable.transcodeCauses,
                PlaybackHistoryTable.playerProduct,
                PlaybackHistoryTable.playerName,
                PlaybackHistoryTable.playerPlatform,
            )
        val plays = PlaybackHistoryTable.id.count()
        val watchedSec = PlaybackHistoryTable.watchedDurationSec.castTo(LongColumnType()).sum()
        PlaybackHistoryTable
            .select(groupedBy + plays + watchedSec)
            .where { condition }
            .let { query -> groupedBy.fold(query) { grouped, column -> grouped.groupBy(column) } }
            .fetchSize(STATS_STREAM_FETCH_SIZE)
            .forEach { row ->
                onGroup(
                    TranscodeCauseStatsGroup(
                        row =
                            TranscodeCauseStatsRow(
                                streamDecision = row[PlaybackHistoryTable.streamDecision],
                                videoDecision = row[PlaybackHistoryTable.videoDecision],
                                audioDecision = row[PlaybackHistoryTable.audioDecision],
                                hwTranscode = row[PlaybackHistoryTable.hwTranscode],
                                mediaType = row[PlaybackHistoryTable.mediaType],
                                subtitleDecision = row[PlaybackHistoryTable.subtitleDecision],
                                subtitleCodec = row[PlaybackHistoryTable.subtitleCodec],
                                videoCodec = row[PlaybackHistoryTable.videoCodec],
                                transcodeVideoCodec = row[PlaybackHistoryTable.transcodeVideoCodec],
                                videoResolution = row[PlaybackHistoryTable.videoResolution],
                                transcodeVideoResolution = row[PlaybackHistoryTable.transcodeVideoResolution],
                                audioCodec = row[PlaybackHistoryTable.audioCodec],
                                transcodeAudioCodec = row[PlaybackHistoryTable.transcodeAudioCodec],
                                audioChannels = row[PlaybackHistoryTable.audioChannels],
                                transcodeAudioChannels = row[PlaybackHistoryTable.transcodeAudioChannels],
                                container = row[PlaybackHistoryTable.container],
                                transcodeContainer = row[PlaybackHistoryTable.transcodeContainer],
                                hdrToneMapped = row[PlaybackHistoryTable.hdrToneMapped],
                                serverTranscodeReasons = row[PlaybackHistoryTable.serverTranscodeReasons],
                                primaryTranscodeCause = row[PlaybackHistoryTable.primaryTranscodeCause],
                                transcodeCauses = row[PlaybackHistoryTable.transcodeCauses],
                                playerProduct = row[PlaybackHistoryTable.playerProduct],
                                playerName = row[PlaybackHistoryTable.playerName],
                                playerPlatform = row[PlaybackHistoryTable.playerPlatform],
                            ),
                        playCount = row[plays],
                        watchDurationSec = row[watchedSec] ?: 0L,
                    ),
                )
            }
    }
}

private data class DimStatsAggregate(
    val deviceDimId: Int,
    val streamProfileDimId: Int,
    val playCount: Long,
    val watchDurationSec: Long,
)

internal fun buildStatsCondition(
    serverId: String?,
    userIds: Set<String>?,
    fromMs: Long?,
    toMs: Long?,
): Op<Boolean> {
    val predicates = mutableListOf<Op<Boolean>>()
    serverId?.let { predicates += PlaybackHistoryTable.serverId eq it }
    userIds?.let { predicates += PlaybackHistoryTable.userId inList it }
    fromMs?.let { predicates += PlaybackHistoryTable.stoppedAtMs greaterEq it }
    toMs?.let { predicates += PlaybackHistoryTable.stoppedAtMs lessEq it }
    return if (predicates.isEmpty()) {
        Op.TRUE
    } else {
        predicates.reduce { acc, next -> acc and next }
    }
}

private class RawMovieRollupBucket(
    var ratingKey: String,
    var title: String,
    var year: Int?,
    var serverId: String,
) {
    var thumbPath: String? = null
    var latestThumbServerId: String? = null
    var latestThumbRatingKey: String? = null
    var playCount: Long = 0L
    var watchDurationSec: Long = 0L
    var completedPlays: Long = 0L
    var watchRatioBp: Long = 0L
    val viewers = HashMap<String, LongArray>()

    fun addViewer(
        viewerKey: String,
        watchSec: Long,
        completed: Long,
        ratioBp: Long,
    ) {
        val arr = viewers.getOrPut(viewerKey) { LongArray(4) }
        arr[0] += 1L
        arr[1] += watchSec
        arr[2] += completed
        arr[3] += ratioBp
    }
}

private class RawShowRollupBucket(
    var title: String,
    var lastRatingKey: String,
    var lastServerId: String,
) {
    var latestThumbRatingKey: String? = null
    var latestThumbServerId: String? = null
    var latestThumbPath: String? = null
    var playCount: Long = 0L
    var watchDurationSec: Long = 0L
    var completedPlays: Long = 0L
    var watchRatioBp: Long = 0L
    val viewers = HashMap<String, LongArray>()

    fun addViewer(
        viewerKey: String,
        watchSec: Long,
        completed: Long,
        ratioBp: Long,
    ) {
        val arr = viewers.getOrPut(viewerKey) { LongArray(4) }
        arr[0] += 1L
        arr[1] += watchSec
        arr[2] += completed
        arr[3] += ratioBp
    }
}

private class RawRewatchedRollupBucket(
    var ratingKey: String,
    var mediaType: String,
    var title: String,
    var grandparentTitle: String?,
    var serverId: String,
) {
    var thumbPath: String? = null
    var latestThumbServerId: String? = null
    var latestThumbRatingKey: String? = null
    val viewers = HashMap<String, LongArray>()

    fun addViewerPlay(
        viewerKey: String,
        watchSec: Long,
        completed: Long,
        ratioBp: Long,
    ) {
        val arr = viewers.getOrPut(viewerKey) { LongArray(4) }
        arr[0] += 1L
        arr[1] += watchSec
        arr[2] += completed
        arr[3] += ratioBp
    }
}

private class RawTrackRollupBucket(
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

private data class RawRankedTopMedia(
    val candidate: TopMediaRollupCandidate,
    val effectiveCompletions: Long,
    val watchRatioBp: Long,
    val hybridScore: Double = 0.0,
)

@Suppress("LongParameterList")
private fun buildRawTopMediaStatsRollup(
    movies: Map<String, RawMovieRollupBucket>,
    shows: Map<String, RawShowRollupBucket>,
    distinctMovieViewers: Set<String>,
    movieMetric: TopMediaSortMetric,
    showMetric: TopMediaSortMetric,
    rankingStrategy: TopMediaRankingStrategy,
    isServerWide: Boolean,
    watchedThresholdPercent: Int,
    limit: Int,
): TopMediaStatsRollup {
    if (rankingStrategy == TopMediaRankingStrategy.OVERVIEW) {
        return buildRawOverviewTopMedia(movies, shows, movieMetric, showMetric, watchedThresholdPercent, limit)
    }
    val (movieMode, topMovies) = buildRawWrappedMovies(movies, distinctMovieViewers, isServerWide, watchedThresholdPercent, limit)
    val topShows = buildRawWrappedShows(shows, showMetric, isServerWide, watchedThresholdPercent, limit)
    return TopMediaStatsRollup(
        uniqueMoviesCount = movies.size,
        uniqueShowsCount = shows.size,
        topMovies = topMovies,
        topShows = topShows,
        topMoviesRankingMode = movieMode,
    )
}

@Suppress("LongParameterList")
private fun buildRawOverviewTopMedia(
    movies: Map<String, RawMovieRollupBucket>,
    shows: Map<String, RawShowRollupBucket>,
    movieMetric: TopMediaSortMetric,
    showMetric: TopMediaSortMetric,
    watchedThresholdPercent: Int,
    limit: Int,
): TopMediaStatsRollup {
    val topMovies =
        movies.values
            .map { bucket ->
                val resolvedRatingKey = bucket.latestThumbRatingKey ?: bucket.ratingKey
                val resolvedServerId =
                    if (bucket.latestThumbRatingKey != null) {
                        bucket.latestThumbServerId ?: bucket.serverId
                    } else {
                        bucket.serverId
                    }
                TopMediaRollupCandidate(
                    ratingKey = resolvedRatingKey,
                    title = bucket.title,
                    playCount = bucket.playCount,
                    watchDurationSec = bucket.watchDurationSec,
                    thumbPath = bucket.thumbPath,
                    serverId = resolvedServerId,
                    completedPlayCount = effectiveCompletions(bucket.completedPlays, bucket.watchRatioBp, watchedThresholdPercent),
                    year = bucket.year,
                )
            }.sortedWith(topCandidateComparator(movieMetric))
            .take(limit)
    val topShows =
        shows.values
            .map { bucket ->
                val rk = bucket.latestThumbRatingKey ?: bucket.lastRatingKey
                val sid =
                    if (bucket.latestThumbRatingKey != null) {
                        bucket.latestThumbServerId ?: bucket.lastServerId
                    } else {
                        bucket.lastServerId
                    }
                TopMediaRollupCandidate(
                    ratingKey = rk,
                    title = bucket.title,
                    playCount = bucket.playCount,
                    watchDurationSec = bucket.watchDurationSec,
                    thumbPath = bucket.latestThumbPath,
                    serverId = sid,
                    completedPlayCount = effectiveCompletions(bucket.completedPlays, bucket.watchRatioBp, watchedThresholdPercent),
                )
            }.sortedWith(topCandidateComparator(showMetric))
            .take(limit)
    return TopMediaStatsRollup(
        uniqueMoviesCount = movies.size,
        uniqueShowsCount = shows.size,
        topMovies = topMovies,
        topShows = topShows,
    )
}

private fun buildRawWrappedMovies(
    movies: Map<String, RawMovieRollupBucket>,
    distinctMovieViewers: Set<String>,
    isServerWide: Boolean,
    watchedThresholdPercent: Int,
    limit: Int,
): Pair<TopMoviesRankingMode?, List<TopMediaRollupCandidate>> {
    val rankedMovies =
        movies.values.map { bucket ->
            var totalE = 0L
            var uniqueCompleted = 0
            if (isServerWide) {
                for (vals in bucket.viewers.values) {
                    val viewerE = effectiveCompletions(vals[2], vals[3], watchedThresholdPercent)
                    totalE += viewerE
                    if (viewerE >= 1L) uniqueCompleted++
                }
            } else {
                totalE = effectiveCompletions(bucket.completedPlays, bucket.watchRatioBp, watchedThresholdPercent)
            }
            val resolvedRatingKey = bucket.latestThumbRatingKey ?: bucket.ratingKey
            val resolvedServerId =
                if (bucket.latestThumbRatingKey != null) {
                    bucket.latestThumbServerId ?: bucket.serverId
                } else {
                    bucket.serverId
                }
            RawRankedTopMedia(
                candidate =
                    TopMediaRollupCandidate(
                        ratingKey = resolvedRatingKey,
                        title = bucket.title,
                        playCount = bucket.playCount,
                        watchDurationSec = bucket.watchDurationSec,
                        thumbPath = bucket.thumbPath,
                        serverId = resolvedServerId,
                        completedPlayCount = totalE,
                        uniqueViewers = if (isServerWide) uniqueCompleted else null,
                        year = bucket.year,
                    ),
                effectiveCompletions = totalE,
                watchRatioBp = bucket.watchRatioBp,
            )
        }
    val movieMode =
        when {
            rankedMovies.isEmpty() -> null
            isServerWide && distinctMovieViewers.size > 1 -> TopMoviesRankingMode.VIEWERS
            else -> {
                val maxE = rankedMovies.maxOfOrNull { it.effectiveCompletions } ?: 0L
                if (maxE <= 1L) TopMoviesRankingMode.LONGEST else TopMoviesRankingMode.WATCHES
            }
        }
    val movieComp =
        when (movieMode ?: TopMoviesRankingMode.WATCHES) {
            TopMoviesRankingMode.VIEWERS ->
                compareByDescending<RawRankedTopMedia> { it.candidate.uniqueViewers ?: 0 }
                    .thenByDescending { it.effectiveCompletions }
                    .thenByDescending { it.watchRatioBp }
                    .thenByDescending { it.candidate.watchDurationSec }
                    .thenByDescending { it.candidate.playCount }
                    .thenBy { it.candidate.title.lowercase() }
            TopMoviesRankingMode.LONGEST ->
                compareByDescending<RawRankedTopMedia> { it.effectiveCompletions }
                    .thenByDescending { it.candidate.watchDurationSec }
                    .thenByDescending { it.watchRatioBp }
                    .thenByDescending { it.candidate.playCount }
                    .thenBy { it.candidate.title.lowercase() }
            TopMoviesRankingMode.WATCHES ->
                compareByDescending<RawRankedTopMedia> { it.effectiveCompletions }
                    .thenByDescending { it.watchRatioBp }
                    .thenByDescending { it.candidate.watchDurationSec }
                    .thenByDescending { it.candidate.playCount }
                    .thenBy { it.candidate.title.lowercase() }
        }
    return movieMode to rankedMovies.sortedWith(movieComp).take(limit).map { it.candidate }
}

private fun buildRawWrappedShows(
    shows: Map<String, RawShowRollupBucket>,
    showMetric: TopMediaSortMetric,
    isServerWide: Boolean,
    watchedThresholdPercent: Int,
    limit: Int,
): List<TopMediaRollupCandidate> {
    val rankedShows =
        shows.values.map { bucket ->
            var totalE = 0L
            var uniqueCompleted = 0
            var hybridScore = 0.0
            if (isServerWide) {
                for (vals in bucket.viewers.values) {
                    val viewerE = effectiveCompletions(vals[2], vals[3], watchedThresholdPercent)
                    totalE += viewerE
                    if (viewerE >= 1L) {
                        uniqueCompleted++
                        val weightInput =
                            when (showMetric) {
                                TopMediaSortMetric.PLAYS -> viewerE.toDouble()
                                TopMediaSortMetric.DURATION -> vals[1].toDouble() / RAW_SECONDS_PER_HOUR
                            }
                        hybridScore += hybridSublinearWeight(weightInput)
                    }
                }
            } else {
                totalE = effectiveCompletions(bucket.completedPlays, bucket.watchRatioBp, watchedThresholdPercent)
            }
            val rk = bucket.latestThumbRatingKey ?: bucket.lastRatingKey
            val sid = if (bucket.latestThumbRatingKey != null) bucket.latestThumbServerId ?: bucket.lastServerId else bucket.lastServerId
            RawRankedTopMedia(
                candidate =
                    TopMediaRollupCandidate(
                        ratingKey = rk,
                        title = bucket.title,
                        playCount = bucket.playCount,
                        watchDurationSec = bucket.watchDurationSec,
                        thumbPath = bucket.latestThumbPath,
                        serverId = sid,
                        completedPlayCount = totalE,
                        uniqueViewers = if (isServerWide) uniqueCompleted else null,
                    ),
                effectiveCompletions = totalE,
                watchRatioBp = bucket.watchRatioBp,
                hybridScore = hybridScore,
            )
        }
    val showComp = rawWrappedShowComparator(isServerWide, showMetric)
    return rankedShows.sortedWith(showComp).take(limit).map { it.candidate }
}

private fun rawWrappedShowComparator(
    isServerWide: Boolean,
    showMetric: TopMediaSortMetric,
): Comparator<RawRankedTopMedia> =
    if (isServerWide) {
        when (showMetric) {
            TopMediaSortMetric.PLAYS ->
                compareByDescending<RawRankedTopMedia> { it.hybridScore }
                    .thenByDescending { it.effectiveCompletions }
                    .thenByDescending { it.watchRatioBp }
                    .thenByDescending { it.candidate.watchDurationSec }
                    .thenByDescending { it.candidate.playCount }
                    .thenBy { it.candidate.title.lowercase() }
            TopMediaSortMetric.DURATION ->
                compareByDescending<RawRankedTopMedia> { it.hybridScore }
                    .thenByDescending { it.candidate.watchDurationSec }
                    .thenByDescending { it.effectiveCompletions }
                    .thenByDescending { it.watchRatioBp }
                    .thenByDescending { it.candidate.playCount }
                    .thenBy { it.candidate.title.lowercase() }
        }
    } else {
        when (showMetric) {
            TopMediaSortMetric.PLAYS ->
                compareByDescending<RawRankedTopMedia> { it.effectiveCompletions }
                    .thenByDescending { it.watchRatioBp }
                    .thenByDescending { it.candidate.watchDurationSec }
                    .thenByDescending { it.candidate.playCount }
                    .thenBy { it.candidate.title.lowercase() }
            TopMediaSortMetric.DURATION ->
                compareByDescending<RawRankedTopMedia> { if (it.effectiveCompletions > 0L) 1 else 0 }
                    .thenByDescending { it.candidate.watchDurationSec }
                    .thenByDescending { it.effectiveCompletions }
                    .thenByDescending { it.watchRatioBp }
                    .thenByDescending { it.candidate.playCount }
                    .thenBy { it.candidate.title.lowercase() }
        }
    }

/** A [ClientStatsRow] for a group of plays, whose watch time is the group's and not on the row. */
private fun ResultRow.toGroupedClientStatsRow(): ClientStatsRow =
    ClientStatsRow(
        watchedDurationSec = 0,
        streamDecision = this[PlaybackHistoryTable.streamDecision],
        videoDecision = this[PlaybackHistoryTable.videoDecision],
        audioDecision = this[PlaybackHistoryTable.audioDecision],
        subtitleDecision = this[PlaybackHistoryTable.subtitleDecision],
        videoCodec = this[PlaybackHistoryTable.videoCodec],
        audioCodec = this[PlaybackHistoryTable.audioCodec],
        transcodeVideoCodec = this[PlaybackHistoryTable.transcodeVideoCodec],
        transcodeAudioCodec = this[PlaybackHistoryTable.transcodeAudioCodec],
        container = this[PlaybackHistoryTable.container],
        transcodeContainer = this[PlaybackHistoryTable.transcodeContainer],
        playerProduct = this[PlaybackHistoryTable.playerProduct],
        playerName = this[PlaybackHistoryTable.playerName],
        playerPlatform = this[PlaybackHistoryTable.playerPlatform],
        mediaType = this[PlaybackHistoryTable.mediaType],
    )

/**
 * `floor(epochMillis / bucketMs)` in SQL, the same on SQLite and PostgreSQL. Integer division alone rounds towards
 * zero, which puts plays before 1970 in the wrong bucket, so the remainder is first made non-negative.
 */
private class UtcBucketIndex(
    private val epochMillis: Expression<Long>,
    private val bucketMs: Long,
) : ExpressionWithColumnType<Long>() {
    override val columnType: IColumnType<Long> = LongColumnType()

    override fun toQueryBuilder(queryBuilder: QueryBuilder) {
        queryBuilder {
            +"(("
            +epochMillis
            +" - ((("
            +epochMillis
            +" % $bucketMs) + $bucketMs) % $bucketMs)) / $bucketMs)"
        }
    }
}
