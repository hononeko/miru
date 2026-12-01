package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.escapeLikePattern
import app.hononeko.miru.persistence.exposedQuery
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.ClientStatsGroup
import app.hononeko.miru.persistence.model.ClientStatsRow
import app.hononeko.miru.persistence.model.DailyDimensionStatsRollup
import app.hononeko.miru.persistence.model.DailyMediaPlayRow
import app.hononeko.miru.persistence.model.DailyPlaybackStatsRollup
import app.hononeko.miru.persistence.model.DailyUserRollupBucket
import app.hononeko.miru.persistence.model.DecisionRollupBucket
import app.hononeko.miru.persistence.model.DimensionCountDuration
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.HistoryPage
import app.hononeko.miru.persistence.model.HistorySortDirection
import app.hononeko.miru.persistence.model.HistorySortField
import app.hononeko.miru.persistence.model.HourlyPlayBucket
import app.hononeko.miru.persistence.model.MediaPlayRow
import app.hononeko.miru.persistence.model.MediaPlaySummary
import app.hononeko.miru.persistence.model.MovieImportDayBucket
import app.hononeko.miru.persistence.model.OverviewStatsRow
import app.hononeko.miru.persistence.model.PersonalMoviePlayRow
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryStatsRow
import app.hononeko.miru.persistence.model.RewatchedMediaRollupCandidate
import app.hononeko.miru.persistence.model.SessionFinalizationOutcome
import app.hononeko.miru.persistence.model.SessionFinalizationRequest
import app.hononeko.miru.persistence.model.TopMediaRankingStrategy
import app.hononeko.miru.persistence.model.TopMediaRollupCandidate
import app.hononeko.miru.persistence.model.TopMediaSortMetric
import app.hononeko.miru.persistence.model.TopMediaStatsRollup
import app.hononeko.miru.persistence.model.TopMoviesRankingMode
import app.hononeko.miru.persistence.model.UserPlaybackBreakdownRow
import app.hononeko.miru.persistence.model.UserPlaybackSummary
import app.hononeko.miru.persistence.model.buildFinalizedHistoryRecord
import app.hononeko.miru.persistence.model.mergeHistoryCandidate
import app.hononeko.miru.persistence.table.ActiveSessionsTable
import app.hononeko.miru.persistence.table.AuthAccountMediaUsersTable
import app.hononeko.miru.persistence.table.MediaItemsCacheTable
import app.hononeko.miru.persistence.table.PlaybackHistoryTable
import app.hononeko.miru.persistence.table.UsersTable
import arrow.core.Either
import arrow.core.raise.either
import org.jetbrains.exposed.v1.core.Case
import org.jetbrains.exposed.v1.core.Coalesce
import org.jetbrains.exposed.v1.core.Expression
import org.jetbrains.exposed.v1.core.ExpressionWithColumnType
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.LikePattern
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
import org.jetbrains.exposed.v1.core.intLiteral
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.like
import org.jetbrains.exposed.v1.core.lowerCase
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.statements.UpdateBuilder
import org.jetbrains.exposed.v1.core.sum
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.insertIgnore
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.update
import java.util.UUID
import kotlin.math.roundToLong

private const val IMPORT_KEY_QUERY_CHUNK_SIZE = 500
private const val WATCH_TIME_KEY_CHUNK_SIZE = 500
private const val STATS_STREAM_FETCH_SIZE = 500
private const val COMPLETION_ROUNDING_SCALE = 100.0
private const val MILLIS_PER_UTC_HOUR = 3_600_000L
private const val MILLIS_PER_SECOND = 1_000L

@Suppress("TooManyFunctions")
interface PlaybackHistoryRepository {
    suspend fun insert(record: PlaybackHistoryRecord): Either<MiruError.PersistenceError, PlaybackHistoryRecord>

    suspend fun insertIfAbsentByImportKey(record: PlaybackHistoryRecord): Either<MiruError.PersistenceError, Boolean>

    suspend fun insertBatchIfAbsentByImportKey(records: List<PlaybackHistoryRecord>): Either<MiruError.PersistenceError, Int>

    suspend fun findExistingImportKeys(keys: Set<String>): Either<MiruError.PersistenceError, Set<String>>

    suspend fun findById(id: String): Either<MiruError.PersistenceError, PlaybackHistoryRecord?>

    suspend fun findLatestMergeCandidate(
        serverId: String,
        userId: String,
        ratingKey: String,
        minStoppedAtMs: Long,
        playerMachineId: String? = null,
    ): Either<MiruError.PersistenceError, PlaybackHistoryRecord?>

    suspend fun updateMergedSession(record: PlaybackHistoryRecord): Either<MiruError.PersistenceError, Boolean>

    /** Whether [finalizeActiveSession] atomically deletes the active session row in the same transaction. */
    val claimsActiveSessionOnFinalize: Boolean
        get() = false

    suspend fun finalizeActiveSession(
        request: SessionFinalizationRequest,
        historyIdGenerator: () -> String = { UUID.randomUUID().toString() },
    ): Either<MiruError.PersistenceError, SessionFinalizationOutcome> =
        either {
            val record = request.session
            if (request.resumeMergeWindowSeconds > 0) {
                val minStoppedAtMs = record.startedAtMs - request.resumeMergeWindowSeconds * MILLIS_PER_SECOND
                val candidate =
                    findLatestMergeCandidate(
                        serverId = record.serverId,
                        userId = record.userId,
                        ratingKey = record.media.ratingKey,
                        minStoppedAtMs = minStoppedAtMs,
                        playerMachineId = record.player.playerMachineId,
                    ).bind()
                if (candidate != null &&
                    candidate.stoppedAtMs <= record.startedAtMs &&
                    candidate.player.playerMachineId == record.player.playerMachineId
                ) {
                    val (merged, wasPreviouslyWatched) = mergeHistoryCandidate(candidate, request)
                    updateMergedSession(merged).bind()
                    return@either SessionFinalizationOutcome.Merged(merged, wasPreviouslyWatched)
                }
            }
            if (request.watchedDurationSec < request.minPlayDurationSeconds) {
                return@either SessionFinalizationOutcome.BelowMinDuration
            }
            val historyRecord = buildFinalizedHistoryRecord(request, historyIdGenerator())
            insert(historyRecord).bind()
            SessionFinalizationOutcome.Inserted(historyRecord)
        }

    suspend fun query(filter: HistoryFilter): Either<MiruError.PersistenceError, HistoryPage>

    suspend fun summarizeByUser(
        userIds: Set<String>? = null,
    ): Either<MiruError.PersistenceError, Map<String, UserPlaybackSummary>>

    suspend fun summarizeByRatingKey(
        ratingKey: String,
        allowedUserIds: Set<String>? = null,
        serverId: String? = null,
    ): Either<MiruError.PersistenceError, MediaPlaySummary>

    suspend fun summarizeSeriesByTitle(
        seriesTitle: String,
        allowedUserIds: Set<String>? = null,
        serverId: String? = null,
    ): Either<MiruError.PersistenceError, MediaPlaySummary>

    /**
     * Most recent recorded play matching [ratingKey] (optionally scoped to [serverId] and [allowedUserIds]),
     * used to build archived media details when the item is no longer on the media server.
     */
    suspend fun findLatestByRatingKey(
        ratingKey: String,
        allowedUserIds: Set<String>? = null,
        serverId: String? = null,
    ): Either<MiruError.PersistenceError, PlaybackHistoryRecord?> = Either.Right(null)

    suspend fun listRecentByUser(
        userId: String,
        limit: Int = 10,
    ): Either<MiruError.PersistenceError, List<PlaybackHistoryRecord>>

    /** The latest [limit] plays of any of [userIds], newest first, with ties in the order [query] lists them. */
    suspend fun listRecentByUsers(
        userIds: Set<String>,
        serverId: String? = null,
        limit: Int = 10,
    ): Either<MiruError.PersistenceError, List<PlaybackHistoryRecord>>

    /** Play counts and watch time of [userIds], one row per combination of the values a user's plays break down by. */
    suspend fun summarizeUserPlaybackBreakdown(
        userIds: Set<String>,
        serverId: String? = null,
    ): Either<MiruError.PersistenceError, List<UserPlaybackBreakdownRow>>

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

    /** Plays of [mediaTypes] on a server that stopped at or after [fromMs], oldest first. */
    suspend fun forEachMediaPlay(
        serverId: String,
        mediaTypes: Set<String>,
        fromMs: Long,
        userIds: Set<String>? = null,
        onRow: (MediaPlayRow) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> = Either.Right(Unit)

    /**
     * Plays on a server that a question about watch time is about, oldest first: those of [userId] when it is given, and
     * those of an item when [itemRatingKey] is. An item's plays are the ones with its rating key and the ones of cached
     * items whose show or artist it is. With [grandparentTitle], also the ones whose show or artist has that title, so that
     * episodes and tracks that are no longer in the library are found too: callers decide which of those are the item's.
     */
    suspend fun forEachWatchTimePlay(
        serverId: String,
        userId: String? = null,
        itemRatingKey: String? = null,
        grandparentTitle: String? = null,
        mediaTypes: Set<String>? = null,
        onRow: (MediaPlayRow) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> = Either.Right(Unit)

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

    /** Whether [userId] has any recorded play in history from [playerMachineId]. */
    suspend fun hasUserSeenDevice(
        userId: String,
        playerMachineId: String,
    ): Either<MiruError.PersistenceError, Boolean> = Either.Right(false)

    /**
     * Checks whether the pre-aggregated stats rollup tables match `playback_history` and rebuilds them
     * atomically inside one transaction when drifted (e.g. first boot after V25 or rollback recovery).
     * Returns `true` if a rebuild occurred, `false` if already in sync.
     */
    suspend fun reconcileStatsRollupsIfNeeded(
        nowMs: Long = System.currentTimeMillis(),
    ): Either<MiruError.PersistenceError, Boolean> = Either.Right(false)

    /** Daily play/duration totals (optionally per raw user id) and decision/completion totals across the window. */
    suspend fun aggregateDailyPlaybackStats(
        serverId: String? = null,
        userIds: Set<String>? = null,
        fromMs: Long? = null,
        toMs: Long? = null,
        includePerDayUsers: Boolean = true,
    ): Either<MiruError.PersistenceError, DailyPlaybackStatsRollup> {
        val decisions = HashMap<Pair<String, Boolean>, LongArray>()
        val daily = HashMap<Pair<Long, String?>, LongArray>()
        return forEachStatsRow(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs) { row ->
            val watchSec = row.watchedDurationSec.toLong()
            val dArr = decisions.getOrPut(row.streamDecision.lowercase() to row.hwTranscode) { LongArray(4) }
            dArr[0] += 1L
            dArr[1] += watchSec
            if (row.isWatched) dArr[2] += 1L
            dArr[3] += completionPercentToBp(row.completionPercent)

            val dayKey = rollupUtcDay(row.stoppedAtMs) to if (includePerDayUsers) row.userId else null
            val dayArr = daily.getOrPut(dayKey) { LongArray(2) }
            dayArr[0] += 1L
            dayArr[1] += watchSec
        }.map {
            DailyPlaybackStatsRollup(
                decisions =
                    decisions.entries.map { (key, vals) ->
                        DecisionRollupBucket(key.first, key.second, vals[0], vals[1], vals[2], vals[3])
                    },
                dailyBuckets =
                    daily.entries.map { (key, vals) ->
                        DailyUserRollupBucket(key.first, key.second, vals[0], vals[1])
                    },
            )
        }
    }

    /** Platform, client, and library breakdowns across the stats window. */
    suspend fun aggregateDailyDimensionStats(
        serverId: String? = null,
        userIds: Set<String>? = null,
        fromMs: Long? = null,
        toMs: Long? = null,
        includeLibraries: Boolean = false,
        includeClients: Boolean = false,
    ): Either<MiruError.PersistenceError, DailyDimensionStatsRollup> {
        val platforms = HashMap<String, LongArray>()
        val clients = HashMap<String, LongArray>()
        val libraries = HashMap<Pair<String, String?>, LongArray>()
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
        }.map {
            DailyDimensionStatsRollup(
                platforms = platforms.mapValues { (_, v) -> DimensionCountDuration(v[0], v[1]) },
                clients = clients.mapValues { (_, v) -> DimensionCountDuration(v[0], v[1]) },
                libraries = libraries.mapValues { (_, v) -> DimensionCountDuration(v[0], v[1]) },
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
                val isMovie = row.mediaType.equals("movie", ignoreCase = true)
                val bucketKey = if (isMovie) "movie:${normalizeMovieKey(row.title, row.year)}" else "other:${row.ratingKey}"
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
                    RewatchedMediaRollupCandidate(
                        ratingKey = bucket.ratingKey,
                        mediaType = bucket.mediaType,
                        title = bucket.title,
                        grandparentTitle = bucket.grandparentTitle,
                        playCount = totalPlays,
                        watchDurationSec = totalWatchSec,
                        thumbPath = bucket.thumbPath,
                        serverId = bucket.serverId,
                        completedPlayCount = totalCompletedE,
                        rewatchCount = totalRewatches,
                        uniqueRewatchers = if (isPersonal) null else uniqueRewatchers,
                    )
                }.sortedWith(rewatchedCandidateComparator(metric))
                .take(safeLimit)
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
}

private const val RAW_SECONDS_PER_HOUR = 3_600.0

private class RawMovieRollupBucket(
    var ratingKey: String,
    var title: String,
    var year: Int?,
    var serverId: String,
) {
    var thumbPath: String? = null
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
                TopMediaRollupCandidate(
                    ratingKey = bucket.ratingKey,
                    title = bucket.title,
                    playCount = bucket.playCount,
                    watchDurationSec = bucket.watchDurationSec,
                    thumbPath = bucket.thumbPath,
                    serverId = bucket.serverId,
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
            RawRankedTopMedia(
                candidate =
                    TopMediaRollupCandidate(
                        ratingKey = bucket.ratingKey,
                        title = bucket.title,
                        playCount = bucket.playCount,
                        watchDurationSec = bucket.watchDurationSec,
                        thumbPath = bucket.thumbPath,
                        serverId = bucket.serverId,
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

@Suppress("TooManyFunctions")
class ExposedPlaybackHistoryRepository(
    private val database: Database,
    private val readDatabase: Database = database,
) : PlaybackHistoryRepository {
    constructor(handle: DatabaseHandle) : this(
        database = handle.database,
        readDatabase = handle.readDatabase,
    )

    override suspend fun insert(record: PlaybackHistoryRecord): Either<MiruError.PersistenceError, PlaybackHistoryRecord> =
        database.exposedQuery("playback_history_insert") {
            PlaybackHistoryTable.insert { populateInsert(it, record) }
            applyRollupInsertForRecords(listOf(record))
            record
        }

    override suspend fun hasUserSeenDevice(
        userId: String,
        playerMachineId: String,
    ): Either<MiruError.PersistenceError, Boolean> {
        val trimmedMachineId = playerMachineId.trim()
        if (trimmedMachineId.isEmpty()) return Either.Right(false)
        return readDatabase.exposedReadQuery("playback_history_has_user_seen_device") {
            PlaybackHistoryTable
                .select(PlaybackHistoryTable.id)
                .where {
                    (PlaybackHistoryTable.userId eq userId) and
                        (PlaybackHistoryTable.playerMachineId eq trimmedMachineId)
                }.limit(1)
                .any()
        }
    }

    override suspend fun insertIfAbsentByImportKey(record: PlaybackHistoryRecord): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("playback_history_insert_if_absent") {
            val inserted = PlaybackHistoryTable.insertIgnore { populateInsert(it, record) }.insertedCount > 0
            if (inserted) {
                applyRollupInsertForRecords(listOf(record))
            }
            inserted
        }

    override suspend fun insertBatchIfAbsentByImportKey(
        records: List<PlaybackHistoryRecord>,
    ): Either<MiruError.PersistenceError, Int> {
        if (records.isEmpty()) {
            return Either.Right(0)
        }
        return database.exposedQuery("playback_history_insert_batch_if_absent") {
            val insertedRecords = ArrayList<PlaybackHistoryRecord>(records.size)
            for (record in records) {
                if (PlaybackHistoryTable.insertIgnore { populateInsert(it, record) }.insertedCount > 0) {
                    insertedRecords += record
                }
            }
            if (insertedRecords.isNotEmpty()) {
                applyRollupInsertForRecords(insertedRecords)
            }
            insertedRecords.size
        }
    }

    override suspend fun findExistingImportKeys(keys: Set<String>): Either<MiruError.PersistenceError, Set<String>> {
        if (keys.isEmpty()) {
            return Either.Right(emptySet())
        }
        return readDatabase.exposedReadQuery("playback_history_find_existing_import_keys") {
            val existing = linkedSetOf<String>()
            for (chunk in keys.chunked(IMPORT_KEY_QUERY_CHUNK_SIZE)) {
                PlaybackHistoryTable
                    .select(PlaybackHistoryTable.externalImportKey)
                    .where { PlaybackHistoryTable.externalImportKey inList chunk }
                    .forEach { row ->
                        row[PlaybackHistoryTable.externalImportKey]?.let { existing.add(it) }
                    }
            }
            existing
        }
    }

    override suspend fun findById(id: String): Either<MiruError.PersistenceError, PlaybackHistoryRecord?> =
        readDatabase.exposedReadQuery("playback_history_find_by_id") {
            PlaybackHistoryTable
                .selectAll()
                .where { PlaybackHistoryTable.id eq id }
                .singleOrNull()
                ?.toPlaybackHistoryRecord()
        }

    override suspend fun findLatestMergeCandidate(
        serverId: String,
        userId: String,
        ratingKey: String,
        minStoppedAtMs: Long,
        playerMachineId: String?,
    ): Either<MiruError.PersistenceError, PlaybackHistoryRecord?> =
        readDatabase.exposedReadQuery("playback_history_find_merge_candidate") {
            val baseCondition =
                (PlaybackHistoryTable.serverId eq serverId) and
                    (PlaybackHistoryTable.userId eq userId) and
                    (PlaybackHistoryTable.ratingKey eq ratingKey) and
                    (PlaybackHistoryTable.stoppedAtMs greaterEq minStoppedAtMs)
            val condition =
                if (playerMachineId != null) {
                    baseCondition and (PlaybackHistoryTable.playerMachineId eq playerMachineId)
                } else {
                    baseCondition
                }
            PlaybackHistoryTable
                .selectAll()
                .where { condition }
                .orderBy(PlaybackHistoryTable.stoppedAtMs to SortOrder.DESC, PlaybackHistoryTable.id to SortOrder.ASC)
                .limit(1)
                .singleOrNull()
                ?.toPlaybackHistoryRecord()
        }

    override val claimsActiveSessionOnFinalize: Boolean
        get() = true

    override suspend fun finalizeActiveSession(
        request: SessionFinalizationRequest,
        historyIdGenerator: () -> String,
    ): Either<MiruError.PersistenceError, SessionFinalizationOutcome> =
        database.exposedQuery("active_session_finalize") {
            val record = request.session
            val key = record.key
            val deleted =
                ActiveSessionsTable.deleteWhere {
                    (ActiveSessionsTable.serverId eq key.serverId) and
                        (ActiveSessionsTable.sessionKey eq key.sessionKey) and
                        (ActiveSessionsTable.ratingKey eq key.ratingKey)
                }
            if (deleted == 0) {
                return@exposedQuery SessionFinalizationOutcome.AlreadyFinalized
            }

            if (request.resumeMergeWindowSeconds > 0) {
                val minStoppedAtMs = record.startedAtMs - request.resumeMergeWindowSeconds * MILLIS_PER_SECOND
                val playerMachineId = record.player.playerMachineId
                val playerCond =
                    if (playerMachineId != null) {
                        PlaybackHistoryTable.playerMachineId eq playerMachineId
                    } else {
                        PlaybackHistoryTable.playerMachineId.isNull()
                    }
                val candidate =
                    PlaybackHistoryTable
                        .selectAll()
                        .where {
                            (PlaybackHistoryTable.serverId eq key.serverId) and
                                (PlaybackHistoryTable.userId eq record.userId) and
                                (PlaybackHistoryTable.ratingKey eq key.ratingKey) and
                                (PlaybackHistoryTable.stoppedAtMs greaterEq minStoppedAtMs) and
                                (PlaybackHistoryTable.stoppedAtMs lessEq record.startedAtMs) and
                                playerCond
                        }.orderBy(PlaybackHistoryTable.stoppedAtMs to SortOrder.DESC, PlaybackHistoryTable.id to SortOrder.ASC)
                        .limit(1)
                        .singleOrNull()
                        ?.toPlaybackHistoryRecord()

                if (candidate != null) {
                    val (merged, wasPreviouslyWatched) = mergeHistoryCandidate(candidate, request)
                    PlaybackHistoryTable.update({ PlaybackHistoryTable.id eq merged.id }) {
                        populateMergeUpdate(it, merged, updateStartedAt = false)
                    }
                    applyRollupMerge(previous = candidate, merged = merged)
                    return@exposedQuery SessionFinalizationOutcome.Merged(merged, wasPreviouslyWatched)
                }
            }

            if (request.watchedDurationSec < request.minPlayDurationSeconds) {
                return@exposedQuery SessionFinalizationOutcome.BelowMinDuration
            }

            val historyRecord = buildFinalizedHistoryRecord(request, historyIdGenerator())
            val insertedCount = PlaybackHistoryTable.insertIgnore { populateInsert(it, historyRecord) }.insertedCount
            if (insertedCount == 0) {
                SessionFinalizationOutcome.AlreadyFinalized
            } else {
                applyRollupInsertForRecords(listOf(historyRecord))
                SessionFinalizationOutcome.Inserted(historyRecord)
            }
        }

    override suspend fun updateMergedSession(record: PlaybackHistoryRecord): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("playback_history_update_merged") {
            val previous =
                PlaybackHistoryTable
                    .selectAll()
                    .where { PlaybackHistoryTable.id eq record.id }
                    .singleOrNull()
                    ?.toPlaybackHistoryRecord()
                    ?: return@exposedQuery false
            val updated =
                PlaybackHistoryTable.update({ PlaybackHistoryTable.id eq record.id }) {
                    populateMergeUpdate(it, record, updateStartedAt = true)
                } > 0
            if (updated) {
                applyRollupMerge(previous = previous, merged = record)
            }
            updated
        }

    override suspend fun query(filter: HistoryFilter): Either<MiruError.PersistenceError, HistoryPage> {
        val safeLimit = filter.limit.coerceAtLeast(0)
        val safeOffset = filter.offset.coerceAtLeast(0)
        val hasEmptySet =
            listOfNotNull(filter.userIds, filter.ratingKeys, filter.librarySectionKeys, filter.mediaTypes)
                .any { it.isEmpty() }
        if (hasEmptySet) {
            return Either.Right(HistoryPage(emptyList(), 0L, safeLimit, safeOffset))
        }

        return readDatabase.exposedReadQuery("playback_history_query") {
            val condition = buildFilterCondition(filter)
            val sortOrder =
                when (filter.sortDir) {
                    HistorySortDirection.ASC -> SortOrder.ASC
                    HistorySortDirection.DESC -> SortOrder.DESC
                }
            val sortExpressions: List<Expression<*>> =
                when (filter.sortBy) {
                    HistorySortField.STOPPED_AT -> listOf(PlaybackHistoryTable.stoppedAtMs)
                    HistorySortField.STARTED_AT -> listOf(PlaybackHistoryTable.startedAtMs)
                    HistorySortField.WATCHED_DURATION -> listOf(PlaybackHistoryTable.watchedDurationSec)
                    HistorySortField.COMPLETION_PERCENT -> listOf(PlaybackHistoryTable.completionPercent)
                    HistorySortField.TITLE -> displayTitleSortExpressions()
                }

            val totalCount =
                PlaybackHistoryTable
                    .selectAll()
                    .where { condition }
                    .count()

            val items =
                if (safeLimit == 0) {
                    emptyList()
                } else {
                    val matching = PlaybackHistoryTable.selectAll().where { condition }
                    sortExpressions
                        .fold(matching) { query, expression -> query.orderBy(expression to sortOrder) }
                        // Plays that tie, e.g. rewatches or 100% completions, are listed newest first. Repeating the
                        // stopped_at_ms key would keep SQLite from reading the default page in index order.
                        .let { sorted ->
                            if (filter.sortBy == HistorySortField.STOPPED_AT) {
                                sorted
                            } else {
                                sorted.orderBy(PlaybackHistoryTable.stoppedAtMs to SortOrder.DESC)
                            }
                        }.orderBy(PlaybackHistoryTable.id to SortOrder.ASC)
                        .limit(safeLimit)
                        .offset(safeOffset.toLong())
                        .map { it.toPlaybackHistoryRecord() }
                }

            HistoryPage(
                items = items,
                totalCount = totalCount,
                limit = safeLimit,
                offset = safeOffset,
            )
        }
    }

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
            PlaybackHistoryTable
                .select(
                    PlaybackHistoryTable.serverId,
                    PlaybackHistoryTable.userId,
                    PlaybackHistoryTable.mediaType,
                    PlaybackHistoryTable.ratingKey,
                    PlaybackHistoryTable.title,
                    PlaybackHistoryTable.parentTitle,
                    PlaybackHistoryTable.grandparentTitle,
                    PlaybackHistoryTable.thumbPath,
                    PlaybackHistoryTable.librarySectionKey,
                    PlaybackHistoryTable.watchedDurationSec,
                    PlaybackHistoryTable.streamDecision,
                    PlaybackHistoryTable.hwTranscode,
                    PlaybackHistoryTable.playerPlatform,
                    PlaybackHistoryTable.playerProduct,
                    PlaybackHistoryTable.stoppedAtMs,
                    PlaybackHistoryTable.completionPercent,
                    PlaybackHistoryTable.isWatched,
                    PlaybackHistoryTable.videoDecision,
                    PlaybackHistoryTable.audioDecision,
                    PlaybackHistoryTable.videoCodec,
                    PlaybackHistoryTable.audioCodec,
                    PlaybackHistoryTable.videoResolution,
                    PlaybackHistoryTable.playerName,
                    PlaybackHistoryTable.startedAtMs,
                    PlaybackHistoryTable.transcodeVideoCodec,
                    PlaybackHistoryTable.transcodeAudioCodec,
                    PlaybackHistoryTable.container,
                    PlaybackHistoryTable.transcodeContainer,
                    PlaybackHistoryTable.subtitleDecision,
                    PlaybackHistoryTable.durationMs,
                    PlaybackHistoryTable.year,
                ).where { condition }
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
                .select(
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
                ).where { condition }
                .orderBy(PlaybackHistoryTable.stoppedAtMs to SortOrder.ASC, PlaybackHistoryTable.id to SortOrder.ASC)
                .fetchSize(STATS_STREAM_FETCH_SIZE)
                .forEach { row -> onRow(row.toOverviewStatsRow()) }
        }
    }

    override suspend fun forEachMediaPlay(
        serverId: String,
        mediaTypes: Set<String>,
        fromMs: Long,
        userIds: Set<String>?,
        onRow: (MediaPlayRow) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> {
        if (mediaTypes.isEmpty() || (userIds != null && userIds.isEmpty())) {
            return Either.Right(Unit)
        }

        return readDatabase.exposedReadQuery("playback_history_stream_media_plays") {
            val condition =
                buildStatsCondition(serverId, userIds, fromMs, null) and (PlaybackHistoryTable.mediaType inList mediaTypes)
            streamMediaPlays(condition, onRow)
        }
    }

    override suspend fun forEachWatchTimePlay(
        serverId: String,
        userId: String?,
        itemRatingKey: String?,
        grandparentTitle: String?,
        mediaTypes: Set<String>?,
        onRow: (MediaPlayRow) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> {
        if (mediaTypes != null && mediaTypes.isEmpty()) {
            return Either.Right(Unit)
        }
        return readDatabase.exposedReadQuery("playback_history_stream_watch_time_plays") {
            var baseCondition: Op<Boolean> = PlaybackHistoryTable.serverId eq serverId
            userId?.let { baseCondition = baseCondition and (PlaybackHistoryTable.userId eq it) }
            mediaTypes?.let { baseCondition = baseCondition and (PlaybackHistoryTable.mediaType inList it) }

            if (itemRatingKey == null) {
                // User/server watch-time stats need neither the library cache join nor sorting.
                streamPlainMediaPlays(baseCondition, onRow)
            } else {
                val childRatingKeys =
                    MediaItemsCacheTable
                        .select(MediaItemsCacheTable.ratingKey)
                        .where {
                            (MediaItemsCacheTable.serverId eq serverId) and
                                (MediaItemsCacheTable.grandparentRatingKey eq itemRatingKey)
                        }.map { it[MediaItemsCacheTable.ratingKey] }
                val targetRatingKeys = LinkedHashSet<String>(childRatingKeys.size + 1)
                targetRatingKeys.add(itemRatingKey)
                targetRatingKeys.addAll(childRatingKeys)

                val seenIds = if (grandparentTitle != null) HashSet<String>() else null
                for (chunk in targetRatingKeys.chunked(WATCH_TIME_KEY_CHUNK_SIZE)) {
                    val keyCondition = baseCondition and (PlaybackHistoryTable.ratingKey inList chunk)
                    streamUnorderedJoinedMediaPlays(keyCondition, seenIds, onRow)
                }
                if (grandparentTitle != null) {
                    val titleCondition = baseCondition and (PlaybackHistoryTable.grandparentTitle eq grandparentTitle)
                    streamUnorderedJoinedMediaPlays(titleCondition, seenIds, onRow)
                }
            }
        }
    }

    /** Plays from `playback_history` alone without joining `media_items_cache` or sorting. */
    private fun streamPlainMediaPlays(
        condition: Op<Boolean>,
        onRow: (MediaPlayRow) -> Unit,
    ) {
        PlaybackHistoryTable
            .select(
                PlaybackHistoryTable.userId,
                PlaybackHistoryTable.mediaType,
                PlaybackHistoryTable.ratingKey,
                PlaybackHistoryTable.title,
                PlaybackHistoryTable.grandparentTitle,
                PlaybackHistoryTable.year,
                PlaybackHistoryTable.thumbPath,
                PlaybackHistoryTable.librarySectionKey,
                PlaybackHistoryTable.watchedDurationSec,
                PlaybackHistoryTable.startedAtMs,
                PlaybackHistoryTable.stoppedAtMs,
            ).where { condition }
            .fetchSize(STATS_STREAM_FETCH_SIZE)
            .forEach { row -> onRow(row.toMediaPlayRow()) }
    }

    /** Plays with their cached library item, without sorting, deduplicating by play id when [seenIds] is provided. */
    private fun streamUnorderedJoinedMediaPlays(
        condition: Op<Boolean>,
        seenIds: MutableSet<String>?,
        onRow: (MediaPlayRow) -> Unit,
    ) {
        PlaybackHistoryTable
            .join(
                otherTable = MediaItemsCacheTable,
                joinType = JoinType.LEFT,
                additionalConstraint = {
                    (MediaItemsCacheTable.serverId eq PlaybackHistoryTable.serverId) and
                        (MediaItemsCacheTable.ratingKey eq PlaybackHistoryTable.ratingKey)
                },
            ).select(
                PlaybackHistoryTable.id,
                PlaybackHistoryTable.userId,
                PlaybackHistoryTable.mediaType,
                PlaybackHistoryTable.ratingKey,
                PlaybackHistoryTable.title,
                PlaybackHistoryTable.grandparentTitle,
                PlaybackHistoryTable.year,
                PlaybackHistoryTable.thumbPath,
                PlaybackHistoryTable.librarySectionKey,
                PlaybackHistoryTable.watchedDurationSec,
                PlaybackHistoryTable.startedAtMs,
                PlaybackHistoryTable.stoppedAtMs,
                MediaItemsCacheTable.sectionKey,
                MediaItemsCacheTable.grandparentRatingKey,
            ).where { condition }
            .fetchSize(STATS_STREAM_FETCH_SIZE)
            .forEach { row ->
                if (seenIds == null || seenIds.add(row[PlaybackHistoryTable.id])) {
                    onRow(row.toMediaPlayRow())
                }
            }
    }

    /** Plays with their cached library item, oldest first. */
    private fun streamMediaPlays(
        condition: Op<Boolean>,
        onRow: (MediaPlayRow) -> Unit,
    ) {
        PlaybackHistoryTable
            .join(
                otherTable = MediaItemsCacheTable,
                joinType = JoinType.LEFT,
                additionalConstraint = {
                    (MediaItemsCacheTable.serverId eq PlaybackHistoryTable.serverId) and
                        (MediaItemsCacheTable.ratingKey eq PlaybackHistoryTable.ratingKey)
                },
            ).select(
                PlaybackHistoryTable.userId,
                PlaybackHistoryTable.mediaType,
                PlaybackHistoryTable.ratingKey,
                PlaybackHistoryTable.title,
                PlaybackHistoryTable.grandparentTitle,
                PlaybackHistoryTable.year,
                PlaybackHistoryTable.thumbPath,
                PlaybackHistoryTable.librarySectionKey,
                PlaybackHistoryTable.watchedDurationSec,
                PlaybackHistoryTable.startedAtMs,
                PlaybackHistoryTable.stoppedAtMs,
                MediaItemsCacheTable.sectionKey,
                MediaItemsCacheTable.grandparentRatingKey,
            ).where { condition }
            .orderBy(PlaybackHistoryTable.startedAtMs to SortOrder.ASC, PlaybackHistoryTable.id to SortOrder.ASC)
            .fetchSize(STATS_STREAM_FETCH_SIZE)
            .forEach { row -> onRow(row.toMediaPlayRow()) }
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
                .select(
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
            val plays = PlaybackHistoryTable.id.count()
            val watchedSec = PlaybackHistoryTable.watchedDurationSec.castTo(LongColumnType()).sum()
            PlaybackHistoryTable
                .select(utcHour, plays, watchedSec)
                .where { buildStatsCondition(serverId, userIds, fromMs, toMs) }
                .groupBy(utcHour)
                .map { row -> HourlyPlayBucket(row[utcHour], playCount = row[plays], watchDurationSec = row[watchedSec] ?: 0L) }
        }
    }

    override suspend fun reconcileStatsRollupsIfNeeded(
        nowMs: Long,
    ): Either<MiruError.PersistenceError, Boolean> =
        database.exposedQuery("playback_history_reconcile_stats_rollups") {
            reconcileStatsRollupsInTransaction(nowMs)
        }

    override suspend fun aggregateDailyPlaybackStats(
        serverId: String?,
        userIds: Set<String>?,
        fromMs: Long?,
        toMs: Long?,
        includePerDayUsers: Boolean,
    ): Either<MiruError.PersistenceError, DailyPlaybackStatsRollup> {
        if (userIds != null && userIds.isEmpty()) {
            return Either.Right(DailyPlaybackStatsRollup.EMPTY)
        }
        return readDatabase.exposedReadQuery("playback_history_aggregate_daily_playback_stats") {
            queryDailyPlaybackRollup(
                tx = this,
                scope = StatsQueryScope(serverId = serverId, userIds = userIds, fromMs = fromMs, toMs = toMs),
                includePerDayUsers = includePerDayUsers,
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
                .select(
                    PlaybackHistoryTable.serverId,
                    PlaybackHistoryTable.userId,
                    PlaybackHistoryTable.mediaType,
                    PlaybackHistoryTable.ratingKey,
                    PlaybackHistoryTable.title,
                    PlaybackHistoryTable.grandparentTitle,
                    PlaybackHistoryTable.thumbPath,
                    PlaybackHistoryTable.watchedDurationSec,
                    PlaybackHistoryTable.stoppedAtMs,
                ).where { condition }
                .orderBy(PlaybackHistoryTable.stoppedAtMs to SortOrder.ASC, PlaybackHistoryTable.id to SortOrder.ASC)
                .fetchSize(STATS_STREAM_FETCH_SIZE)
                .forEach { row ->
                    onRow(
                        DailyMediaPlayRow(
                            userId = row[PlaybackHistoryTable.userId],
                            mediaType = row[PlaybackHistoryTable.mediaType],
                            ratingKey = row[PlaybackHistoryTable.ratingKey],
                            title = row[PlaybackHistoryTable.title],
                            grandparentTitle = row[PlaybackHistoryTable.grandparentTitle],
                            thumbPath = row[PlaybackHistoryTable.thumbPath],
                            watchedDurationSec = row[PlaybackHistoryTable.watchedDurationSec],
                            stoppedAtMs = row[PlaybackHistoryTable.stoppedAtMs],
                            serverId = row[PlaybackHistoryTable.serverId],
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
                )
            val plays = PlaybackHistoryTable.id.count()
            val watchedSec = PlaybackHistoryTable.watchedDurationSec.castTo(LongColumnType()).sum()
            PlaybackHistoryTable
                .select(groupedBy + plays + watchedSec)
                .where { buildStatsCondition(serverId, userIds, fromMs, toMs) }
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
    }

    /** Titles as the UI lists them: episodes under their show, in season and episode order. */
    private fun displayTitleSortExpressions(): List<Expression<*>> {
        val isEpisodeOfShow = (PlaybackHistoryTable.mediaType eq "episode") and PlaybackHistoryTable.grandparentTitle.isNotNull()
        return listOf(
            Case()
                .When(isEpisodeOfShow, PlaybackHistoryTable.grandparentTitle.lowerCase())
                .Else(PlaybackHistoryTable.title.lowerCase()),
            // Coalesced because SQLite and PostgreSQL order NULLs differently
            Coalesce(PlaybackHistoryTable.parentIndex, intLiteral(0)),
            Coalesce(PlaybackHistoryTable.mediaIndex, intLiteral(0)),
            PlaybackHistoryTable.title.lowerCase(),
        )
    }

    private fun buildStatsCondition(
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

    override suspend fun summarizeByUser(
        userIds: Set<String>?,
    ): Either<MiruError.PersistenceError, Map<String, UserPlaybackSummary>> {
        if (userIds != null && userIds.isEmpty()) {
            return Either.Right(emptyMap())
        }
        return readDatabase.exposedReadQuery("playback_history_summarize_by_user") {
            val playCountExpr = PlaybackHistoryTable.id.count()
            val watchDurationExpr = PlaybackHistoryTable.watchedDurationSec.castTo(LongColumnType()).sum()
            val query =
                PlaybackHistoryTable
                    .select(PlaybackHistoryTable.userId, playCountExpr, watchDurationExpr)
                    .let { base ->
                        if (userIds != null) {
                            base.where { PlaybackHistoryTable.userId inList userIds }
                        } else {
                            base
                        }
                    }.groupBy(PlaybackHistoryTable.userId)

            val summaries = linkedMapOf<String, UserPlaybackSummary>()
            for (row in query) {
                val uid = row[PlaybackHistoryTable.userId]
                summaries[uid] =
                    UserPlaybackSummary(
                        userId = uid,
                        totalPlays = row[playCountExpr],
                        totalWatchDurationSec = row[watchDurationExpr] ?: 0L,
                    )
            }
            summaries
        }
    }

    override suspend fun summarizeByRatingKey(
        ratingKey: String,
        allowedUserIds: Set<String>?,
        serverId: String?,
    ): Either<MiruError.PersistenceError, MediaPlaySummary> {
        if (ratingKey.isBlank()) {
            return Either.Right(MediaPlaySummary.EMPTY)
        }
        return summarizeMatching(
            operation = "playback_history_summarize_by_rating_key",
            allowedUserIds = allowedUserIds,
            serverId = serverId,
        ) {
            PlaybackHistoryTable.ratingKey eq ratingKey
        }
    }

    override suspend fun summarizeSeriesByTitle(
        seriesTitle: String,
        allowedUserIds: Set<String>?,
        serverId: String?,
    ): Either<MiruError.PersistenceError, MediaPlaySummary> {
        val trimmed = seriesTitle.trim()
        if (trimmed.isEmpty()) {
            return Either.Right(MediaPlaySummary.EMPTY)
        }
        return summarizeMatching(
            operation = "playback_history_summarize_series_by_title",
            allowedUserIds = allowedUserIds,
            serverId = serverId,
        ) {
            (PlaybackHistoryTable.mediaType eq "episode") and
                (PlaybackHistoryTable.grandparentTitle.lowerCase() eq trimmed.lowercase())
        }
    }

    override suspend fun findLatestByRatingKey(
        ratingKey: String,
        allowedUserIds: Set<String>?,
        serverId: String?,
    ): Either<MiruError.PersistenceError, PlaybackHistoryRecord?> {
        if (ratingKey.isBlank() || (allowedUserIds != null && allowedUserIds.isEmpty())) {
            return Either.Right(null)
        }
        return readDatabase.exposedReadQuery("playback_history_find_latest_by_rating_key") {
            var condition: Op<Boolean> = PlaybackHistoryTable.ratingKey eq ratingKey
            if (serverId != null) {
                condition = condition and (PlaybackHistoryTable.serverId eq serverId)
            }
            if (allowedUserIds != null) {
                condition = condition and (PlaybackHistoryTable.userId inList allowedUserIds)
            }
            PlaybackHistoryTable
                .selectAll()
                .where { condition }
                .orderBy(PlaybackHistoryTable.stoppedAtMs to SortOrder.DESC, PlaybackHistoryTable.id to SortOrder.ASC)
                .limit(1)
                .singleOrNull()
                ?.toPlaybackHistoryRecord()
        }
    }

    private suspend fun summarizeMatching(
        operation: String,
        allowedUserIds: Set<String>?,
        serverId: String? = null,
        predicate: () -> Op<Boolean>,
    ): Either<MiruError.PersistenceError, MediaPlaySummary> {
        if (allowedUserIds != null && allowedUserIds.isEmpty()) {
            return Either.Right(MediaPlaySummary.EMPTY)
        }
        return readDatabase.exposedReadQuery(operation) {
            var condition = predicate()
            if (serverId != null) {
                condition = condition and (PlaybackHistoryTable.serverId eq serverId)
            }
            if (allowedUserIds != null) {
                condition = condition and (PlaybackHistoryTable.userId inList allowedUserIds)
            }

            val uniqueUsers = hashSetOf<String>()
            var totalPlays = 0L
            var totalWatchDurationSec = 0L
            var completionSum = 0.0
            var directPlayCount = 0L
            var directStreamCount = 0L
            var transcodeCount = 0L
            var lastUserId: String? = null
            var lastWatchedAtMs: Long? = null

            PlaybackHistoryTable
                .select(
                    PlaybackHistoryTable.userId,
                    PlaybackHistoryTable.watchedDurationSec,
                    PlaybackHistoryTable.completionPercent,
                    PlaybackHistoryTable.streamDecision,
                    PlaybackHistoryTable.stoppedAtMs,
                ).where { condition }
                .orderBy(PlaybackHistoryTable.stoppedAtMs to SortOrder.DESC, PlaybackHistoryTable.id to SortOrder.ASC)
                .fetchSize(STATS_STREAM_FETCH_SIZE)
                .forEach { row ->
                    val uid = row[PlaybackHistoryTable.userId]
                    if (totalPlays == 0L) {
                        lastUserId = uid
                        lastWatchedAtMs = row[PlaybackHistoryTable.stoppedAtMs]
                    }
                    totalPlays++
                    uniqueUsers += uid
                    totalWatchDurationSec += row[PlaybackHistoryTable.watchedDurationSec].toLong()
                    completionSum += row[PlaybackHistoryTable.completionPercent]
                    when (row[PlaybackHistoryTable.streamDecision].lowercase()) {
                        "direct_play" -> directPlayCount++
                        "direct_stream" -> directStreamCount++
                        "transcode" -> transcodeCount++
                    }
                }

            if (totalPlays == 0L) {
                return@exposedReadQuery MediaPlaySummary.EMPTY
            }

            val linksByMediaUser =
                if (uniqueUsers.isEmpty()) {
                    emptyMap()
                } else {
                    AuthAccountMediaUsersTable
                        .select(AuthAccountMediaUsersTable.mediaUserId, AuthAccountMediaUsersTable.accountId)
                        .where { AuthAccountMediaUsersTable.mediaUserId inList uniqueUsers }
                        .associate { it[AuthAccountMediaUsersTable.mediaUserId] to it[AuthAccountMediaUsersTable.accountId] }
                }
            val deduplicatedUsersCount =
                uniqueUsers
                    .mapTo(hashSetOf()) { rawUserId -> linksByMediaUser[rawUserId] ?: rawUserId }
                    .size

            val resolvedLastUserId = lastUserId
            val lastWatchedUsername =
                resolvedLastUserId?.let { uid ->
                    UsersTable
                        .select(UsersTable.alias, UsersTable.displayName, UsersTable.username)
                        .where { UsersTable.id eq uid }
                        .singleOrNull()
                        ?.let { userRow ->
                            userRow[UsersTable.alias]?.takeIf { it.isNotBlank() }
                                ?: userRow[UsersTable.displayName]?.takeIf { it.isNotBlank() }
                                ?: userRow[UsersTable.username]
                        }
                }

            val avgCompletionPercent =
                ((completionSum / totalPlays) * COMPLETION_ROUNDING_SCALE).roundToLong() / COMPLETION_ROUNDING_SCALE

            MediaPlaySummary(
                totalPlays = totalPlays,
                uniqueUsers = deduplicatedUsersCount,
                lastWatchedAtMs = lastWatchedAtMs,
                lastWatchedUserId = resolvedLastUserId,
                lastWatchedUsername = lastWatchedUsername,
                avgCompletionPercent = avgCompletionPercent,
                directPlayCount = directPlayCount,
                directStreamCount = directStreamCount,
                transcodeCount = transcodeCount,
                totalWatchDurationSec = totalWatchDurationSec,
            )
        }
    }

    override suspend fun listRecentByUser(
        userId: String,
        limit: Int,
    ): Either<MiruError.PersistenceError, List<PlaybackHistoryRecord>> =
        readDatabase.exposedReadQuery("playback_history_list_recent_by_user") {
            val safeLimit = limit.coerceAtLeast(0)
            if (safeLimit == 0) {
                emptyList()
            } else {
                PlaybackHistoryTable
                    .selectAll()
                    .where { PlaybackHistoryTable.userId eq userId }
                    .orderBy(PlaybackHistoryTable.stoppedAtMs to SortOrder.DESC, PlaybackHistoryTable.id to SortOrder.ASC)
                    .limit(safeLimit)
                    .map { it.toPlaybackHistoryRecord() }
            }
        }

    override suspend fun listRecentByUsers(
        userIds: Set<String>,
        serverId: String?,
        limit: Int,
    ): Either<MiruError.PersistenceError, List<PlaybackHistoryRecord>> {
        val safeLimit = limit.coerceAtLeast(0)
        if (userIds.isEmpty() || safeLimit == 0) return Either.Right(emptyList())
        return readDatabase.exposedReadQuery("playback_history_list_recent_by_users") {
            val condition =
                if (userIds.size == 1) {
                    (PlaybackHistoryTable.userId eq userIds.single()).onServer(serverId)
                } else {
                    // An IN list cannot be read in idx_playback_history_user_stopped order, so the database would sort
                    // every play of every profile. The overall latest plays are among each profile's own latest ones.
                    val candidateIds =
                        userIds.flatMap { userId ->
                            PlaybackHistoryTable
                                .select(PlaybackHistoryTable.id)
                                .where { (PlaybackHistoryTable.userId eq userId).onServer(serverId) }
                                .orderBy(PlaybackHistoryTable.stoppedAtMs to SortOrder.DESC, PlaybackHistoryTable.id to SortOrder.ASC)
                                .limit(safeLimit)
                                .map { it[PlaybackHistoryTable.id] }
                        }
                    if (candidateIds.isEmpty()) return@exposedReadQuery emptyList()
                    PlaybackHistoryTable.id inList candidateIds
                }
            // Ordered by the database, not merged here, so ties fall in its collation as they always have
            PlaybackHistoryTable
                .selectAll()
                .where { condition }
                .orderBy(PlaybackHistoryTable.stoppedAtMs to SortOrder.DESC, PlaybackHistoryTable.id to SortOrder.ASC)
                .limit(safeLimit)
                .map { it.toPlaybackHistoryRecord() }
        }
    }

    override suspend fun summarizeUserPlaybackBreakdown(
        userIds: Set<String>,
        serverId: String?,
    ): Either<MiruError.PersistenceError, List<UserPlaybackBreakdownRow>> {
        if (userIds.isEmpty()) return Either.Right(emptyList())
        return readDatabase.exposedReadQuery("playback_history_summarize_user_breakdown") {
            val playCountExpr = PlaybackHistoryTable.id.count()
            val watchDurationExpr = PlaybackHistoryTable.watchedDurationSec.castTo(LongColumnType()).sum()
            val condition = (PlaybackHistoryTable.userId inList userIds).onServer(serverId)
            // Grouped by the stored values only: the caller folds blanks, Unknown, platform aliases, and decision
            // casing, because SQL's LOWER() and TRIM() do not match Kotlin's lowercase() and isBlank() on every engine
            PlaybackHistoryTable
                .select(
                    PlaybackHistoryTable.playerProduct,
                    PlaybackHistoryTable.playerName,
                    PlaybackHistoryTable.playerPlatform,
                    PlaybackHistoryTable.streamDecision,
                    PlaybackHistoryTable.hwTranscode,
                    PlaybackHistoryTable.librarySectionKey,
                    playCountExpr,
                    watchDurationExpr,
                ).where { condition }
                .groupBy(
                    PlaybackHistoryTable.playerProduct,
                    PlaybackHistoryTable.playerName,
                    PlaybackHistoryTable.playerPlatform,
                    PlaybackHistoryTable.streamDecision,
                    PlaybackHistoryTable.hwTranscode,
                    PlaybackHistoryTable.librarySectionKey,
                ).map { row ->
                    val product = row[PlaybackHistoryTable.playerProduct]
                    val playerName = row[PlaybackHistoryTable.playerName]
                    UserPlaybackBreakdownRow(
                        clientName = product ?: playerName,
                        playerPlatform = row[PlaybackHistoryTable.playerPlatform],
                        streamDecision = row[PlaybackHistoryTable.streamDecision],
                        hwTranscode = row[PlaybackHistoryTable.hwTranscode],
                        librarySectionKey = row[PlaybackHistoryTable.librarySectionKey],
                        playCount = row[playCountExpr],
                        watchDurationSec = row[watchDurationExpr] ?: 0L,
                        playerProduct = product,
                        playerName = playerName,
                    )
                }
        }
    }

    private fun Op<Boolean>.onServer(serverId: String?): Op<Boolean> =
        if (serverId != null) this and (PlaybackHistoryTable.serverId eq serverId) else this

    private fun buildFilterCondition(filter: HistoryFilter): Op<Boolean> {
        val predicates = mutableListOf<Op<Boolean>>()
        filter.serverId?.let { predicates += PlaybackHistoryTable.serverId eq it }
        filter.userId?.let { predicates += PlaybackHistoryTable.userId eq it }
        filter.userIds?.takeIf { it.isNotEmpty() }?.let { predicates += PlaybackHistoryTable.userId inList it }
        filter.mediaType?.let { predicates += PlaybackHistoryTable.mediaType eq it }
        filter.librarySectionKey?.let { predicates += PlaybackHistoryTable.librarySectionKey eq it }
        filter.streamDecision?.let { predicates += PlaybackHistoryTable.streamDecision eq it }
        filter.fromMs?.let { predicates += PlaybackHistoryTable.stoppedAtMs greaterEq it }
        filter.toMs?.let { predicates += PlaybackHistoryTable.stoppedAtMs lessEq it }
        filter.ratingKeys?.let { predicates += PlaybackHistoryTable.ratingKey inList it }
        filter.librarySectionKeys?.let { predicates += PlaybackHistoryTable.librarySectionKey inList it }
        filter.mediaTypes?.let { predicates += PlaybackHistoryTable.mediaType inList it }
        filter.startedFromMs?.let { predicates += PlaybackHistoryTable.startedAtMs greaterEq it }
        filter.startedBeforeMs?.let { predicates += PlaybackHistoryTable.startedAtMs less it }
        filter.q?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
            val pattern = LikePattern("%${escapeLikePattern(raw.lowercase())}%", escapeChar = '\\')
            predicates +=
                (PlaybackHistoryTable.title.lowerCase() like pattern) or
                (PlaybackHistoryTable.parentTitle.lowerCase() like pattern) or
                (PlaybackHistoryTable.grandparentTitle.lowerCase() like pattern)
        }

        return if (predicates.isEmpty()) {
            Op.TRUE
        } else {
            predicates.reduce { acc, next -> acc and next }
        }
    }

    private fun populateInsert(
        stmt: UpdateBuilder<*>,
        record: PlaybackHistoryRecord,
    ) {
        stmt[PlaybackHistoryTable.id] = record.id
        stmt[PlaybackHistoryTable.serverId] = record.serverId
        stmt[PlaybackHistoryTable.userId] = record.userId
        stmt[PlaybackHistoryTable.externalImportKey] = record.externalImportKey
        stmt[PlaybackHistoryTable.liveSessionKey] = record.liveSessionKey
        stmt[PlaybackHistoryTable.ratingKey] = record.media.ratingKey
        stmt[PlaybackHistoryTable.mediaType] = record.media.mediaType
        stmt[PlaybackHistoryTable.title] = record.media.title
        stmt[PlaybackHistoryTable.parentTitle] = record.media.parentTitle
        stmt[PlaybackHistoryTable.grandparentTitle] = record.media.grandparentTitle
        stmt[PlaybackHistoryTable.parentIndex] = record.media.parentIndex
        stmt[PlaybackHistoryTable.mediaIndex] = record.media.mediaIndex
        stmt[PlaybackHistoryTable.year] = record.media.year
        stmt[PlaybackHistoryTable.thumbPath] = record.media.thumbPath
        stmt[PlaybackHistoryTable.librarySectionKey] = record.media.librarySectionKey
        stmt[PlaybackHistoryTable.durationMs] = record.media.durationMs
        stmt[PlaybackHistoryTable.viewOffsetMs] = record.viewOffsetMs
        stmt[PlaybackHistoryTable.watchedDurationSec] = record.watchedDurationSec
        stmt[PlaybackHistoryTable.pausedDurationSec] = record.pausedDurationSec
        stmt[PlaybackHistoryTable.completionPercent] = record.completionPercent
        stmt[PlaybackHistoryTable.isWatched] = record.isWatched
        stmt[PlaybackHistoryTable.streamDecision] = record.streamTech.streamDecision
        stmt[PlaybackHistoryTable.videoDecision] = record.streamTech.videoDecision
        stmt[PlaybackHistoryTable.audioDecision] = record.streamTech.audioDecision
        stmt[PlaybackHistoryTable.hwTranscode] = record.streamTech.hwTranscode
        stmt[PlaybackHistoryTable.videoCodec] = record.streamTech.videoCodec
        stmt[PlaybackHistoryTable.audioCodec] = record.streamTech.audioCodec
        stmt[PlaybackHistoryTable.videoResolution] = record.streamTech.videoResolution
        stmt[PlaybackHistoryTable.bandwidthKbps] = record.streamTech.bandwidthKbps
        stmt[PlaybackHistoryTable.transcodeVideoCodec] = record.streamTech.transcodeVideoCodec
        stmt[PlaybackHistoryTable.transcodeAudioCodec] = record.streamTech.transcodeAudioCodec
        stmt[PlaybackHistoryTable.container] = record.streamTech.container
        stmt[PlaybackHistoryTable.transcodeContainer] = record.streamTech.transcodeContainer
        stmt[PlaybackHistoryTable.subtitleDecision] = record.streamTech.subtitleDecision
        stmt[PlaybackHistoryTable.playerName] = record.player.playerName
        stmt[PlaybackHistoryTable.playerPlatform] = record.player.playerPlatform
        stmt[PlaybackHistoryTable.playerProduct] = record.player.playerProduct
        stmt[PlaybackHistoryTable.playerMachineId] = record.player.playerMachineId
        stmt[PlaybackHistoryTable.ipAddress] = record.player.ipAddress
        stmt[PlaybackHistoryTable.location] = record.player.location
        stmt[PlaybackHistoryTable.startedAtMs] = record.startedAtMs
        stmt[PlaybackHistoryTable.stoppedAtMs] = record.stoppedAtMs
    }
}

private fun populateMergeUpdate(
    stmt: UpdateBuilder<*>,
    record: PlaybackHistoryRecord,
    updateStartedAt: Boolean,
) {
    stmt[PlaybackHistoryTable.viewOffsetMs] = record.viewOffsetMs
    stmt[PlaybackHistoryTable.watchedDurationSec] = record.watchedDurationSec
    stmt[PlaybackHistoryTable.pausedDurationSec] = record.pausedDurationSec
    stmt[PlaybackHistoryTable.completionPercent] = record.completionPercent
    stmt[PlaybackHistoryTable.isWatched] = record.isWatched
    stmt[PlaybackHistoryTable.streamDecision] = record.streamTech.streamDecision
    stmt[PlaybackHistoryTable.videoDecision] = record.streamTech.videoDecision
    stmt[PlaybackHistoryTable.audioDecision] = record.streamTech.audioDecision
    stmt[PlaybackHistoryTable.hwTranscode] = record.streamTech.hwTranscode
    stmt[PlaybackHistoryTable.videoCodec] = record.streamTech.videoCodec
    stmt[PlaybackHistoryTable.audioCodec] = record.streamTech.audioCodec
    stmt[PlaybackHistoryTable.videoResolution] = record.streamTech.videoResolution
    stmt[PlaybackHistoryTable.bandwidthKbps] = record.streamTech.bandwidthKbps
    stmt[PlaybackHistoryTable.transcodeVideoCodec] = record.streamTech.transcodeVideoCodec
    stmt[PlaybackHistoryTable.transcodeAudioCodec] = record.streamTech.transcodeAudioCodec
    stmt[PlaybackHistoryTable.container] = record.streamTech.container
    stmt[PlaybackHistoryTable.transcodeContainer] = record.streamTech.transcodeContainer
    stmt[PlaybackHistoryTable.subtitleDecision] = record.streamTech.subtitleDecision
    stmt[PlaybackHistoryTable.playerName] = record.player.playerName
    stmt[PlaybackHistoryTable.playerPlatform] = record.player.playerPlatform
    stmt[PlaybackHistoryTable.playerProduct] = record.player.playerProduct
    stmt[PlaybackHistoryTable.playerMachineId] = record.player.playerMachineId
    stmt[PlaybackHistoryTable.ipAddress] = record.player.ipAddress
    stmt[PlaybackHistoryTable.location] = record.player.location
    if (updateStartedAt) {
        stmt[PlaybackHistoryTable.startedAtMs] = record.startedAtMs
    }
    stmt[PlaybackHistoryTable.stoppedAtMs] = record.stoppedAtMs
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
