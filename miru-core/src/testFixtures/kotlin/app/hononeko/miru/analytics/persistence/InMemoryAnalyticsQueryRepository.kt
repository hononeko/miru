@file:Suppress("TooManyFunctions")

package app.hononeko.miru.analytics.persistence

import app.hononeko.miru.analytics.rollup.completionPercentToBp
import app.hononeko.miru.analytics.rollup.effectiveCompletions
import app.hononeko.miru.analytics.rollup.hybridSublinearWeight
import app.hononeko.miru.analytics.rollup.rewatchedCandidateComparator
import app.hononeko.miru.analytics.rollup.rollupUtcDay
import app.hononeko.miru.analytics.rollup.topCandidateComparator
import app.hononeko.miru.analytics.rollup.topTrackCandidateComparator
import app.hononeko.miru.analytics.rollup.watchRatioToBp
import app.hononeko.miru.domain.EffectiveStreamDecision
import app.hononeko.miru.domain.MediaPlaybackSemantics
import app.hononeko.miru.domain.classifyStreamDecision
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.normalizeClientKey
import app.hononeko.miru.domain.normalizeLiveTvChannelTitle
import app.hononeko.miru.domain.normalizeMovieKey
import app.hononeko.miru.domain.normalizePlatformKey
import app.hononeko.miru.domain.normalizePlayerPlatformKey
import app.hononeko.miru.domain.normalizeShowTitle
import app.hononeko.miru.domain.normalizeTrackKey
import app.hononeko.miru.domain.parsePlayerPlatformKey
import app.hononeko.miru.persistence.model.ClientStatsGroup
import app.hononeko.miru.persistence.model.ClientStatsRow
import app.hononeko.miru.persistence.model.DailyDimensionStatsRollup
import app.hononeko.miru.persistence.model.DailyMediaBucketRow
import app.hononeko.miru.persistence.model.DailyMediaPlayRow
import app.hononeko.miru.persistence.model.DailyPlaybackStatsRollup
import app.hononeko.miru.persistence.model.DailyUserRollupBucket
import app.hononeko.miru.persistence.model.DecisionRollupBucket
import app.hononeko.miru.persistence.model.DimensionCountDuration
import app.hononeko.miru.persistence.model.HourlyPlayBucket
import app.hononeko.miru.persistence.model.HourlyUserPlayBucket
import app.hononeko.miru.persistence.model.MovieImportDayBucket
import app.hononeko.miru.persistence.model.OverviewStatsRow
import app.hononeko.miru.persistence.model.PersonalMoviePlayRow
import app.hononeko.miru.persistence.model.PersonalPatternPlayRow
import app.hononeko.miru.persistence.model.PlaybackHistoryStatsRow
import app.hononeko.miru.persistence.model.PriorHistoryPatternSummary
import app.hononeko.miru.persistence.model.PriorMediaPlayRow
import app.hononeko.miru.persistence.model.RewatchedMediaRollupCandidate
import app.hononeko.miru.persistence.model.TopMediaRankingStrategy
import app.hononeko.miru.persistence.model.TopMediaRollupCandidate
import app.hononeko.miru.persistence.model.TopMediaSortMetric
import app.hononeko.miru.persistence.model.TopMediaStatsRollup
import app.hononeko.miru.persistence.model.TopMoviesRankingMode
import app.hononeko.miru.persistence.model.TopMusicStatsRollup
import app.hononeko.miru.persistence.model.TopStatRow
import app.hononeko.miru.persistence.model.TopStatsEntity
import app.hononeko.miru.persistence.model.TopStatsPageRecord
import app.hononeko.miru.persistence.model.TopStatsQuery
import app.hononeko.miru.persistence.model.TopStatsSortBy
import app.hononeko.miru.persistence.model.TopTrackRollupCandidate
import app.hononeko.miru.persistence.model.TranscodeCauseStatsGroup
import app.hononeko.miru.persistence.model.TranscodeCauseStatsRow
import arrow.core.Either
import arrow.core.raise.either
import java.time.ZoneId

private const val MILLIS_PER_UTC_HOUR = 3_600_000L
private const val RAW_SECONDS_PER_HOUR = 3_600.0

/**
 * In-memory raw-row reference implementation of [AnalyticsQueryRepository] for unit tests and
 * SQL/rollup pushdown parity verification (`AnalyticsPushdownParitySpec`).
 *
 * Extracted from production `AnalyticsQueryRepository` so production interfaces never silently fall
 * back to full raw-row in-memory scans.
 */
@Suppress("LongParameterList")
open class InMemoryAnalyticsQueryRepository(
    private val rowsProvider: suspend (
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        toMs: Long?,
    ) -> Either<MiruError.PersistenceError, List<PlaybackHistoryStatsRow>>,
    private val viewerLinksProvider: suspend () -> Either<MiruError.PersistenceError, Map<String, String>> = {
        Either.Right(emptyMap())
    },
    private val anonymousUserIdsProvider: suspend () -> Either<MiruError.PersistenceError, Set<String>> = {
        Either.Right(emptySet())
    },
    private val personalMoviePlaysProvider: suspend (
        serverId: String?,
        userIds: Set<String>,
        fromMs: Long,
        toMs: Long,
    ) -> Either<MiruError.PersistenceError, List<PersonalMoviePlayRow>> = { _, _, _, _ -> Either.Right(emptyList()) },
    private val bulkImportedMovieDaysProvider: suspend (
        buckets: Set<MovieImportDayBucket>,
        threshold: Int,
    ) -> Either<MiruError.PersistenceError, Set<MovieImportDayBucket>> = { _, _ -> Either.Right(emptySet()) },
    private val personalPlaysForPatternsProvider: suspend (
        userIds: Set<String>,
        fromMs: Long,
        toMs: Long,
        maxRows: Int?,
    ) -> Either<MiruError.PersistenceError, List<PersonalPatternPlayRow>> = { _, _, _, _ -> Either.Right(emptyList()) },
    private val personalPriorHistoryProvider: suspend (
        userIds: Set<String>,
        beforeMs: Long,
    ) -> Either<MiruError.PersistenceError, List<PriorMediaPlayRow>> = { _, _ -> Either.Right(emptyList()) },
    private val activeUserIdsInWindowProvider: suspend (
        fromMs: Long,
        toMs: Long,
    ) -> Either<MiruError.PersistenceError, Set<String>> = { _, _ -> Either.Right(emptySet()) },
) : AnalyticsQueryRepository {
    /**
     * Wraps a concrete [AnalyticsQueryRepository] so raw row fetches delegate to [delegate] while
     * every rollup/SQL aggregation folds those raw rows in Kotlin for parity testing.
     */
    constructor(delegate: AnalyticsQueryRepository) : this(
        rowsProvider = { serverId, userIds, fromMs, toMs ->
            delegate.listForStats(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs)
        },
        viewerLinksProvider = { delegate.loadCanonicalViewerLinks() },
        personalMoviePlaysProvider = { serverId, userIds, fromMs, toMs ->
            delegate.listPersonalMoviePlaysForHighlights(serverId, userIds, fromMs, toMs)
        },
        bulkImportedMovieDaysProvider = { buckets, threshold ->
            delegate.findBulkImportedMovieDays(buckets, threshold)
        },
        personalPlaysForPatternsProvider = { userIds, fromMs, toMs, maxRows ->
            delegate.listPersonalPlaysForPatterns(userIds, fromMs, toMs, maxRows)
        },
        personalPriorHistoryProvider = { userIds, beforeMs ->
            delegate.listPersonalPriorHistoryForPatterns(userIds, beforeMs)
        },
        activeUserIdsInWindowProvider = { fromMs, toMs ->
            delegate.findActiveUserIdsInWindow(fromMs, toMs)
        },
    )

    /** Builds a pure in-memory analytics repository backed by a static collection of [rows]. */
    constructor(
        rows: List<PlaybackHistoryStatsRow>,
        viewerLinks: Map<String, String> = emptyMap(),
    ) : this(
        rowsProvider = { serverId, userIds, fromMs, toMs ->
            Either.Right(
                rows.filter { row ->
                    (serverId == null || row.serverId == serverId) &&
                        (userIds == null || row.userId in userIds) &&
                        (fromMs == null || row.stoppedAtMs >= fromMs) &&
                        (toMs == null || row.stoppedAtMs <= toMs)
                },
            )
        },
        viewerLinksProvider = { Either.Right(viewerLinks) },
        activeUserIdsInWindowProvider = { fromMs, toMs ->
            Either.Right(
                rows
                    .asSequence()
                    .filter { it.stoppedAtMs in fromMs..toMs }
                    .map { it.userId }
                    .toSet(),
            )
        },
    )

    override suspend fun listForStats(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        toMs: Long?,
    ): Either<MiruError.PersistenceError, List<PlaybackHistoryStatsRow>> =
        if (userIds != null && userIds.isEmpty()) {
            Either.Right(emptyList())
        } else {
            rowsProvider(serverId, userIds, fromMs, toMs)
        }

    override suspend fun forEachStatsRow(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        toMs: Long?,
        onRow: (PlaybackHistoryStatsRow) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> =
        listForStats(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs).map { rows ->
            rows.forEach(onRow)
        }

    override suspend fun forEachOverviewStatsRow(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        toMs: Long?,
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

    override suspend fun forEachClientStatsRow(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        toMs: Long?,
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

    override suspend fun forEachHeatmapSample(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        toMs: Long?,
        onRow: (stoppedAtMs: Long, watchedDurationSec: Int) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> =
        listForStats(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs).map { rows ->
            for (row in rows) {
                onRow(row.stoppedAtMs, row.watchedDurationSec)
            }
        }

    override suspend fun aggregatePlaysByUtcHour(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        toMs: Long?,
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

    override suspend fun aggregatePlaysByUtcHourAndUser(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        toMs: Long?,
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

    override suspend fun forEachLocalDayUserSample(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        toMs: Long?,
        onRow: (stoppedAtMs: Long, userId: String, watchedDurationSec: Int) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> =
        forEachStatsRow(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs) { row ->
            onRow(row.stoppedAtMs, row.userId, row.watchedDurationSec)
        }

    override suspend fun forEachClientStatsGroup(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        toMs: Long?,
        onGroup: (ClientStatsGroup) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> =
        forEachClientStatsRow(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs) { row ->
            onGroup(ClientStatsGroup(client = row, playCount = 1L, watchDurationSec = row.watchedDurationSec.toLong()))
        }

    override suspend fun forEachTranscodeCauseStatsGroup(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        toMs: Long?,
        excludeDirectPlay: Boolean,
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

    override suspend fun aggregateDailyPlaybackStats(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        toMs: Long?,
        includePerDayUsers: Boolean,
        includeDailyBuckets: Boolean,
    ): Either<MiruError.PersistenceError, DailyPlaybackStatsRollup> {
        val decisions = HashMap<Pair<String, Boolean>, LongArray>()
        val daily = HashMap<Pair<Long, String?>, LongArray>()
        var completionExcludedPlays = 0L
        return forEachStatsRow(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs) { row ->
            val watchSec = row.watchedDurationSec.toLong()
            val supportsCompletion = MediaPlaybackSemantics.supportsCompletionPercent(row.mediaType)
            if (!supportsCompletion) {
                completionExcludedPlays++
            }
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
            if (supportsCompletion) {
                dArr[3] += completionPercentToBp(row.completionPercent)
            }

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
                completionExcludedPlays = completionExcludedPlays,
            )
        }
    }

    override suspend fun listActiveUserIds(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        toMs: Long?,
    ): Either<MiruError.PersistenceError, Set<String>> {
        if (userIds != null && userIds.isEmpty()) return Either.Right(emptySet())
        val active = HashSet<String>()
        return forEachStatsRow(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs) { row ->
            active += row.userId
        }.map { active }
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
            val sectionKey = if (includeLibraries) row.librarySectionKey?.takeIf { it.isNotBlank() } else null
            if (includeLibraries && !(MediaPlaybackSemantics.isLiveTv(row.mediaType) && sectionKey == null)) {
                val libKey = row.serverId to sectionKey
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

    override suspend fun loadCanonicalViewerLinks(): Either<MiruError.PersistenceError, Map<String, String>> =
        viewerLinksProvider()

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
    ): Either<MiruError.PersistenceError, TopMediaStatsRollup> =
        either {
            val isServerWideWrapped = rankingStrategy == TopMediaRankingStrategy.WRAPPED && userIds == null
            val viewerLinks = if (isServerWideWrapped) loadCanonicalViewerLinks().bind() else emptyMap()
            val movies = HashMap<String, RawMovieRollupBucket>()
            val shows = HashMap<String, RawShowRollupBucket>()
            val channels = HashMap<String, RawShowRollupBucket>()
            val distinctMovieViewers = HashSet<String>()

            forEachStatsRow(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs) { row ->
                accumulateTopMediaRow(
                    row = row,
                    rankingStrategy = rankingStrategy,
                    isServerWideWrapped = isServerWideWrapped,
                    viewerLinks = viewerLinks,
                    movies = movies,
                    shows = shows,
                    channels = channels,
                    distinctMovieViewers = distinctMovieViewers,
                )
            }.bind()

            buildRawTopMediaStatsRollup(
                movies = movies,
                shows = shows,
                channels = channels,
                distinctMovieViewers = distinctMovieViewers,
                movieMetric = movieMetric,
                showMetric = showMetric,
                rankingStrategy = rankingStrategy,
                isServerWide = userIds == null,
                watchedThresholdPercent = watchedThresholdPercent,
                limit = limit.coerceAtLeast(0),
            )
        }

    override suspend fun aggregateMostRewatched(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        toMs: Long?,
        metric: TopMediaSortMetric,
        limit: Int,
        watchedThresholdPercent: Int,
    ): Either<MiruError.PersistenceError, List<RewatchedMediaRollupCandidate>> =
        either {
            val safeLimit = limit.coerceAtLeast(0)
            if (safeLimit == 0) return@either emptyList()
            val isPersonal = userIds != null
            val viewerLinks = if (isPersonal) emptyMap() else loadCanonicalViewerLinks().bind()
            val buckets = HashMap<String, RawRewatchedRollupBucket>()

            forEachStatsRow(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs) { row ->
                if (!MediaPlaybackSemantics.isVodForPatternsAndRewatches(row.mediaType)) return@forEachStatsRow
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
                    toRewatchedCandidate(bucket, isPersonal, watchedThresholdPercent)
                }.sortedWith(rewatchedCandidateComparator(metric))
                .take(safeLimit)
        }

    override suspend fun aggregateTopMusicStats(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        toMs: Long?,
        metric: TopMediaSortMetric,
        limit: Int,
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

    override suspend fun forEachDailyMediaPlay(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        toMs: Long?,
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

    override suspend fun forEachDailyMediaBucket(
        bucketWidthMs: Long,
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        toMs: Long?,
        onBucket: (DailyMediaBucketRow) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> =
        forEachDailyMediaPlay(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs) { row ->
            onBucket(
                DailyMediaBucketRow(
                    userId = row.userId,
                    mediaType = row.mediaType,
                    ratingKey = row.ratingKey,
                    title = row.title,
                    grandparentTitle = row.grandparentTitle,
                    thumbPath = row.thumbPath,
                    playCount = 1L,
                    watchDurationSec = row.watchedDurationSec.toLong(),
                    maxStoppedAtMs = row.stoppedAtMs,
                    serverId = row.serverId,
                    maxId = row.id,
                ),
            )
        }

    override suspend fun listDailyMediaBucketsForWindow(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long,
        toMs: Long,
    ): Either<MiruError.PersistenceError, List<DailyMediaBucketRow>> {
        if ((userIds != null && userIds.isEmpty()) || fromMs > toMs) {
            return Either.Right(emptyList())
        }
        val rows = ArrayList<DailyMediaBucketRow>()
        return forEachDailyMediaPlay(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs) { row ->
            rows +=
                DailyMediaBucketRow(
                    userId = row.userId,
                    mediaType = row.mediaType,
                    ratingKey = row.ratingKey,
                    title = row.title,
                    grandparentTitle = row.grandparentTitle,
                    thumbPath = row.thumbPath,
                    playCount = 1L,
                    watchDurationSec = row.watchedDurationSec.toLong(),
                    maxStoppedAtMs = row.stoppedAtMs,
                    serverId = row.serverId,
                    maxId = row.id,
                )
        }.map { rows }
    }

    override suspend fun listPersonalMoviePlaysForHighlights(
        serverId: String?,
        userIds: Set<String>,
        fromMs: Long,
        toMs: Long,
    ): Either<MiruError.PersistenceError, List<PersonalMoviePlayRow>> =
        personalMoviePlaysProvider(serverId, userIds, fromMs, toMs)

    override suspend fun findBulkImportedMovieDays(
        buckets: Set<MovieImportDayBucket>,
        threshold: Int,
    ): Either<MiruError.PersistenceError, Set<MovieImportDayBucket>> =
        bulkImportedMovieDaysProvider(buckets, threshold)

    override suspend fun listPersonalPlaysForPatterns(
        userIds: Set<String>,
        fromMs: Long,
        toMs: Long,
        maxRows: Int?,
    ): Either<MiruError.PersistenceError, List<PersonalPatternPlayRow>> =
        personalPlaysForPatternsProvider(userIds, fromMs, toMs, maxRows)

    override suspend fun listPersonalPriorHistoryForPatterns(
        userIds: Set<String>,
        beforeMs: Long,
    ): Either<MiruError.PersistenceError, List<PriorMediaPlayRow>> =
        personalPriorHistoryProvider(userIds, beforeMs)

    override suspend fun summarizePersonalPriorHistoryForPatterns(
        userIds: Set<String>,
        beforeMs: Long,
        timeZone: ZoneId,
        candidateMovieKeys: Set<String>,
        candidateShowKeys: Set<String>,
        includePriorGenresFromCache: Boolean,
        beforePlayId: String?,
    ): Either<MiruError.PersistenceError, PriorHistoryPatternSummary?> = Either.Right(null)

    override suspend fun findActiveUserIdsInWindow(
        fromMs: Long,
        toMs: Long,
    ): Either<MiruError.PersistenceError, Set<String>> =
        activeUserIdsInWindowProvider(fromMs, toMs)

    override suspend fun queryTopStats(
        query: TopStatsQuery,
        anonymousServerIds: Set<String>,
    ): Either<MiruError.PersistenceError, TopStatsPageRecord> =
        either {
            if (query.userIds?.isEmpty() == true) {
                return@either TopStatsPageRecord.EMPTY
            }
            val anonymousUserIds = anonymousUserIdsProvider().bind()
            val needsLinks =
                query.entity == TopStatsEntity.USERS || query.includeUniqueViewers
            val viewerLinks = if (needsLinks) loadCanonicalViewerLinks().bind() else emptyMap()
            val buckets = HashMap<String, RawTopStatsBucket>()

            forEachStatsRow(
                serverId = query.serverId,
                userIds = query.userIds,
                fromMs = query.fromMs,
                toMs = query.toMs,
            ) { row ->
                accumulateRawTopStatsRow(buckets, query, anonymousServerIds, anonymousUserIds, viewerLinks, row)
            }.bind()

            paginateRawTopStatsBuckets(buckets, query)
        }
}

@Suppress("LongParameterList")
private fun accumulateTopMediaRow(
    row: PlaybackHistoryStatsRow,
    rankingStrategy: TopMediaRankingStrategy,
    isServerWideWrapped: Boolean,
    viewerLinks: Map<String, String>,
    movies: MutableMap<String, RawMovieRollupBucket>,
    shows: MutableMap<String, RawShowRollupBucket>,
    channels: MutableMap<String, RawShowRollupBucket>,
    distinctMovieViewers: MutableSet<String>,
) {
    val watchSec = row.watchedDurationSec.toLong()
    val completed = if (row.isWatched) 1L else 0L
    val ratioBp = watchRatioToBp(row.watchedDurationSec, row.durationMs, row.isWatched)
    val viewerKey = if (isServerWideWrapped) viewerLinks[row.userId] ?: row.userId else "__personal__"
    when {
        row.mediaType.equals("movie", ignoreCase = true) -> {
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
        }

        row.mediaType.equals("episode", ignoreCase = true) -> {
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

        rankingStrategy == TopMediaRankingStrategy.OVERVIEW && MediaPlaybackSemantics.isLiveTv(row.mediaType) -> {
            val channelKey = MediaPlaybackSemantics.rollupGroupKey(row.mediaType, row.title, row.grandparentTitle, row.year)
            if (channelKey != null) {
                val channelTitle = normalizeLiveTvChannelTitle(row.grandparentTitle, row.title)
                val bucket = channels.getOrPut(channelKey) { RawShowRollupBucket(channelTitle, row.ratingKey, row.serverId) }
                bucket.title = channelTitle
                bucket.lastRatingKey = row.ratingKey
                bucket.lastServerId = row.serverId
                bucket.playCount++
                bucket.watchDurationSec += row.watchedDurationSec.coerceAtLeast(0).toLong()
                if (!row.thumbPath.isNullOrBlank()) {
                    bucket.latestThumbRatingKey = row.ratingKey
                    bucket.latestThumbServerId = row.serverId
                    bucket.latestThumbPath = row.thumbPath
                }
            }
        }
    }
}

private fun toRewatchedCandidate(
    bucket: RawRewatchedRollupBucket,
    isPersonal: Boolean,
    watchedThresholdPercent: Int,
): RewatchedMediaRollupCandidate? {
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
    if (uniqueRewatchers == 0) return null
    val resolvedRatingKey = bucket.latestThumbRatingKey ?: bucket.ratingKey
    val resolvedServerId =
        if (bucket.latestThumbRatingKey != null) {
            bucket.latestThumbServerId ?: bucket.serverId
        } else {
            bucket.serverId
        }
    return RewatchedMediaRollupCandidate(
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
}

private fun accumulateRawTopStatsRow(
    buckets: MutableMap<String, RawTopStatsBucket>,
    query: TopStatsQuery,
    anonymousServerIds: Set<String>,
    anonymousUserIds: Set<String>,
    viewerLinks: Map<String, String>,
    row: PlaybackHistoryStatsRow,
) {
    if (query.librarySectionKey != null && row.librarySectionKey != query.librarySectionKey) {
        return
    }
    val expectedMediaType =
        when (query.entity) {
            TopStatsEntity.MOVIES -> "movie"
            TopStatsEntity.SHOWS -> "episode"
            TopStatsEntity.ARTISTS -> "track"
            TopStatsEntity.CHANNELS -> "live_tv"
            TopStatsEntity.USERS -> null
        }
    if (expectedMediaType != null && !row.mediaType.equals(expectedMediaType, ignoreCase = true)) {
        return
    }
    val isUnlinkedAnonymousViewer =
        (row.serverId in anonymousServerIds || row.userId in anonymousUserIds) && row.userId !in viewerLinks
    if (query.entity == TopStatsEntity.USERS && isUnlinkedAnonymousViewer) {
        return
    }
    val canonicalViewer = viewerLinks[row.userId] ?: row.userId
    val (groupKey, displayTitle) = resolveRawTopStatsGroupKey(query, row, canonicalViewer)
    val bucket =
        buckets.getOrPut(groupKey) {
            RawTopStatsBucket(
                key = groupKey,
                title = displayTitle,
                ratingKey = row.ratingKey,
                year = row.year,
                serverId = row.serverId,
                librarySectionKey = row.librarySectionKey,
                thumbPath = row.thumbPath,
                userId = row.userId,
            )
        }
    val trackViewers = query.includeUniqueViewers && query.entity != TopStatsEntity.USERS && !isUnlinkedAnonymousViewer
    bucket.updateFrom(displayTitle, row, canonicalViewer, trackViewers)
}

private fun resolveRawTopStatsGroupKey(
    query: TopStatsQuery,
    row: PlaybackHistoryStatsRow,
    canonicalViewer: String,
): Pair<String, String> =
    when (query.entity) {
        TopStatsEntity.MOVIES ->
            "${row.title.trim().lowercase()}|${row.year?.toString().orEmpty()}" to row.title
        TopStatsEntity.SHOWS, TopStatsEntity.ARTISTS, TopStatsEntity.CHANNELS -> {
            val resolvedTitle = row.grandparentTitle?.trim()?.takeIf { it.isNotEmpty() } ?: row.title
            resolvedTitle.trim().lowercase() to resolvedTitle
        }
        TopStatsEntity.USERS -> {
            val key = if (query.serverId == null) canonicalViewer else row.userId
            key to row.userId
        }
    }

private fun paginateRawTopStatsBuckets(
    buckets: Map<String, RawTopStatsBucket>,
    query: TopStatsQuery,
): TopStatsPageRecord {
    val comparator =
        when (query.sortBy) {
            TopStatsSortBy.PLAYS ->
                compareByDescending<RawTopStatsBucket> { it.playCount }
                    .thenByDescending { it.watchDurationSec }
                    .thenByDescending { it.lastWatchedAtMs }
                    .thenBy { it.key }
            TopStatsSortBy.DURATION ->
                compareByDescending<RawTopStatsBucket> { it.watchDurationSec }
                    .thenByDescending { it.playCount }
                    .thenByDescending { it.lastWatchedAtMs }
                    .thenBy { it.key }
            TopStatsSortBy.UNIQUE_VIEWERS ->
                compareByDescending<RawTopStatsBucket> { it.viewers.size }
                    .thenByDescending { it.playCount }
                    .thenByDescending { it.watchDurationSec }
                    .thenByDescending { it.lastWatchedAtMs }
                    .thenBy { it.key }
        }

    val totalCount = buckets.size.toLong()
    val safeLimit = query.limit.coerceAtLeast(0)
    val safeOffset = query.offset.coerceAtLeast(0)
    if (safeLimit == 0 || safeOffset >= buckets.size) {
        return TopStatsPageRecord(items = emptyList(), totalCount = totalCount)
    }
    val isUsers = query.entity == TopStatsEntity.USERS
    val pageRows =
        buckets.values
            .sortedWith(comparator)
            .drop(safeOffset)
            .take(safeLimit)
            .map { b ->
                TopStatRow(
                    key = b.key,
                    title = b.title,
                    ratingKey = if (isUsers) null else b.ratingKey,
                    year = if (query.entity == TopStatsEntity.MOVIES) b.year else null,
                    serverId = if (isUsers && query.serverId == null) null else b.serverId,
                    librarySectionKey = if (isUsers) null else b.librarySectionKey,
                    thumbPath = if (isUsers) null else b.thumbPath,
                    userId = if (isUsers) b.userId else null,
                    playCount = b.playCount,
                    watchDurationSec = b.watchDurationSec,
                    uniqueViewers = if (query.includeUniqueViewers && !isUsers) b.viewers.size else null,
                    lastWatchedAtMs = b.lastWatchedAtMs,
                )
            }
    return TopStatsPageRecord(items = pageRows, totalCount = totalCount)
}

private class RawTopStatsBucket(
    val key: String,
    var title: String,
    var ratingKey: String?,
    var year: Int?,
    var serverId: String?,
    var librarySectionKey: String?,
    var thumbPath: String?,
    var userId: String?,
) {
    var playCount: Long = 0L
    var watchDurationSec: Long = 0L
    var lastWatchedAtMs: Long = Long.MIN_VALUE
    val viewers = HashSet<String>()

    fun updateFrom(
        displayTitle: String,
        row: PlaybackHistoryStatsRow,
        canonicalViewer: String,
        trackViewers: Boolean,
    ) {
        title = displayTitle
        ratingKey = row.ratingKey
        year = row.year
        serverId = row.serverId
        librarySectionKey = row.librarySectionKey
        thumbPath = row.thumbPath
        userId = row.userId
        playCount += 1L
        watchDurationSec += row.watchedDurationSec.toLong()
        if (row.stoppedAtMs > lastWatchedAtMs) {
            lastWatchedAtMs = row.stoppedAtMs
        }
        if (trackViewers) {
            viewers += canonicalViewer
        }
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
    channels: Map<String, RawShowRollupBucket>,
    distinctMovieViewers: Set<String>,
    movieMetric: TopMediaSortMetric,
    showMetric: TopMediaSortMetric,
    rankingStrategy: TopMediaRankingStrategy,
    isServerWide: Boolean,
    watchedThresholdPercent: Int,
    limit: Int,
): TopMediaStatsRollup {
    if (rankingStrategy == TopMediaRankingStrategy.OVERVIEW) {
        return buildRawOverviewTopMedia(movies, shows, channels, movieMetric, showMetric, watchedThresholdPercent, limit)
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

private fun buildRawOverviewTopMedia(
    movies: Map<String, RawMovieRollupBucket>,
    shows: Map<String, RawShowRollupBucket>,
    channels: Map<String, RawShowRollupBucket>,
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
    val topChannels =
        channels.values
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
                    completedPlayCount = 0L,
                )
            }.sortedWith(topCandidateComparator(showMetric))
            .take(limit)
    return TopMediaStatsRollup(
        uniqueMoviesCount = movies.size,
        uniqueShowsCount = shows.size,
        topMovies = topMovies,
        topShows = topShows,
        uniqueChannelsCount = channels.size,
        topChannels = topChannels,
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
