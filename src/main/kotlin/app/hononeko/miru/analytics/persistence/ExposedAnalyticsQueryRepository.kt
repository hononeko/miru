@file:Suppress("TooManyFunctions")

package app.hononeko.miru.analytics.persistence

import app.hononeko.miru.persistence.rollup.StatsQueryScope
import app.hononeko.miru.persistence.rollup.queryActiveUserIdsInWindow
import app.hononeko.miru.persistence.rollup.queryActiveUserIdsRollup
import app.hononeko.miru.persistence.rollup.queryBulkImportedMovieDays
import app.hononeko.miru.persistence.rollup.queryDailyDimensionRollup
import app.hononeko.miru.persistence.rollup.queryDailyPlaybackRollup
import app.hononeko.miru.persistence.rollup.queryHourlyPlaybackRollup
import app.hononeko.miru.persistence.rollup.queryHourlyUserPlaybackRollup
import app.hononeko.miru.persistence.rollup.queryMonthlyStreamTechRollup
import app.hononeko.miru.persistence.rollup.queryMostRewatched
import app.hononeko.miru.persistence.rollup.queryPersonalMoviePlaysForHighlights
import app.hononeko.miru.persistence.rollup.queryPersonalPlaysForPatterns
import app.hononeko.miru.persistence.rollup.queryPersonalPriorHistoryForPatterns
import app.hononeko.miru.persistence.rollup.queryPersonalPriorHistorySummaryForPatterns
import app.hononeko.miru.persistence.rollup.queryTopMediaRollup
import app.hononeko.miru.persistence.rollup.queryTopMusicTracks
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.ClientStatsGroup
import app.hononeko.miru.persistence.model.ClientStatsRow
import app.hononeko.miru.persistence.model.DailyDimensionStatsRollup
import app.hononeko.miru.persistence.model.DailyMediaPlayRow
import app.hononeko.miru.persistence.model.DailyPlaybackStatsRollup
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
import app.hononeko.miru.persistence.model.TopMediaSortMetric
import app.hononeko.miru.persistence.model.TopMediaStatsRollup
import app.hononeko.miru.persistence.model.TopMusicStatsRollup
import app.hononeko.miru.persistence.model.TranscodeCauseStatsGroup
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
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.time.ZoneId

private const val STATS_STREAM_FETCH_SIZE = 500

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
                .join(HistoryMediaDimTable, JoinType.INNER, PlaybackHistoryTable.mediaDimId, HistoryMediaDimTable.id)
                .join(
                    HistoryStreamProfileDimTable,
                    JoinType.INNER,
                    PlaybackHistoryTable.streamProfileDimId,
                    HistoryStreamProfileDimTable.id,
                ).select(
                    PlaybackHistoryTable.userId,
                    PlaybackHistoryTable.watchedDurationSec,
                    PlaybackHistoryTable.stoppedAtMs,
                    HistoryMediaDimTable.mediaType,
                    HistoryMediaDimTable.ratingKey,
                    HistoryMediaDimTable.title,
                    HistoryMediaDimTable.grandparentTitle,
                    HistoryMediaDimTable.thumbPath,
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
                .join(HistoryDeviceDimTable, JoinType.INNER, PlaybackHistoryTable.deviceDimId, HistoryDeviceDimTable.id)
                .join(
                    HistoryStreamProfileDimTable,
                    JoinType.INNER,
                    PlaybackHistoryTable.streamProfileDimId,
                    HistoryStreamProfileDimTable.id,
                ).select(
                    PlaybackHistoryTable.watchedDurationSec,
                    HistoryDeviceDimTable.playerProduct,
                    HistoryDeviceDimTable.playerName,
                    HistoryDeviceDimTable.playerPlatform,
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
            queryHourlyPlaybackRollup(
                tx = this,
                scope = StatsQueryScope(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs),
            )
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
            queryHourlyUserPlaybackRollup(
                tx = this,
                scope = StatsQueryScope(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs),
            )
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

    override suspend fun listActiveUserIds(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        toMs: Long?,
    ): Either<MiruError.PersistenceError, Set<String>> {
        if (userIds != null && userIds.isEmpty()) {
            return Either.Right(emptySet())
        }
        return readDatabase.exposedReadQuery("playback_history_list_active_user_ids") {
            queryActiveUserIdsRollup(
                tx = this,
                scope = StatsQueryScope(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs),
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
                .join(HistoryMediaDimTable, JoinType.INNER, PlaybackHistoryTable.mediaDimId, HistoryMediaDimTable.id)
                .select(
                    PlaybackHistoryTable.id,
                    PlaybackHistoryTable.serverId,
                    PlaybackHistoryTable.userId,
                    PlaybackHistoryTable.watchedDurationSec,
                    PlaybackHistoryTable.stoppedAtMs,
                    HistoryMediaDimTable.mediaType,
                    HistoryMediaDimTable.ratingKey,
                    HistoryMediaDimTable.title,
                    HistoryMediaDimTable.grandparentTitle,
                    HistoryMediaDimTable.thumbPath,
                ).where { condition }
                .orderBy(PlaybackHistoryTable.stoppedAtMs to SortOrder.DESC, PlaybackHistoryTable.id to SortOrder.ASC)
                .fetchSize(STATS_STREAM_FETCH_SIZE)
                .forEach { row ->
                    onRow(
                        DailyMediaPlayRow(
                            userId = row[PlaybackHistoryTable.userId],
                            mediaType = row[HistoryMediaDimTable.mediaType],
                            ratingKey = row[HistoryMediaDimTable.ratingKey],
                            title = row[HistoryMediaDimTable.title],
                            grandparentTitle = row[HistoryMediaDimTable.grandparentTitle],
                            thumbPath = row[HistoryMediaDimTable.thumbPath],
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

    override suspend fun summarizePersonalPriorHistoryForPatterns(
        userIds: Set<String>,
        beforeMs: Long,
        timeZone: ZoneId,
        candidateMovieKeys: Set<String>,
        candidateShowKeys: Set<String>,
        includePriorGenresFromCache: Boolean,
    ): Either<MiruError.PersistenceError, PriorHistoryPatternSummary?> {
        if (userIds.isEmpty()) return Either.Right(PriorHistoryPatternSummary.EMPTY)
        return readDatabase.exposedReadQuery("playback_history_summarize_personal_prior_history_for_patterns") {
            queryPersonalPriorHistorySummaryForPatterns(
                tx = this,
                userIds = userIds,
                beforeMs = beforeMs,
                timeZone = timeZone,
                candidateMovieKeys = candidateMovieKeys,
                candidateShowKeys = candidateShowKeys,
                includePriorGenresFromCache = includePriorGenresFromCache,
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
            val aggregates =
                queryMonthlyStreamTechRollup(
                    tx = this,
                    scope = StatsQueryScope(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs),
                )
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
            val aggregates =
                queryMonthlyStreamTechRollup(
                    tx = this,
                    scope = StatsQueryScope(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs),
                )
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
        }
    }
}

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
