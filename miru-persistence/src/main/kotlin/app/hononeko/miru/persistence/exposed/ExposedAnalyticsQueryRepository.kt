@file:Suppress("TooManyFunctions")

package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.persistence.rollup.SqlColumnPrefix
import app.hononeko.miru.persistence.rollup.StatsQueryScope
import app.hononeko.miru.persistence.rollup.andHistoryScope
import app.hononeko.miru.persistence.rollup.buildHistoryWhereQuery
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
import app.hononeko.miru.persistence.PreparedQuery
import app.hononeko.miru.persistence.appendAnonymousViewerCondition
import app.hononeko.miru.persistence.SqlDialectOps
import app.hononeko.miru.persistence.buildSql
import app.hononeko.miru.persistence.buildWhere
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.ClientStatsGroup
import app.hononeko.miru.persistence.model.ClientStatsRow
import app.hononeko.miru.persistence.model.DailyDimensionStatsRollup
import app.hononeko.miru.persistence.model.DailyMediaBucketRow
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
import app.hononeko.miru.persistence.model.TopStatRow
import app.hononeko.miru.persistence.model.TopStatsEntity
import app.hononeko.miru.persistence.model.TopStatsPageRecord
import app.hononeko.miru.persistence.model.TopStatsQuery
import app.hononeko.miru.persistence.model.TopStatsSortBy
import app.hononeko.miru.persistence.model.TranscodeCauseStatsGroup
import app.hononeko.miru.persistence.table.AuthAccountMediaUsersTable
import app.hononeko.miru.persistence.table.PlaybackHistoryTable
import arrow.core.Either
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.select
import java.sql.Connection
import java.sql.ResultSet
import java.time.ZoneId
import app.hononeko.miru.analytics.persistence.AnalyticsQueryRepository

private const val STATS_STREAM_FETCH_SIZE = 500
private const val MAX_PAIR_ID_OFFSET = 20

class ExposedAnalyticsQueryRepository(
    private val readDatabase: Database,
    private val dimensionStore: HistoryDimensionStore = HistoryDimensionStore(),
) : AnalyticsQueryRepository {
    constructor(
        handle: DatabaseHandle,
        dimensionStore: HistoryDimensionStore = HistoryDimensionStore(),
    ) : this(
        readDatabase = handle.readDatabase,
        dimensionStore = dimensionStore,
    )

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
            val jdbc = connection.connection as Connection
            val dialect = SqlDialectOps.forConnection(jdbc)
            val where = buildScopedWhereQuery(serverId, userIds, fromMs, toMs, dialect)
            val query =
                buildSql(dialect) {
                    append(
                        """
                        SELECT ph.user_id,
                               m.media_type,
                               m.rating_key,
                               m.title,
                               m.parent_title,
                               m.grandparent_title,
                               m.thumb_path,
                               m.library_section_key,
                               ph.watched_duration_sec,
                               s.stream_decision,
                               s.hw_transcode,
                               d.player_platform,
                               d.player_product,
                               ph.stopped_at_ms,
                               ph.completion_percent,
                               ph.is_watched,
                               s.video_decision,
                               s.audio_decision,
                               s.video_codec,
                               s.audio_codec,
                               s.video_resolution,
                               d.player_name,
                               ph.started_at_ms,
                               s.transcode_video_codec,
                               s.transcode_audio_codec,
                               s.container,
                               s.transcode_container,
                               s.subtitle_decision,
                               s.subtitle_codec,
                               s.transcode_video_resolution,
                               s.audio_channels,
                               s.transcode_audio_channels,
                               s.hdr_tone_mapped,
                               s.server_transcode_reasons,
                               s.primary_transcode_cause,
                               s.transcode_causes,
                               ph.server_id,
                               m.duration_ms,
                               m.year
                        FROM playback_history ph
                        JOIN history_device_dim d ON d.id = ph.device_dim_id
                        JOIN history_stream_profile_dim s ON s.id = ph.stream_profile_dim_id
                        JOIN history_media_dim m ON m.id = ph.media_dim_id
                        """.trimIndent(),
                    )
                    append("\n")
                    appendQuery(where)
                    append("\nORDER BY ph.stopped_at_ms ASC, ph.id ASC")
                }
            query.forEachRow(jdbc, dialect, fetchSize = STATS_STREAM_FETCH_SIZE) { rs ->
                onRow(rs.toPlaybackHistoryStatsRow())
            }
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
            val jdbc = connection.connection as Connection
            val dialect = SqlDialectOps.forConnection(jdbc)
            val where = buildScopedWhereQuery(serverId, userIds, fromMs, toMs, dialect)
            val query =
                buildSql(dialect) {
                    append(
                        """
                        SELECT ph.user_id,
                               m.media_type,
                               m.rating_key,
                               m.title,
                               m.grandparent_title,
                               m.thumb_path,
                               ph.watched_duration_sec,
                               s.stream_decision,
                               s.hw_transcode,
                               ph.stopped_at_ms
                        FROM playback_history ph
                        JOIN history_media_dim m ON m.id = ph.media_dim_id
                        JOIN history_stream_profile_dim s ON s.id = ph.stream_profile_dim_id
                        """.trimIndent(),
                    )
                    append("\n")
                    appendQuery(where)
                    append("\nORDER BY ph.stopped_at_ms ASC, ph.id ASC")
                }
            query.forEachRow(jdbc, dialect, fetchSize = STATS_STREAM_FETCH_SIZE) { rs ->
                onRow(
                    OverviewStatsRow(
                        userId = rs.getString(1),
                        mediaType = rs.getString(2),
                        ratingKey = rs.getString(3),
                        title = rs.getString(4),
                        grandparentTitle = rs.getString(5),
                        thumbPath = rs.getString(6),
                        watchedDurationSec = rs.getInt(7),
                        streamDecision = rs.getString(8),
                        hwTranscode = rs.getBoolean(9),
                        stoppedAtMs = rs.getLong(10),
                    ),
                )
            }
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
            val jdbc = connection.connection as Connection
            val dialect = SqlDialectOps.forConnection(jdbc)
            val where = buildScopedWhereQuery(serverId, userIds, fromMs, toMs, dialect)
            val query =
                buildSql(dialect) {
                    append(
                        """
                        SELECT ph.watched_duration_sec,
                               d.player_product,
                               d.player_name,
                               d.player_platform,
                               s.stream_decision,
                               s.video_decision,
                               s.audio_decision,
                               s.subtitle_decision,
                               s.video_codec,
                               s.audio_codec,
                               s.transcode_video_codec,
                               s.transcode_audio_codec,
                               s.container,
                               s.transcode_container,
                               s.media_type
                        FROM playback_history ph
                        JOIN history_device_dim d ON d.id = ph.device_dim_id
                        JOIN history_stream_profile_dim s ON s.id = ph.stream_profile_dim_id
                        """.trimIndent(),
                    )
                    append("\n")
                    appendQuery(where)
                }
            query.forEachRow(jdbc, dialect, fetchSize = STATS_STREAM_FETCH_SIZE) { rs ->
                onRow(
                    ClientStatsRow(
                        watchedDurationSec = rs.getInt(1),
                        playerProduct = rs.getString(2),
                        playerName = rs.getString(3),
                        playerPlatform = rs.getString(4),
                        streamDecision = rs.getString(5),
                        videoDecision = rs.getString(6),
                        audioDecision = rs.getString(7),
                        subtitleDecision = rs.getString(8),
                        videoCodec = rs.getString(9),
                        audioCodec = rs.getString(10),
                        transcodeVideoCodec = rs.getString(11),
                        transcodeAudioCodec = rs.getString(12),
                        container = rs.getString(13),
                        transcodeContainer = rs.getString(14),
                        mediaType = rs.getString(15),
                    ),
                )
            }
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
            val jdbc = connection.connection as Connection
            val dialect = SqlDialectOps.forConnection(jdbc)
            val where = buildScopedWhereQuery(serverId, userIds, fromMs, toMs, dialect)
            buildSql(dialect) {
                append("SELECT ph.stopped_at_ms, ph.watched_duration_sec FROM playback_history ph ")
                appendQuery(where)
            }.forEachRow(jdbc, dialect, fetchSize = STATS_STREAM_FETCH_SIZE) { rs ->
                onRow(rs.getLong(1), rs.getInt(2))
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
            val jdbc = connection.connection as Connection
            val dialect = SqlDialectOps.forConnection(jdbc)
            val where = buildScopedWhereQuery(serverId, userIds, fromMs, toMs, dialect)
            buildSql(dialect) {
                append("SELECT ph.stopped_at_ms, ph.user_id, ph.watched_duration_sec FROM playback_history ph ")
                appendQuery(where)
            }.forEachRow(jdbc, dialect, fetchSize = STATS_STREAM_FETCH_SIZE) { rs ->
                onRow(rs.getLong(1), rs.getString(2), rs.getInt(3))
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
            val jdbc = connection.connection as Connection
            val dialect = SqlDialectOps.forConnection(jdbc)
            val where = buildScopedWhereQuery(serverId, userIds, fromMs, toMs, dialect)
            // Intentionally unordered: DailyMediaAccumulator tracks exact max (stoppedAtMs, id) in any order,
            // enabling Hash Join + PostgreSQL BRIN Bitmap Heap Scan without index-order heap fetches.
            val query =
                buildSql(dialect) {
                    append(
                        """
                        SELECT ph.id,
                               ph.server_id,
                               ph.user_id,
                               ph.watched_duration_sec,
                               ph.stopped_at_ms,
                               m.media_type,
                               m.rating_key,
                               m.title,
                               m.grandparent_title,
                               m.thumb_path
                        FROM playback_history ph
                        JOIN history_media_dim m ON m.id = ph.media_dim_id
                        """.trimIndent(),
                    )
                    append("\n")
                    appendQuery(where)
                }
            query.forEachRow(jdbc, dialect, fetchSize = STATS_STREAM_FETCH_SIZE) { rs ->
                onRow(
                    DailyMediaPlayRow(
                        id = rs.getString(1),
                        serverId = rs.getString(2),
                        userId = rs.getString(3),
                        watchedDurationSec = rs.getInt(4),
                        stoppedAtMs = rs.getLong(5),
                        mediaType = rs.getString(6),
                        ratingKey = rs.getString(7),
                        title = rs.getString(8),
                        grandparentTitle = rs.getString(9),
                        thumbPath = rs.getString(10),
                    ),
                )
            }
        }
    }

    override suspend fun forEachDailyMediaBucket(
        bucketWidthMs: Long,
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        toMs: Long?,
        onBucket: (DailyMediaBucketRow) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> {
        if (userIds != null && userIds.isEmpty()) {
            return Either.Right(Unit)
        }
        if (bucketWidthMs <= 0L || fromMs == null || fromMs < 0L) {
            return forEachDailyMediaPlay(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs) { row ->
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
        }
        return readDatabase.exposedReadQuery("playback_history_aggregate_daily_media_buckets") {
            val jdbc = connection.connection as Connection
            val dialect = SqlDialectOps.forConnection(jdbc)
            val bigintCast = dialect.bigintCastSuffix
            val maxPairExpr = dialect.maxLexPairExpr("ph.stopped_at_ms", "ph.id")
            val where = buildScopedWhereQuery(serverId, userIds, fromMs, toMs, dialect)
            val query =
                buildSql(dialect) {
                    append(
                        """
                        WITH agg AS (
                            SELECT ph.server_id,
                                   ph.user_id,
                                   ph.media_dim_id,
                                   COUNT(*)$bigintCast AS play_count,
                                   COALESCE(SUM(ph.watched_duration_sec)$bigintCast, 0) AS watch_duration_sec,
                                   MAX(ph.stopped_at_ms) AS max_stopped_at_ms,
                                   MAX($maxPairExpr) AS max_pair
                            FROM playback_history ph
                        """.trimIndent(),
                    )
                    append("\n")
                    appendQuery(where)
                    append("\n    GROUP BY (ph.stopped_at_ms / ")
                    param(bucketWidthMs)
                    append(
                        """
                        ), ph.server_id, ph.user_id, ph.media_dim_id
                        )
                        SELECT a.server_id,
                               a.user_id,
                               a.play_count,
                               a.watch_duration_sec,
                               a.max_stopped_at_ms,
                               a.max_pair,
                               m.media_type,
                               m.rating_key,
                               m.title,
                               m.grandparent_title,
                               m.thumb_path
                        FROM agg a
                        JOIN history_media_dim m ON m.id = a.media_dim_id
                        """.trimIndent(),
                    )
                }
            query.forEachRow(jdbc, dialect, fetchSize = STATS_STREAM_FETCH_SIZE) { rs ->
                val maxPair = rs.getString(6)
                val maxId =
                    if (maxPair != null && maxPair.length >= MAX_PAIR_ID_OFFSET) {
                        maxPair.substring(MAX_PAIR_ID_OFFSET)
                    } else {
                        ""
                    }
                onBucket(
                    DailyMediaBucketRow(
                        serverId = rs.getString(1),
                        userId = rs.getString(2),
                        playCount = rs.getLong(3),
                        watchDurationSec = rs.getLong(4),
                        maxStoppedAtMs = rs.getLong(5),
                        maxId = maxId,
                        mediaType = rs.getString(7),
                        ratingKey = rs.getString(8),
                        title = rs.getString(9),
                        grandparentTitle = rs.getString(10),
                        thumbPath = rs.getString(11),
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
        maxRows: Int?,
    ): Either<MiruError.PersistenceError, List<PersonalPatternPlayRow>> {
        if (userIds.isEmpty() || fromMs > toMs) return Either.Right(emptyList())
        if (maxRows != null && maxRows <= 0) return Either.Right(emptyList())
        return readDatabase.exposedReadQuery("playback_history_list_personal_plays_for_patterns") {
            queryPersonalPlaysForPatterns(
                tx = this,
                userIds = userIds,
                fromMs = fromMs,
                toMs = toMs,
                maxRows = maxRows,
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
        beforePlayId: String?,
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
                beforePlayId = beforePlayId,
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

    override suspend fun queryTopStats(
        query: TopStatsQuery,
        anonymousServerIds: Set<String>,
    ): Either<MiruError.PersistenceError, TopStatsPageRecord> {
        if (query.userIds?.isEmpty() == true) {
            return Either.Right(TopStatsPageRecord.EMPTY)
        }
        val safeLimit = query.limit.coerceAtLeast(0)
        val safeOffset = query.offset.coerceAtLeast(0)

        return readDatabase.exposedReadQuery("analytics_query_top_stats") {
            val jdbc = connection.connection as Connection
            val dialect = SqlDialectOps.forConnection(jdbc)
            val spec = buildTopStatsSqlSpec(query, anonymousServerIds, safeLimit, safeOffset, dialect)
            val totalCount =
                spec.countQuery.query(jdbc, dialect) { rs ->
                    if (rs.next()) rs.getLong(1) else 0L
                }
            if (totalCount == 0L || safeLimit == 0 || safeOffset.toLong() >= totalCount) {
                return@exposedReadQuery TopStatsPageRecord(items = emptyList(), totalCount = totalCount)
            }

            val items = ArrayList<TopStatRow>(safeLimit.coerceAtMost(256))
            spec.pageQuery.forEachRow(jdbc, dialect) { rs ->
                items += rs.toTopStatRow(query)
            }
            TopStatsPageRecord(items = items, totalCount = totalCount)
        }
    }
}

private data class TopStatsSqlSpec(
    val countQuery: PreparedQuery,
    val pageQuery: PreparedQuery,
)

private fun buildTopStatsSqlSpec(
    query: TopStatsQuery,
    anonymousServerIds: Set<String> = emptySet(),
    limit: Int,
    offset: Int,
    dialect: SqlDialectOps,
): TopStatsSqlSpec {
    val sortedAnonymous = anonymousServerIds.sorted()
    val where =
        buildWhere(dialect) {
            andHistoryScope(
                scope = StatsQueryScope(query.serverId, query.userIds, query.fromMs, query.toMs),
                prefix = SqlColumnPrefix.PH,
            )
            query.librarySectionKey?.let { sectionKey ->
                and {
                    append("m.library_section_key = ")
                    param(sectionKey)
                }
            }
            when (query.entity) {
                TopStatsEntity.MOVIES -> andRaw("LOWER(m.media_type) = 'movie'")
                TopStatsEntity.SHOWS -> andRaw("LOWER(m.media_type) = 'episode'")
                TopStatsEntity.ARTISTS -> andRaw("LOWER(m.media_type) = 'track'")
                TopStatsEntity.CHANNELS -> andRaw("LOWER(m.media_type) = 'live_tv'")
                TopStatsEntity.USERS ->
                    and {
                        append("NOT (")
                        appendAnonymousViewerCondition(sortedAnonymous)
                        append(" AND link.account_id IS NULL)")
                    }
            }
        }
    val groupKeyExpr = topStatsGroupKeyExpr(query.entity, query.serverId)
    val displayTitleExpr = topStatsDisplayTitleExpr(query.entity)
    val canonicalViewerFragment =
        if (query.entity != TopStatsEntity.USERS) {
            buildSql(dialect) {
                append("CASE WHEN ")
                appendAnonymousViewerCondition(sortedAnonymous)
                append(" AND link.account_id IS NULL THEN NULL ELSE COALESCE(link.account_id, ph.user_id) END")
            }
        } else {
            PreparedQuery("COALESCE(link.account_id, ph.user_id)", emptyList())
        }
    val (orderByInner, orderByOuter) = topStatsOrderByClauses(query.sortBy)

    val countQuery =
        buildSql(dialect) {
            append(
                """
                SELECT COUNT(DISTINCT $groupKeyExpr)
                FROM playback_history ph
                JOIN history_media_dim m ON m.id = ph.media_dim_id
                LEFT JOIN users u ON u.id = ph.user_id
                LEFT JOIN auth_account_media_users link ON link.media_user_id = ph.user_id
                """.trimIndent(),
            )
            append("\n")
            appendQuery(where)
        }
    val pageQuery =
        buildTopStatsPageQuery(
            dialect = dialect,
            groupKeyExpr = groupKeyExpr,
            displayTitleExpr = displayTitleExpr,
            canonicalViewerFragment = canonicalViewerFragment,
            where = where,
            orderByInner = orderByInner,
            orderByOuter = orderByOuter,
            limit = limit,
            offset = offset,
        )
    return TopStatsSqlSpec(countQuery = countQuery, pageQuery = pageQuery)
}

private fun buildTopStatsPageQuery(
    dialect: SqlDialectOps,
    groupKeyExpr: String,
    displayTitleExpr: String,
    canonicalViewerFragment: PreparedQuery,
    where: PreparedQuery,
    orderByInner: String,
    orderByOuter: String,
    limit: Int,
    offset: Int,
): PreparedQuery =
    buildSql(dialect) {
        append(
            """
            WITH filtered AS (
                SELECT
                    $groupKeyExpr AS group_key,
                    $displayTitleExpr AS display_title,
                    m.rating_key,
                    m.year,
                    ph.server_id,
                    m.library_section_key,
                    m.thumb_path,
                    ph.user_id,
            """.trimIndent(),
        )
        append("\n        ")
        appendQuery(canonicalViewerFragment)
        append(" AS canonical_viewer_id,\n")
        append(
            """
                    ph.watched_duration_sec,
                    ph.stopped_at_ms,
                    ph.id
                FROM playback_history ph
                JOIN history_media_dim m ON m.id = ph.media_dim_id
                LEFT JOIN users u ON u.id = ph.user_id
                LEFT JOIN auth_account_media_users link ON link.media_user_id = ph.user_id
            """.trimIndent(),
        )
        append("\n    ")
        appendQuery(where)
        append(
            """

            ),
            agg AS (
                SELECT
                    group_key,
                    COUNT(*) AS play_count,
                    COALESCE(SUM(watched_duration_sec), 0) AS watch_sec,
                    COUNT(DISTINCT canonical_viewer_id) AS unique_viewers,
                    MAX(stopped_at_ms) AS last_watched_at_ms
                FROM filtered
                GROUP BY group_key
            ),
            ranked AS (
                SELECT group_key, play_count, watch_sec, unique_viewers, last_watched_at_ms
                FROM agg
                ORDER BY $orderByInner
                LIMIT 
            """.trimIndent(),
        )
        param(limit)
        append(" OFFSET ")
        param(offset)
        append(
            """

            ),
            latest AS (
                SELECT
                    f.group_key,
                    f.display_title,
                    f.rating_key,
                    f.year,
                    f.server_id,
                    f.library_section_key,
                    f.thumb_path,
                    f.user_id,
                    ROW_NUMBER() OVER (PARTITION BY f.group_key ORDER BY f.stopped_at_ms DESC, f.id DESC) AS rn
                FROM filtered f
                JOIN ranked r ON r.group_key = f.group_key
            )
            SELECT
                r.group_key,
                l.display_title,
                l.rating_key,
                l.year,
                l.server_id,
                l.library_section_key,
                l.thumb_path,
                l.user_id,
                r.play_count,
                r.watch_sec,
                r.unique_viewers,
                r.last_watched_at_ms
            FROM ranked r
            JOIN latest l ON l.group_key = r.group_key AND l.rn = 1
            ORDER BY $orderByOuter
            """.trimIndent(),
        )
    }

private fun topStatsGroupKeyExpr(
    entity: TopStatsEntity,
    serverId: String?,
): String =
    when (entity) {
        TopStatsEntity.MOVIES -> "LOWER(TRIM(m.title)) || '|' || COALESCE(CAST(m.year AS TEXT), '')"
        TopStatsEntity.SHOWS, TopStatsEntity.ARTISTS, TopStatsEntity.CHANNELS ->
            "LOWER(COALESCE(NULLIF(TRIM(m.grandparent_title), ''), TRIM(m.title)))"
        TopStatsEntity.USERS ->
            if (serverId == null) "COALESCE(link.account_id, ph.user_id)" else "ph.user_id"
    }

private fun topStatsDisplayTitleExpr(entity: TopStatsEntity): String =
    when (entity) {
        TopStatsEntity.MOVIES -> "m.title"
        TopStatsEntity.SHOWS, TopStatsEntity.ARTISTS, TopStatsEntity.CHANNELS ->
            "COALESCE(NULLIF(TRIM(m.grandparent_title), ''), m.title)"
        TopStatsEntity.USERS -> "ph.user_id"
    }

private fun topStatsOrderByClauses(sortBy: TopStatsSortBy): Pair<String, String> =
    when (sortBy) {
        TopStatsSortBy.PLAYS ->
            "play_count DESC, watch_sec DESC, last_watched_at_ms DESC, group_key ASC" to
                "r.play_count DESC, r.watch_sec DESC, r.last_watched_at_ms DESC, r.group_key ASC"
        TopStatsSortBy.DURATION ->
            "watch_sec DESC, play_count DESC, last_watched_at_ms DESC, group_key ASC" to
                "r.watch_sec DESC, r.play_count DESC, r.last_watched_at_ms DESC, r.group_key ASC"
        TopStatsSortBy.UNIQUE_VIEWERS ->
            "unique_viewers DESC, play_count DESC, watch_sec DESC, last_watched_at_ms DESC, group_key ASC" to
                "r.unique_viewers DESC, r.play_count DESC, r.watch_sec DESC, r.last_watched_at_ms DESC, r.group_key ASC"
    }

private fun ResultSet.toTopStatRow(query: TopStatsQuery): TopStatRow {
    val isUsers = query.entity == TopStatsEntity.USERS
    return TopStatRow(
        key = getString(1),
        title = getString(2),
        ratingKey = if (isUsers) null else getString(3),
        year = if (query.entity == TopStatsEntity.MOVIES) getNullableInt(4) else null,
        serverId = if (isUsers && query.serverId == null) null else getString(5),
        librarySectionKey = if (isUsers) null else getString(6),
        thumbPath = if (isUsers) null else getString(7),
        userId = if (isUsers) getString(8) else null,
        playCount = getLong(9),
        watchDurationSec = getLong(10),
        uniqueViewers = if (query.includeUniqueViewers && !isUsers) getInt(11) else null,
        lastWatchedAtMs = getLong(12),
    )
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

private fun buildScopedWhereQuery(
    serverId: String?,
    userIds: Set<String>?,
    fromMs: Long?,
    toMs: Long?,
    dialect: SqlDialectOps,
): PreparedQuery =
    buildHistoryWhereQuery(
        scope = StatsQueryScope(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs),
        prefix = SqlColumnPrefix.PH,
        dialect = dialect,
    )

internal fun ResultSet.getNullableInt(columnIndex: Int): Int? {
    val value = getInt(columnIndex)
    return if (wasNull()) null else value
}

internal fun ResultSet.getNullableLong(columnIndex: Int): Long? {
    val value = getLong(columnIndex)
    return if (wasNull()) null else value
}

private fun ResultSet.toPlaybackHistoryStatsRow(): PlaybackHistoryStatsRow =
    PlaybackHistoryStatsRow(
        userId = getString(1),
        mediaType = getString(2),
        ratingKey = getString(3),
        title = getString(4),
        parentTitle = getString(5),
        grandparentTitle = getString(6),
        thumbPath = getString(7),
        librarySectionKey = getString(8),
        watchedDurationSec = getInt(9),
        streamDecision = getString(10),
        hwTranscode = getBoolean(11),
        playerPlatform = getString(12),
        playerProduct = getString(13),
        stoppedAtMs = getLong(14),
        completionPercent = getDouble(15),
        isWatched = getBoolean(16),
        videoDecision = getString(17),
        audioDecision = getString(18),
        videoCodec = getString(19),
        audioCodec = getString(20),
        videoResolution = getString(21),
        playerName = getString(22),
        startedAtMs = getLong(23),
        transcodeVideoCodec = getString(24),
        transcodeAudioCodec = getString(25),
        container = getString(26),
        transcodeContainer = getString(27),
        subtitleDecision = getString(28),
        subtitleCodec = getString(29),
        transcodeVideoResolution = getString(30),
        audioChannels = getNullableInt(31),
        transcodeAudioChannels = getNullableInt(32),
        hdrToneMapped = getBoolean(33),
        serverTranscodeReasons = getString(34),
        primaryTranscodeCause = getString(35),
        transcodeCauses = getString(36),
        serverId = getString(37),
        durationMs = getLong(38),
        year = getNullableInt(39),
    )
