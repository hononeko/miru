package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.domain.EffectiveStreamDecision
import app.hononeko.miru.domain.MediaPlaybackSemantics
import app.hononeko.miru.domain.TenantScope
import app.hononeko.miru.domain.classifyStreamDecision
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.PreparedQuery
import app.hononeko.miru.persistence.SqlDialectOps
import app.hononeko.miru.persistence.SqlWhereBuilder
import app.hononeko.miru.persistence.buildSql
import app.hononeko.miru.persistence.buildWhere
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.LibrarySectionPlaySummary
import app.hononeko.miru.persistence.model.MediaItemDetailedStatsRecord
import app.hononeko.miru.persistence.model.MediaPlayMatchCriteria
import app.hononeko.miru.persistence.model.MediaPlayRow
import app.hononeko.miru.persistence.model.MediaPlaySummary
import app.hononeko.miru.persistence.model.MediaPlaySummaryWithRecent
import app.hononeko.miru.persistence.model.MediaUserWatchStatRecord
import app.hononeko.miru.persistence.model.MediaWatchWindowStatRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.UserPlaybackBreakdownRow
import app.hononeko.miru.persistence.model.UserPlaybackSummary
import app.hononeko.miru.persistence.table.AuthAccountMediaUsersTable
import app.hononeko.miru.persistence.table.HistoryMediaDimTable
import app.hononeko.miru.persistence.table.HistoryStreamProfileDimTable
import app.hononeko.miru.persistence.table.MediaItemsCacheTable
import app.hononeko.miru.persistence.table.PlaybackHistoryTable
import app.hononeko.miru.persistence.table.UsersTable
import arrow.core.Either
import org.jetbrains.exposed.v1.core.JoinType
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.exists
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.lowerCase
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.sql.Connection
import java.sql.ResultSet
import kotlin.math.roundToLong

private const val WATCH_TIME_KEY_CHUNK_SIZE = 500
private const val MEDIA_QUERY_KEY_CHUNK_SIZE = 500
private const val MEDIA_STREAM_FETCH_SIZE = 500
private const val MEDIA_MAX_DIM_IN_LIST_SIZE = 2_000
private const val COMPLETION_ROUNDING_SCALE = 100.0
private const val MILLIS_PER_DAY = 86_400_000L

/**
 * Cohesive internal helper implementing media-play streaming, watch-time scans, and media/user/section
 * summary queries delegated by [ExposedHistoryReadRepository].
 */
internal class ExposedHistoryMediaQueries(
    private val readDatabase: Database,
    private val dimensionStore: HistoryDimensionStore,
) {
    suspend fun forEachMediaPlay(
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
            val jdbc = connection.connection as Connection
            val dialect = SqlDialectOps.forConnection(jdbc)
            val where =
                buildWhere(dialect, prefix = "WHERE ") {
                    and {
                        append("ph.server_id = ")
                        param(serverId)
                    }
                    and {
                        append("ph.stopped_at_ms >= ")
                        param(fromMs)
                    }
                    andStringsFilter("ph.user_id", userIds)
                    andStringsFilter("m.media_type", mediaTypes)
                }
            val query =
                buildSql(dialect) {
                    append(
                        """
                        SELECT ph.user_id,
                               m.media_type,
                               m.rating_key,
                               m.title,
                               m.grandparent_title,
                               m.year,
                               m.thumb_path,
                               m.library_section_key,
                               mic.section_key,
                               mic.grandparent_rating_key,
                               ph.watched_duration_sec,
                               ph.started_at_ms,
                               ph.stopped_at_ms
                        FROM playback_history ph
                        JOIN history_media_dim m ON m.id = ph.media_dim_id
                        LEFT JOIN media_items_cache mic
                               ON mic.server_id = ph.server_id
                              AND mic.rating_key = ph.rating_key
                        
                        """.trimIndent(),
                    )
                    appendQuery(where)
                    append(" ORDER BY ph.started_at_ms ASC, ph.id ASC")
                }
            query.forEachRow(jdbc, dialect, fetchSize = MEDIA_STREAM_FETCH_SIZE) { rs ->
                onRow(rs.toJoinedMediaPlayRow(colOffset = 0))
            }
        }
    }

    suspend fun forEachWatchTimePlay(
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
            val jdbc = connection.connection as Connection
            val dialect = SqlDialectOps.forConnection(jdbc)
            val baseWhere =
                buildWhere(dialect, prefix = "") {
                    and {
                        append("ph.server_id = ")
                        param(serverId)
                    }
                    userId?.let {
                        and {
                            append("ph.user_id = ")
                            param(it)
                        }
                    }
                    andStringsFilter("m.media_type", mediaTypes)
                }

            if (itemRatingKey == null) {
                // User/server watch-time stats need neither the library cache join nor sorting.
                streamPlainMediaPlaysJdbc(jdbc, dialect, baseWhere, onRow)
            } else {
                val childRatingKeys =
                    MediaItemsCacheTable
                        .select(MediaItemsCacheTable.ratingKey)
                        .where {
                            (MediaItemsCacheTable.serverId eq serverId) and
                                (MediaItemsCacheTable.grandparentRatingKey eq itemRatingKey)
                        }.map { it[MediaItemsCacheTable.ratingKey] }
                val targetRatingKeys = LinkedHashSet<String>(childRatingKeys.size + 1)
                targetRatingKeys += itemRatingKey
                targetRatingKeys += childRatingKeys

                val seenIds = if (grandparentTitle != null) HashSet<String>() else null
                for (chunk in targetRatingKeys.chunked(WATCH_TIME_KEY_CHUNK_SIZE)) {
                    val where =
                        buildWhere(dialect, prefix = "") {
                            andQuery(baseWhere)
                            andStringsFilter("ph.rating_key", chunk)
                        }
                    streamUnorderedJoinedMediaPlaysJdbc(jdbc, dialect, where, seenIds, onRow)
                }
                if (grandparentTitle != null) {
                    val mediaIds =
                        dimensionStore.findMediaIdsByExactGrandparentTitle(
                            serverId = serverId,
                            grandparentTitle = grandparentTitle,
                            limitPlusOne = MEDIA_MAX_DIM_IN_LIST_SIZE + 1,
                        )
                    if (mediaIds.isNotEmpty()) {
                        val where =
                            buildWhere(dialect, prefix = "") {
                                andQuery(baseWhere)
                                if (mediaIds.size <= MEDIA_MAX_DIM_IN_LIST_SIZE) {
                                    andLongsFilter("ph.media_dim_id", mediaIds)
                                } else {
                                    and {
                                        append("m.grandparent_title = ")
                                        param(grandparentTitle)
                                    }
                                }
                            }
                        streamUnorderedJoinedMediaPlaysJdbc(jdbc, dialect, where, seenIds, onRow)
                    }
                }
            }
        }
    }

    /** Plays from `playback_history` joined with `history_media_dim`, without `media_items_cache` or sorting. */
    private fun streamPlainMediaPlaysJdbc(
        jdbc: Connection,
        dialect: SqlDialectOps,
        whereClause: PreparedQuery,
        onRow: (MediaPlayRow) -> Unit,
    ) {
        val query =
            buildSql(dialect) {
                append(
                    """
                    SELECT ph.user_id,
                           m.media_type,
                           m.rating_key,
                           m.title,
                           m.grandparent_title,
                           m.year,
                           m.thumb_path,
                           m.library_section_key,
                           ph.watched_duration_sec,
                           ph.started_at_ms,
                           ph.stopped_at_ms
                    FROM playback_history ph
                    JOIN history_media_dim m ON m.id = ph.media_dim_id
                    WHERE 
                    """.trimIndent(),
                )
                appendQuery(whereClause)
            }
        query.forEachRow(jdbc, dialect, fetchSize = MEDIA_STREAM_FETCH_SIZE) { rs ->
            onRow(
                MediaPlayRow(
                    userId = rs.getString(1),
                    mediaType = rs.getString(2),
                    ratingKey = rs.getString(3),
                    title = rs.getString(4),
                    grandparentTitle = rs.getString(5),
                    year = rs.getNullableInt(6),
                    thumbPath = rs.getString(7),
                    sectionKey = rs.getString(8)?.takeIf { it.isNotBlank() },
                    grandparentRatingKey = null,
                    watchedDurationSec = rs.getInt(9),
                    startedAtMs = rs.getLong(10),
                    stoppedAtMs = rs.getLong(11),
                ),
            )
        }
    }

    /** Plays with their cached library item, without sorting, deduplicating by play id when [seenIds] is provided. */
    private fun streamUnorderedJoinedMediaPlaysJdbc(
        jdbc: Connection,
        dialect: SqlDialectOps,
        whereClause: PreparedQuery,
        seenIds: MutableSet<String>?,
        onRow: (MediaPlayRow) -> Unit,
    ) {
        val query =
            buildSql(dialect) {
                append(
                    """
                    SELECT ph.id,
                           ph.user_id,
                           m.media_type,
                           m.rating_key,
                           m.title,
                           m.grandparent_title,
                           m.year,
                           m.thumb_path,
                           m.library_section_key,
                           mic.section_key,
                           mic.grandparent_rating_key,
                           ph.watched_duration_sec,
                           ph.started_at_ms,
                           ph.stopped_at_ms
                    FROM playback_history ph
                    JOIN history_media_dim m ON m.id = ph.media_dim_id
                    LEFT JOIN media_items_cache mic
                           ON mic.server_id = ph.server_id
                          AND mic.rating_key = ph.rating_key
                    WHERE 
                    """.trimIndent(),
                )
                appendQuery(whereClause)
            }
        query.forEachRow(jdbc, dialect, fetchSize = MEDIA_STREAM_FETCH_SIZE) { rs ->
            if (seenIds == null || seenIds.add(rs.getString(1))) {
                onRow(rs.toJoinedMediaPlayRow(colOffset = 1))
            }
        }
    }

    suspend fun summarizeByUser(
        userIds: Set<String>?,
        serverId: String?,
    ): Either<MiruError.PersistenceError, Map<String, UserPlaybackSummary>> {
        if (userIds != null && userIds.isEmpty()) {
            return Either.Right(emptyMap())
        }
        return readDatabase.exposedReadQuery("playback_history_summarize_by_user") {
            val jdbc = connection.connection as Connection
            val dialect = SqlDialectOps.forConnection(jdbc)
            val cast = dialect.bigintCastSuffix
            val summaries = linkedMapOf<String, UserPlaybackSummary>()

            fun accumulate(chunk: Collection<String>?) {
                val where =
                    buildWhere(dialect, prefix = "WHERE ") {
                        andStringsFilter("user_id", chunk)
                        serverId?.let {
                            and {
                                append("server_id = ")
                                param(it)
                            }
                        }
                    }
                val query =
                    buildSql(dialect) {
                        append(
                            "SELECT user_id, COALESCE(SUM(play_count)$cast, 0), " +
                                "COALESCE(SUM(watch_duration_sec)$cast, 0) FROM daily_playback_rollups ",
                        )
                        appendQuery(where)
                        append(" GROUP BY user_id")
                    }
                query.forEachRow(jdbc, dialect) { rs ->
                    val uid = rs.getString(1)
                    val plays = rs.getLong(2)
                    val watched = rs.getLong(3)
                    if (plays > 0L || watched > 0L) {
                        val existing = summaries[uid]
                        summaries[uid] =
                            if (existing == null) {
                                UserPlaybackSummary(
                                    userId = uid,
                                    totalPlays = plays,
                                    totalWatchDurationSec = watched,
                                )
                            } else {
                                existing.copy(
                                    totalPlays = existing.totalPlays + plays,
                                    totalWatchDurationSec = existing.totalWatchDurationSec + watched,
                                )
                            }
                    }
                }
            }

            if (userIds == null) {
                accumulate(null)
            } else {
                userIds.chunked(MEDIA_QUERY_KEY_CHUNK_SIZE).forEach(::accumulate)
            }
            summaries
        }
    }

    suspend fun summarizeByRatingKey(
        ratingKey: String,
        tenantScope: TenantScope,
        serverId: String?,
    ): Either<MiruError.PersistenceError, MediaPlaySummary> {
        if (ratingKey.isBlank()) {
            return Either.Right(MediaPlaySummary.EMPTY)
        }
        return summarizeMatching(
            operation = "playback_history_summarize_by_rating_key",
            tenantScope = tenantScope,
            serverId = serverId,
            recentLimit = 0,
            mediaDimIdsResolver = {
                dimensionStore.findMediaIdsByRatingKey(
                    ratingKey = ratingKey,
                    serverId = serverId,
                    limitPlusOne = MEDIA_MAX_DIM_IN_LIST_SIZE + 1,
                )
            },
        ) {
            PlaybackHistoryTable.ratingKey eq ratingKey
        }.map { it.summary }
    }

    suspend fun summarizeSeriesByTitle(
        seriesTitle: String,
        tenantScope: TenantScope,
        serverId: String?,
    ): Either<MiruError.PersistenceError, MediaPlaySummary> {
        val trimmed = seriesTitle.trim()
        if (trimmed.isEmpty()) {
            return Either.Right(MediaPlaySummary.EMPTY)
        }
        return summarizeMatching(
            operation = "playback_history_summarize_series_by_title",
            tenantScope = tenantScope,
            serverId = serverId,
            recentLimit = 0,
            mediaDimIdsResolver = {
                dimensionStore.findMediaIdsBySeriesTitle(
                    seriesTitle = trimmed,
                    serverId = serverId,
                    limitPlusOne = MEDIA_MAX_DIM_IN_LIST_SIZE + 1,
                )
            },
        ) {
            (HistoryMediaDimTable.mediaType eq "episode") and
                (HistoryMediaDimTable.grandparentTitle.lowerCase() eq trimmed.lowercase())
        }.map { it.summary }
    }

    suspend fun summarizeAndListRecent(
        criteria: MediaPlayMatchCriteria,
        tenantScope: TenantScope,
        serverId: String?,
        recentLimit: Int,
    ): Either<MiruError.PersistenceError, MediaPlaySummaryWithRecent> {
        val predicate = buildMediaMatchPredicate(criteria) ?: return Either.Right(MediaPlaySummaryWithRecent.EMPTY)
        return summarizeMatching(
            operation = "playback_history_summarize_and_list_recent",
            tenantScope = tenantScope,
            serverId = serverId,
            recentLimit = recentLimit,
            mediaDimIdsResolver = {
                dimensionStore.findMediaIdsForCriteria(
                    criteria = criteria,
                    serverId = serverId,
                    limitPlusOne = MEDIA_MAX_DIM_IN_LIST_SIZE + 1,
                )
            },
        ) { predicate }
    }

    suspend fun summarizeMediaDetailedStats(
        criteria: MediaPlayMatchCriteria,
        windowDays: List<Int>,
        nowMs: Long,
        tenantScope: TenantScope,
        serverId: String?,
    ): Either<MiruError.PersistenceError, MediaItemDetailedStatsRecord> {
        if (tenantScope.isFailClosedEmpty) {
            return Either.Right(MediaItemDetailedStatsRecord.empty(windowDays))
        }
        val predicate = buildMediaMatchPredicate(criteria) ?: return Either.Right(MediaItemDetailedStatsRecord.empty(windowDays))
        val windowCutoffs = windowDays.map { days -> if (days > 0) nowMs - days.toLong() * MILLIS_PER_DAY else Long.MIN_VALUE }

        return readDatabase.exposedReadQuery("playback_history_summarize_media_detailed_stats") {
            val matchedMediaIds =
                dimensionStore.findMediaIdsForCriteria(
                    criteria = criteria,
                    serverId = serverId,
                    limitPlusOne = MEDIA_MAX_DIM_IN_LIST_SIZE + 1,
                )
            if (matchedMediaIds != null && matchedMediaIds.isEmpty()) {
                return@exposedReadQuery MediaItemDetailedStatsRecord.empty(windowDays)
            }
            val fastDimIds = matchedMediaIds?.takeIf { it.size <= MEDIA_MAX_DIM_IN_LIST_SIZE }
            if (fastDimIds != null) {
                summarizeMediaDetailedStatsByDimIdsJdbc(
                    jdbc = connection.connection as Connection,
                    mediaDimIds = fastDimIds,
                    windowDays = windowDays,
                    windowCutoffs = windowCutoffs,
                    serverId = serverId,
                    tenantScope = tenantScope,
                )
            } else {
                var condition = predicate
                if (serverId != null) {
                    condition = condition and (PlaybackHistoryTable.serverId eq serverId)
                }
                when (tenantScope) {
                    TenantScope.AllUsers -> Unit
                    is TenantScope.Users -> {
                        condition = condition and (PlaybackHistoryTable.userId inList tenantScope.userIds)
                    }
                }
                val windowPlays = LongArray(windowDays.size)
                val windowSec = LongArray(windowDays.size)
                val userTotals = LinkedHashMap<String, LongArray>()
                PlaybackHistoryTable
                    .join(HistoryMediaDimTable, JoinType.INNER, PlaybackHistoryTable.mediaDimId, HistoryMediaDimTable.id)
                    .select(
                        PlaybackHistoryTable.userId,
                        PlaybackHistoryTable.watchedDurationSec,
                        PlaybackHistoryTable.stoppedAtMs,
                    ).where { condition }
                    .fetchSize(MEDIA_STREAM_FETCH_SIZE)
                    .forEach { row ->
                        val uid = row[PlaybackHistoryTable.userId]
                        val sec = row[PlaybackHistoryTable.watchedDurationSec].toLong()
                        val stoppedMs = row[PlaybackHistoryTable.stoppedAtMs]
                        for (i in windowCutoffs.indices) {
                            if (stoppedMs >= windowCutoffs[i]) {
                                windowPlays[i]++
                                windowSec[i] += sec
                            }
                        }
                        val agg = userTotals.getOrPut(uid) { longArrayOf(0L, 0L, Long.MIN_VALUE) }
                        agg[0]++
                        agg[1] += sec
                        if (stoppedMs > agg[2]) agg[2] = stoppedMs
                    }
                MediaItemDetailedStatsRecord(
                    windows =
                        windowDays.mapIndexed { idx, days ->
                            MediaWatchWindowStatRecord(
                                days = days,
                                totalPlays = windowPlays[idx],
                                totalWatchDurationSec = windowSec[idx],
                            )
                        },
                    users =
                        userTotals.entries
                            .map { (uid, agg) ->
                                MediaUserWatchStatRecord(
                                    userId = uid,
                                    totalPlays = agg[0],
                                    totalWatchDurationSec = agg[1],
                                    lastWatchedAtMs = agg[2],
                                )
                            }.sortedWith(
                                compareByDescending<MediaUserWatchStatRecord> { it.totalPlays }
                                    .thenByDescending { it.totalWatchDurationSec }
                                    .thenByDescending { it.lastWatchedAtMs }
                                    .thenBy { it.userId },
                            ),
                )
            }
        }
    }

    private fun summarizeMediaDetailedStatsByDimIdsJdbc(
        jdbc: Connection,
        mediaDimIds: List<Long>,
        windowDays: List<Int>,
        windowCutoffs: List<Long>,
        serverId: String?,
        tenantScope: TenantScope,
    ): MediaItemDetailedStatsRecord {
        if (tenantScope.isFailClosedEmpty) {
            return MediaItemDetailedStatsRecord.empty(windowDays)
        }
        val dialect = SqlDialectOps.forConnection(jdbc)
        val where =
            buildWhere(dialect, prefix = "WHERE ") {
                and { inLongs("media_dim_id", mediaDimIds) }
                serverId?.let {
                    and {
                        append("server_id = ")
                        param(it)
                    }
                }
                tenantScope.toUserIdsOrNull()?.let { scopedUsers ->
                    and { inStrings("user_id", scopedUsers) }
                }
            }

        val windows =
            if (windowDays.isEmpty()) {
                emptyList()
            } else {
                val winQuery =
                    buildSql(dialect) {
                        append("SELECT ")
                        for (i in windowDays.indices) {
                            if (i > 0) append(", ")
                            val cutoff = windowCutoffs[i]
                            if (cutoff == Long.MIN_VALUE) {
                                append("COUNT(*) AS p_$i, COALESCE(SUM(watched_duration_sec), 0) AS s_$i")
                            } else {
                                append("COALESCE(SUM(CASE WHEN stopped_at_ms >= ")
                                param(cutoff)
                                append(" THEN 1 ELSE 0 END), 0) AS p_$i, ")
                                append("COALESCE(SUM(CASE WHEN stopped_at_ms >= ")
                                param(cutoff)
                                append(" THEN watched_duration_sec ELSE 0 END), 0) AS s_$i")
                            }
                        }
                        append(" FROM playback_history ")
                        appendQuery(where)
                    }
                winQuery.query(jdbc, dialect) { rs ->
                    if (rs.next()) {
                        windowDays.mapIndexed { idx, days ->
                            MediaWatchWindowStatRecord(
                                days = days,
                                totalPlays = rs.getLong("p_$idx"),
                                totalWatchDurationSec = rs.getLong("s_$idx"),
                            )
                        }
                    } else {
                        windowDays.map { MediaWatchWindowStatRecord(it, 0L, 0L) }
                    }
                }
            }

        val usersQuery =
            buildSql(dialect) {
                append(
                    """
                    SELECT
                        user_id,
                        COUNT(*) AS total_plays,
                        COALESCE(SUM(watched_duration_sec), 0) AS total_sec,
                        MAX(stopped_at_ms) AS last_watched_at_ms
                    FROM playback_history
                    
                    """.trimIndent(),
                )
                appendQuery(where)
                append(" GROUP BY user_id ORDER BY total_plays DESC, total_sec DESC, last_watched_at_ms DESC, user_id ASC")
            }
        val users = ArrayList<MediaUserWatchStatRecord>()
        usersQuery.forEachRow(jdbc, dialect) { rs ->
            users +=
                MediaUserWatchStatRecord(
                    userId = rs.getString("user_id"),
                    totalPlays = rs.getLong("total_plays"),
                    totalWatchDurationSec = rs.getLong("total_sec"),
                    lastWatchedAtMs = rs.getLong("last_watched_at_ms"),
                )
        }
        return MediaItemDetailedStatsRecord(windows = windows, users = users)
    }

    suspend fun findLatestByRatingKey(
        ratingKey: String,
        tenantScope: TenantScope,
        serverId: String?,
    ): Either<MiruError.PersistenceError, PlaybackHistoryRecord?> {
        if (ratingKey.isBlank() || tenantScope.isFailClosedEmpty) {
            return Either.Right(null)
        }
        return readDatabase.exposedReadQuery("playback_history_find_latest_by_rating_key") {
            val mediaIds =
                dimensionStore.findMediaIdsByRatingKey(
                    ratingKey = ratingKey,
                    serverId = serverId,
                    limitPlusOne = MEDIA_MAX_DIM_IN_LIST_SIZE + 1,
                )
            if (mediaIds.isEmpty()) {
                return@exposedReadQuery null
            }
            var condition: Op<Boolean> =
                if (mediaIds.size <= MEDIA_MAX_DIM_IN_LIST_SIZE) {
                    PlaybackHistoryTable.mediaDimId inList mediaIds
                } else {
                    PlaybackHistoryTable.ratingKey eq ratingKey
                }
            if (serverId != null) {
                condition = condition and (PlaybackHistoryTable.serverId eq serverId)
            }
            when (tenantScope) {
                TenantScope.AllUsers -> Unit
                is TenantScope.Users -> {
                    condition = condition and (PlaybackHistoryTable.userId inList tenantScope.userIds)
                }
            }
            playbackHistoryWithDimensions()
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
        tenantScope: TenantScope,
        serverId: String? = null,
        recentLimit: Int = 0,
        mediaDimIdsResolver: (() -> List<Long>?)? = null,
        predicate: () -> Op<Boolean>,
    ): Either<MiruError.PersistenceError, MediaPlaySummaryWithRecent> {
        if (tenantScope.isFailClosedEmpty) {
            return Either.Right(MediaPlaySummaryWithRecent.EMPTY)
        }
        val safeRecentLimit = recentLimit.coerceAtLeast(0)
        return readDatabase.exposedReadQuery(operation) {
            val resolvedMediaIds =
                if (mediaDimIdsResolver != null) {
                    val mediaIds = mediaDimIdsResolver()
                    if (mediaIds.isNullOrEmpty()) return@exposedReadQuery MediaPlaySummaryWithRecent.EMPTY
                    mediaIds.takeIf { it.size <= MEDIA_MAX_DIM_IN_LIST_SIZE }
                } else {
                    null
                }

            val acc = MediaSummaryAccumulator(safeRecentLimit)

            if (resolvedMediaIds != null) {
                scanSummaryByMediaDimIdsJdbc(
                    jdbc = connection.connection as Connection,
                    mediaDimIds = resolvedMediaIds,
                    serverId = serverId,
                    tenantScope = tenantScope,
                    onRow = acc::recordRow,
                )
            } else {
                var condition = predicate()
                if (serverId != null) {
                    condition = condition and (PlaybackHistoryTable.serverId eq serverId)
                }
                when (tenantScope) {
                    TenantScope.AllUsers -> Unit
                    is TenantScope.Users -> {
                        condition = condition and (PlaybackHistoryTable.userId inList tenantScope.userIds)
                    }
                }
                PlaybackHistoryTable
                    .join(
                        HistoryStreamProfileDimTable,
                        JoinType.INNER,
                        PlaybackHistoryTable.streamProfileDimId,
                        HistoryStreamProfileDimTable.id,
                    ).join(HistoryMediaDimTable, JoinType.INNER, PlaybackHistoryTable.mediaDimId, HistoryMediaDimTable.id)
                    .select(
                        PlaybackHistoryTable.id,
                        PlaybackHistoryTable.userId,
                        PlaybackHistoryTable.watchedDurationSec,
                        PlaybackHistoryTable.completionPercent,
                        PlaybackHistoryTable.stoppedAtMs,
                        HistoryStreamProfileDimTable.mediaType,
                        HistoryStreamProfileDimTable.streamDecision,
                        HistoryStreamProfileDimTable.videoDecision,
                        HistoryStreamProfileDimTable.audioDecision,
                        HistoryStreamProfileDimTable.hwTranscode,
                    ).where { condition }
                    .orderBy(PlaybackHistoryTable.stoppedAtMs to SortOrder.DESC, PlaybackHistoryTable.id to SortOrder.ASC)
                    .fetchSize(MEDIA_STREAM_FETCH_SIZE)
                    .forEach { row ->
                        acc.recordRow(
                            id = row[PlaybackHistoryTable.id],
                            uid = row[PlaybackHistoryTable.userId],
                            watchedSec = row[PlaybackHistoryTable.watchedDurationSec],
                            completionPct = row[PlaybackHistoryTable.completionPercent],
                            stoppedMs = row[PlaybackHistoryTable.stoppedAtMs],
                            mediaType = row[HistoryStreamProfileDimTable.mediaType],
                            decision = classifySummaryRowDecision(row),
                        )
                    }
            }

            if (acc.totalPlays == 0L) {
                return@exposedReadQuery MediaPlaySummaryWithRecent.EMPTY
            }

            val recentPlays = loadRecentPlaysByIds(acc.recentIds)
            val deduplicatedUsersCount = countDeduplicatedUsers(acc.uniqueUsers)
            val lastWatchedUsername = resolveLastWatchedUsername(acc.lastUserId)

            MediaPlaySummaryWithRecent(
                summary = acc.toSummary(deduplicatedUsersCount, lastWatchedUsername),
                recentPlays = recentPlays,
            )
        }
    }

    private fun classifySummaryRowDecision(row: ResultRow): EffectiveStreamDecision =
        classifyStreamDecision(
            streamDecision = row[HistoryStreamProfileDimTable.streamDecision],
            videoDecision = row[HistoryStreamProfileDimTable.videoDecision],
            audioDecision = row[HistoryStreamProfileDimTable.audioDecision],
            hwTranscode = row[HistoryStreamProfileDimTable.hwTranscode],
            mediaType = row[HistoryStreamProfileDimTable.mediaType],
        )

    private fun loadRecentPlaysByIds(recentIds: List<String>): List<PlaybackHistoryRecord> {
        if (recentIds.isEmpty()) return emptyList()
        val byId =
            playbackHistoryWithDimensions()
                .selectAll()
                .where { PlaybackHistoryTable.id inList recentIds }
                .associate { row ->
                    val record = row.toPlaybackHistoryRecord()
                    record.id to record
                }
        return recentIds.mapNotNull { byId[it] }
    }

    private fun countDeduplicatedUsers(uniqueUsers: Set<String>): Int {
        if (uniqueUsers.isEmpty()) return 0
        val linksByMediaUser =
            AuthAccountMediaUsersTable
                .select(AuthAccountMediaUsersTable.mediaUserId, AuthAccountMediaUsersTable.accountId)
                .where { AuthAccountMediaUsersTable.mediaUserId inList uniqueUsers }
                .associate { it[AuthAccountMediaUsersTable.mediaUserId] to it[AuthAccountMediaUsersTable.accountId] }
        return uniqueUsers
            .mapTo(hashSetOf()) { rawUserId -> linksByMediaUser[rawUserId] ?: rawUserId }
            .size
    }

    private fun resolveLastWatchedUsername(lastUserId: String?): String? =
        lastUserId?.let { uid ->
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

    private fun buildMediaMatchPredicate(criteria: MediaPlayMatchCriteria): Op<Boolean>? =
        when (criteria) {
            is MediaPlayMatchCriteria.ExactItem ->
                criteria.ratingKey.trim().takeIf { it.isNotEmpty() }?.let { PlaybackHistoryTable.ratingKey eq it }
            is MediaPlayMatchCriteria.Show -> buildShowPredicate(criteria)
            is MediaPlayMatchCriteria.Season -> buildSeasonPredicate(criteria)
            is MediaPlayMatchCriteria.Album -> buildAlbumPredicate(criteria)
            is MediaPlayMatchCriteria.Artist -> buildArtistPredicate(criteria)
        }

    private fun buildShowPredicate(criteria: MediaPlayMatchCriteria.Show): Op<Boolean>? {
        val showKey = criteria.showRatingKey.trim().takeIf { it.isNotEmpty() }
        val seriesTitle = criteria.seriesTitle?.trim()?.takeIf { it.isNotEmpty() }
        val episodeMatch =
            listOfNotNull(
                showKey?.let(::cachedGrandparentMatch),
                seriesTitle?.let { HistoryMediaDimTable.grandparentTitle.lowerCase() eq it.lowercase() },
            ).reduceOrNull { acc, next -> acc or next }
        val childCondition = episodeMatch?.let { (HistoryMediaDimTable.mediaType eq "episode") and it }
        return listOfNotNull(
            showKey?.let { PlaybackHistoryTable.ratingKey eq it },
            childCondition,
        ).reduceOrNull { acc, next -> acc or next }
    }

    private fun buildSeasonPredicate(criteria: MediaPlayMatchCriteria.Season): Op<Boolean>? {
        val seasonKey = criteria.seasonRatingKey.trim().takeIf { it.isNotEmpty() }
        val showKey = criteria.showRatingKey?.trim()?.takeIf { it.isNotEmpty() }
        val seriesTitle = criteria.seriesTitle?.trim()?.takeIf { it.isNotEmpty() }
        val seasonTitle = criteria.seasonTitle?.trim()?.takeIf { it.isNotEmpty() }

        val seriesMatch =
            listOfNotNull(
                showKey?.let(::cachedGrandparentMatch),
                seriesTitle?.let { HistoryMediaDimTable.grandparentTitle.lowerCase() eq it.lowercase() },
            ).reduceOrNull { acc, next -> acc or next }

        val seasonFilter =
            criteria.seasonIndex?.let { HistoryMediaDimTable.parentIndex eq it }
                ?: seasonTitle?.let { HistoryMediaDimTable.parentTitle.lowerCase() eq it.lowercase() }

        val childCondition =
            if (seriesMatch != null && seasonFilter != null) {
                (HistoryMediaDimTable.mediaType eq "episode") and seriesMatch and seasonFilter
            } else {
                null
            }

        return listOfNotNull(
            seasonKey?.let { PlaybackHistoryTable.ratingKey eq it },
            childCondition,
        ).reduceOrNull { acc, next -> acc or next }
    }

    internal fun buildAlbumPredicate(criteria: MediaPlayMatchCriteria.Album): Op<Boolean>? {
        val albumKey = criteria.albumRatingKey.trim().takeIf { it.isNotEmpty() }
        val albumTitle = criteria.albumTitle?.trim()?.takeIf { it.isNotEmpty() }
        val artistKey = criteria.artistRatingKey?.trim()?.takeIf { it.isNotEmpty() }
        val artistName = criteria.artistName?.trim()?.takeIf { it.isNotEmpty() }

        val cachedTrackMatch =
            if (albumTitle != null && artistKey != null) {
                exists(
                    MediaItemsCacheTable
                        .select(MediaItemsCacheTable.ratingKey)
                        .where {
                            (MediaItemsCacheTable.serverId eq PlaybackHistoryTable.serverId) and
                                (MediaItemsCacheTable.ratingKey eq PlaybackHistoryTable.ratingKey) and
                                (MediaItemsCacheTable.mediaType eq "track") and
                                (MediaItemsCacheTable.grandparentRatingKey eq artistKey) and
                                (MediaItemsCacheTable.parentTitle.lowerCase() eq albumTitle.lowercase())
                        },
                )
            } else {
                null
            }

        val titleTrackMatch =
            albumTitle?.let { album ->
                val albumCond =
                    HistoryMediaDimTable.parentTitle.isNotNull() and
                        (HistoryMediaDimTable.parentTitle.lowerCase() eq album.lowercase())
                if (artistName != null && !isCompilationArtistName(artistName)) {
                    albumCond and
                        HistoryMediaDimTable.grandparentTitle.isNotNull() and
                        (HistoryMediaDimTable.grandparentTitle.lowerCase() eq artistName.lowercase())
                } else {
                    albumCond
                }
            }

        val trackMatch = listOfNotNull(cachedTrackMatch, titleTrackMatch).reduceOrNull { acc, next -> acc or next }
        val childCondition = trackMatch?.let { (HistoryMediaDimTable.mediaType eq "track") and it }
        return listOfNotNull(
            albumKey?.let { PlaybackHistoryTable.ratingKey eq it },
            childCondition,
        ).reduceOrNull { acc, next -> acc or next }
    }

    private fun buildArtistPredicate(criteria: MediaPlayMatchCriteria.Artist): Op<Boolean>? {
        val artistKey = criteria.artistRatingKey.trim().takeIf { it.isNotEmpty() }
        val artistName = criteria.artistName?.trim()?.takeIf { it.isNotEmpty() }
        val trackMatch =
            listOfNotNull(
                artistKey?.let(::cachedGrandparentMatch),
                artistName?.let { HistoryMediaDimTable.grandparentTitle.lowerCase() eq it.lowercase() },
            ).reduceOrNull { acc, next -> acc or next }
        val childCondition = trackMatch?.let { (HistoryMediaDimTable.mediaType eq "track") and it }
        return listOfNotNull(
            artistKey?.let { PlaybackHistoryTable.ratingKey eq it },
            childCondition,
        ).reduceOrNull { acc, next -> acc or next }
    }

    private fun cachedGrandparentMatch(grandparentKey: String): Op<Boolean> =
        exists(
            MediaItemsCacheTable
                .select(MediaItemsCacheTable.ratingKey)
                .where {
                    (MediaItemsCacheTable.serverId eq PlaybackHistoryTable.serverId) and
                        (MediaItemsCacheTable.ratingKey eq PlaybackHistoryTable.ratingKey) and
                        (MediaItemsCacheTable.grandparentRatingKey eq grandparentKey)
                },
        )

    suspend fun summarizeUserPlaybackBreakdown(
        userIds: Set<String>,
        serverId: String?,
    ): Either<MiruError.PersistenceError, List<UserPlaybackBreakdownRow>> {
        if (userIds.isEmpty()) return Either.Right(emptyList())
        return readDatabase.exposedReadQuery("playback_history_summarize_user_breakdown") {
            val jdbc = connection.connection as Connection
            val dialect = SqlDialectOps.forConnection(jdbc)
            val cast = dialect.bigintCastSuffix
            val where =
                buildWhere(dialect, prefix = "WHERE ") {
                    andStringsFilter("ph.user_id", userIds)
                    serverId?.let {
                        and {
                            append("ph.server_id = ")
                            param(it)
                        }
                    }
                }
            val query =
                buildSql(dialect) {
                    append(
                        """
                        SELECT ph.server_id,
                               ph.device_dim_id,
                               ph.stream_profile_dim_id,
                               m.library_section_key,
                               COUNT(*)$cast,
                               COALESCE(SUM(ph.watched_duration_sec)$cast, 0)
                        FROM playback_history ph
                        JOIN history_media_dim m ON m.id = ph.media_dim_id
                        
                        """.trimIndent(),
                    )
                    appendQuery(where)
                    append(" GROUP BY ph.server_id, ph.device_dim_id, ph.stream_profile_dim_id, m.library_section_key")
                }
            val grouped = ArrayList<UserBreakdownDimAggregate>()
            query.forEachRow(jdbc, dialect) { rs ->
                grouped +=
                    UserBreakdownDimAggregate(
                        serverId = rs.getString(1),
                        deviceDimId = rs.getInt(2),
                        streamProfileDimId = rs.getInt(3),
                        librarySectionKey = rs.getString(4),
                        playCount = rs.getLong(5),
                        watchDurationSec = rs.getLong(6),
                    )
            }
            if (grouped.isEmpty()) return@exposedReadQuery emptyList()
            val devices = dimensionStore.loadDevicesByIds(grouped.mapTo(HashSet()) { it.deviceDimId })
            val profiles = dimensionStore.loadStreamProfilesByIds(grouped.mapTo(HashSet()) { it.streamProfileDimId })
            grouped.map { agg ->
                val device = devices.getValue(agg.deviceDimId)
                val profile = profiles.getValue(agg.streamProfileDimId).key
                UserPlaybackBreakdownRow(
                    clientName = device.playerProduct ?: device.playerName,
                    playerPlatform = device.playerPlatform,
                    streamDecision = profile.streamDecision,
                    hwTranscode = profile.hwTranscode,
                    librarySectionKey = agg.librarySectionKey,
                    playCount = agg.playCount,
                    watchDurationSec = agg.watchDurationSec,
                    playerProduct = device.playerProduct,
                    playerName = device.playerName,
                    mediaType = profile.mediaType,
                    videoDecision = profile.videoDecision,
                    audioDecision = profile.audioDecision,
                    serverId = agg.serverId,
                )
            }
        }
    }

    suspend fun summarizeByLibrarySection(
        serverId: String,
    ): Either<MiruError.PersistenceError, Map<String, LibrarySectionPlaySummary>> =
        summarizeByLibrarySections(tenantScope = TenantScope.AllUsers, serverId = serverId).map { byServerAndSection ->
            byServerAndSection.entries.associate { (key, summary) -> key.second to summary }
        }

    suspend fun summarizeByLibrarySections(
        tenantScope: TenantScope,
        serverId: String?,
    ): Either<MiruError.PersistenceError, Map<Pair<String, String>, LibrarySectionPlaySummary>> {
        if (tenantScope.isFailClosedEmpty) {
            return Either.Right(emptyMap())
        }
        return readDatabase.exposedReadQuery("playback_history_summarize_by_library_sections") {
            val jdbc = connection.connection as Connection
            val dialect = SqlDialectOps.forConnection(jdbc)
            val where =
                buildWhere(dialect, prefix = "WHERE ") {
                    andRaw("m.library_section_key IS NOT NULL")
                    andRaw("m.library_section_key <> ''")
                    serverId?.let {
                        and {
                            append("p.server_id = ")
                            param(it)
                        }
                    }
                    when (tenantScope) {
                        TenantScope.AllUsers -> Unit
                        is TenantScope.Users -> andStringsFilter("p.user_id", tenantScope.userIds)
                    }
                }
            val query =
                buildSql(dialect) {
                    append(
                        """
                        WITH filtered AS (
                            SELECT
                                p.server_id,
                                m.library_section_key,
                                p.watched_duration_sec,
                                p.started_at_ms,
                                p.stopped_at_ms,
                                p.id,
                                m.rating_key,
                                m.media_type,
                                m.title,
                                m.grandparent_title
                            FROM playback_history p
                            JOIN history_media_dim m ON m.id = p.media_dim_id
                            
                        """.trimIndent(),
                    )
                    appendQuery(where)
                    append(
                        """
                        
                        ),
                        agg AS (
                            SELECT
                                server_id,
                                library_section_key,
                                COUNT(*) AS plays,
                                COALESCE(SUM(watched_duration_sec), 0) AS duration_sec
                            FROM filtered
                            GROUP BY server_id, library_section_key
                        ),
                        latest AS (
                            SELECT
                                server_id,
                                library_section_key,
                                started_at_ms,
                                rating_key,
                                media_type,
                                title,
                                grandparent_title,
                                ROW_NUMBER() OVER (
                                    PARTITION BY server_id, library_section_key
                                    ORDER BY started_at_ms DESC, stopped_at_ms DESC, id DESC
                                ) AS rn
                            FROM filtered
                        )
                        SELECT
                            a.server_id,
                            a.library_section_key,
                            a.plays,
                            a.duration_sec,
                            l.started_at_ms,
                            l.rating_key,
                            l.media_type,
                            l.title,
                            l.grandparent_title
                        FROM agg a
                        JOIN latest l
                          ON l.server_id = a.server_id
                         AND l.library_section_key = a.library_section_key
                         AND l.rn = 1
                        """.trimIndent(),
                    )
                }
            val result = LinkedHashMap<Pair<String, String>, LibrarySectionPlaySummary>()
            query.forEachRow(jdbc, dialect) { rs ->
                val rowServerId = rs.getString("server_id")
                val sectionKey = rs.getString("library_section_key")
                result[rowServerId to sectionKey] =
                    LibrarySectionPlaySummary(
                        sectionKey = sectionKey,
                        plays = rs.getLong("plays"),
                        durationSec = rs.getLong("duration_sec"),
                        lastStartedAtMs = rs.getLong("started_at_ms"),
                        lastRatingKey = rs.getString("rating_key"),
                        lastMediaType = rs.getString("media_type"),
                        lastTitle = rs.getString("title"),
                        lastGrandparentTitle = rs.getString("grandparent_title"),
                    )
            }
            result
        }
    }

    private class MediaSummaryAccumulator(
        private val recentLimit: Int,
    ) {
        val uniqueUsers = hashSetOf<String>()
        val recentIds = ArrayList<String>(recentLimit)
        var totalPlays: Long = 0L
            private set
        var lastUserId: String? = null
            private set
        private var totalWatchDurationSec = 0L
        private var completionEligiblePlays = 0L
        private var completionSum = 0.0
        private var directPlayCount = 0L
        private var directStreamCount = 0L
        private var transcodeCount = 0L
        private var hwTranscodeCount = 0L
        private var swTranscodeCount = 0L
        private var audioTranscodeCount = 0L
        private var lastWatchedAtMs: Long? = null

        fun recordRow(
            id: String,
            uid: String,
            watchedSec: Int,
            completionPct: Double,
            stoppedMs: Long,
            mediaType: String?,
            decision: EffectiveStreamDecision,
        ) {
            if (totalPlays == 0L) {
                lastUserId = uid
                lastWatchedAtMs = stoppedMs
            }
            if (recentIds.size < recentLimit) {
                recentIds += id
            }
            totalPlays++
            uniqueUsers += uid
            totalWatchDurationSec += watchedSec.toLong()
            if (MediaPlaybackSemantics.supportsCompletionPercent(mediaType)) {
                completionEligiblePlays++
                completionSum += completionPct
            }
            when (decision) {
                EffectiveStreamDecision.DIRECT_PLAY -> directPlayCount++
                EffectiveStreamDecision.DIRECT_STREAM -> directStreamCount++
                EffectiveStreamDecision.AUDIO_TRANSCODE -> {
                    transcodeCount++
                    audioTranscodeCount++
                }
                EffectiveStreamDecision.HW_TRANSCODE -> {
                    transcodeCount++
                    hwTranscodeCount++
                }
                EffectiveStreamDecision.SW_TRANSCODE -> {
                    transcodeCount++
                    swTranscodeCount++
                }
                EffectiveStreamDecision.UNKNOWN -> Unit
            }
        }

        fun toSummary(
            uniqueUsersCount: Int,
            lastWatchedUsername: String?,
        ): MediaPlaySummary {
            val avgCompletionPercent =
                if (completionEligiblePlays > 0L) {
                    ((completionSum / completionEligiblePlays) * COMPLETION_ROUNDING_SCALE).roundToLong() / COMPLETION_ROUNDING_SCALE
                } else {
                    null
                }
            return MediaPlaySummary(
                totalPlays = totalPlays,
                uniqueUsers = uniqueUsersCount,
                lastWatchedAtMs = lastWatchedAtMs,
                lastWatchedUserId = lastUserId,
                lastWatchedUsername = lastWatchedUsername,
                avgCompletionPercent = avgCompletionPercent,
                directPlayCount = directPlayCount,
                directStreamCount = directStreamCount,
                transcodeCount = transcodeCount,
                hwTranscodeCount = hwTranscodeCount,
                swTranscodeCount = swTranscodeCount,
                audioTranscodeCount = audioTranscodeCount,
                totalWatchDurationSec = totalWatchDurationSec,
            )
        }
    }
}

private data class UserBreakdownDimAggregate(
    val serverId: String,
    val deviceDimId: Int,
    val streamProfileDimId: Int,
    val librarySectionKey: String?,
    val playCount: Long,
    val watchDurationSec: Long,
)

private fun scanSummaryByMediaDimIdsJdbc(
    jdbc: Connection,
    mediaDimIds: List<Long>,
    serverId: String?,
    tenantScope: TenantScope,
    onRow: (String, String, Int, Double, Long, String?, EffectiveStreamDecision) -> Unit,
) {
    if (tenantScope.isFailClosedEmpty) return
    val dialect = SqlDialectOps.forConnection(jdbc)
    val where =
        buildWhere(dialect, prefix = "WHERE ") {
            andLongsFilter("ph.media_dim_id", mediaDimIds)
            serverId?.let {
                and {
                    append("ph.server_id = ")
                    param(it)
                }
            }
            andStringsFilter("ph.user_id", tenantScope.toUserIdsOrNull())
        }
    val query =
        buildSql(dialect) {
            append(
                """
                SELECT ph.id,
                       ph.user_id,
                       ph.watched_duration_sec,
                       ph.completion_percent,
                       ph.stopped_at_ms,
                       s.media_type,
                       s.stream_decision,
                       s.video_decision,
                       s.audio_decision,
                       s.hw_transcode
                FROM playback_history ph
                JOIN history_stream_profile_dim s ON s.id = ph.stream_profile_dim_id
                
                """.trimIndent(),
            )
            appendQuery(where)
            append(" ORDER BY ph.stopped_at_ms DESC, ph.id ASC")
        }
    query.forEachRow(jdbc, dialect, fetchSize = MEDIA_STREAM_FETCH_SIZE) { rs ->
        val mediaType = rs.getString(6)
        onRow(
            rs.getString(1),
            rs.getString(2),
            rs.getInt(3),
            rs.getDouble(4),
            rs.getLong(5),
            mediaType,
            classifyStreamDecision(
                streamDecision = rs.getString(7),
                videoDecision = rs.getString(8),
                audioDecision = rs.getString(9),
                hwTranscode = rs.getBoolean(10),
                mediaType = mediaType,
            ),
        )
    }
}

internal fun SqlWhereBuilder.andStringsFilter(
    column: String,
    values: Collection<String>?,
) {
    if (values.isNullOrEmpty()) return
    and {
        if (values.size == 1) {
            append("$column = ")
            param(values.first())
        } else {
            inStrings(column, values.sorted())
        }
    }
}

internal fun SqlWhereBuilder.andLongsFilter(
    column: String,
    values: Collection<Long>,
) {
    if (values.isEmpty()) return
    and {
        if (values.size == 1) {
            append("$column = ")
            param(values.first())
        } else {
            inLongs(column, values)
        }
    }
}

private fun ResultSet.toJoinedMediaPlayRow(colOffset: Int): MediaPlayRow =
    MediaPlayRow(
        userId = getString(colOffset + 1),
        mediaType = getString(colOffset + 2),
        ratingKey = getString(colOffset + 3),
        title = getString(colOffset + 4),
        grandparentTitle = getString(colOffset + 5),
        year = getNullableInt(colOffset + 6),
        thumbPath = getString(colOffset + 7),
        sectionKey = getString(colOffset + 8)?.takeIf { it.isNotBlank() } ?: getString(colOffset + 9),
        grandparentRatingKey = getString(colOffset + 10),
        watchedDurationSec = getInt(colOffset + 11),
        startedAtMs = getLong(colOffset + 12),
        stoppedAtMs = getLong(colOffset + 13),
    )
