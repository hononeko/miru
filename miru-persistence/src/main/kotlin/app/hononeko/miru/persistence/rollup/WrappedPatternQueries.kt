@file:Suppress("TooManyFunctions")

package app.hononeko.miru.persistence.rollup

import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.normalizeMovieKey
import app.hononeko.miru.domain.normalizeShowKey
import app.hononeko.miru.domain.parseMovieKey
import app.hononeko.miru.persistence.model.PersonalPatternPlayRow
import app.hononeko.miru.persistence.model.PriorHistoryPatternSummary
import app.hononeko.miru.persistence.model.PriorMediaPlayRow
import app.hononeko.miru.persistence.model.PriorTitlePatternSummary
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

private const val PAT_COL_SERVER_ID = 1
private const val PAT_COL_RATING_KEY = 2
private const val PAT_COL_MEDIA_TYPE = 3
private const val PAT_COL_TITLE = 4
private const val PAT_COL_PARENT_TITLE = 5
private const val PAT_COL_GRANDPARENT_TITLE = 6
private const val PAT_COL_PARENT_INDEX = 7
private const val PAT_COL_MEDIA_INDEX = 8
private const val PAT_COL_YEAR = 9
private const val PAT_COL_THUMB_PATH = 10
private const val PAT_COL_DURATION_MS = 11
private const val PAT_COL_WATCHED_DURATION_SEC = 12
private const val PAT_COL_PAUSED_DURATION_SEC = 13
private const val PAT_COL_COMPLETION_PERCENT = 14
private const val PAT_COL_IS_WATCHED = 15
private const val PAT_COL_BANDWIDTH_KBPS = 16
private const val PAT_COL_STARTED_AT_MS = 17
private const val PAT_COL_STOPPED_AT_MS = 18
private const val PAT_COL_ADDED_AT_MS = 19
private const val PAT_COL_CACHED_SECTION_KEY = 20
private const val PAT_COL_FILE_SIZE_BYTES = 21
private const val PAT_COL_GRANDPARENT_RATING_KEY = 22
private const val PAT_COL_VIDEO_RESOLUTION = 23
private const val PAT_COL_PLAYER_PLATFORM = 24
private const val PAT_COL_PLAYER_NAME = 25
private const val PAT_COL_LOCATION = 26
private const val PAT_COL_PLAYER_PRODUCT = 27

private const val PRIOR_COL_MEDIA_TYPE = 1
private const val PRIOR_COL_TITLE = 2
private const val PRIOR_COL_GRANDPARENT_TITLE = 3
private const val PRIOR_COL_YEAR = 4
private const val PRIOR_COL_PARENT_INDEX = 5
private const val PRIOR_COL_MEDIA_INDEX = 6
private const val PRIOR_COL_DURATION_MS = 7
private const val PRIOR_COL_WATCHED_DURATION_SEC = 8
private const val PRIOR_COL_IS_WATCHED = 9
private const val PRIOR_COL_STOPPED_AT_MS = 10
private const val PRIOR_COL_SERVER_ID = 11
private const val PRIOR_COL_RATING_KEY = 12
private const val PRIOR_COL_GRANDPARENT_RATING_KEY = 13

/**
 * Fetches personal plays (movies, episodes, etc.) across all linked servers in `[fromMs, toMs]`,
 * left-joining `media_items_cache` for arrival timestamps and file sizes. When [maxRows] is set,
 * fetches at most the most recent [maxRows] plays and returns them in chronological ascending order.
 */
internal fun queryPersonalPlaysForPatterns(
    tx: JdbcTransaction,
    userIds: Set<String>,
    fromMs: Long,
    toMs: Long,
    maxRows: Int? = null,
): List<PersonalPatternPlayRow> {
    if (userIds.isEmpty() || fromMs > toMs) return emptyList()
    if (maxRows != null && maxRows <= 0) return emptyList()
    val jdbc = tx.connection.connection as Connection
    val clauses = mutableListOf<String>()
    val params = mutableListOf<Any>()
    appendHistoryScopeClauses(
        clauses = clauses,
        params = params,
        scope = StatsQueryScope(serverId = null, userIds = userIds, fromMs = fromMs, toMs = toMs),
        prefix = SqlColumnPrefix.PH,
    )
    val whereSql = "WHERE ${clauses.joinToString(" AND ")}"
    val bounded = maxRows != null
    val orderAndLimitSql =
        if (bounded) {
            params += maxRows
            "ORDER BY ph.stopped_at_ms DESC, ph.id DESC\nLIMIT ?"
        } else {
            "ORDER BY ph.stopped_at_ms ASC, ph.id ASC"
        }
    val sql =
        """
        SELECT ph.server_id,
               m.rating_key,
               m.media_type,
               m.title,
               m.parent_title,
               m.grandparent_title,
               m.parent_index,
               m.media_index,
               m.year,
               m.thumb_path,
               m.duration_ms,
               ph.watched_duration_sec,
               ph.paused_duration_sec,
               ph.completion_percent,
               ph.is_watched,
               ph.bandwidth_kbps,
               ph.started_at_ms,
               ph.stopped_at_ms,
               mic.added_at_ms,
               mic.section_key,
               mic.file_size_bytes,
               mic.grandparent_rating_key,
               s.video_resolution,
               d.player_platform,
               d.player_name,
               ph.location,
               d.player_product
        FROM playback_history ph
        JOIN history_media_dim m ON m.id = ph.media_dim_id
        JOIN history_device_dim d ON d.id = ph.device_dim_id
        JOIN history_stream_profile_dim s ON s.id = ph.stream_profile_dim_id
        LEFT JOIN media_items_cache mic
               ON mic.server_id = ph.server_id
              AND mic.rating_key = ph.rating_key
        $whereSql
        $orderAndLimitSql
        """.trimIndent()
    val rows = ArrayList<PersonalPatternPlayRow>()
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                rows +=
                    PersonalPatternPlayRow(
                        serverId = rs.getString(PAT_COL_SERVER_ID),
                        ratingKey = rs.getString(PAT_COL_RATING_KEY),
                        mediaType = rs.getString(PAT_COL_MEDIA_TYPE),
                        title = rs.getString(PAT_COL_TITLE),
                        parentTitle = rs.getString(PAT_COL_PARENT_TITLE),
                        grandparentTitle = rs.getString(PAT_COL_GRANDPARENT_TITLE),
                        parentIndex = rs.getObject(PAT_COL_PARENT_INDEX)?.let { (it as Number).toInt() },
                        mediaIndex = rs.getObject(PAT_COL_MEDIA_INDEX)?.let { (it as Number).toInt() },
                        year = rs.getObject(PAT_COL_YEAR)?.let { (it as Number).toInt() },
                        thumbPath = rs.getString(PAT_COL_THUMB_PATH),
                        durationMs = rs.getLong(PAT_COL_DURATION_MS),
                        watchedDurationSec = rs.getInt(PAT_COL_WATCHED_DURATION_SEC),
                        pausedDurationSec = rs.getInt(PAT_COL_PAUSED_DURATION_SEC),
                        completionPercent = rs.getDouble(PAT_COL_COMPLETION_PERCENT),
                        isWatched = rs.getBoolean(PAT_COL_IS_WATCHED),
                        bandwidthKbps = rs.getObject(PAT_COL_BANDWIDTH_KBPS)?.let { (it as Number).toInt() },
                        startedAtMs = rs.getLong(PAT_COL_STARTED_AT_MS),
                        stoppedAtMs = rs.getLong(PAT_COL_STOPPED_AT_MS),
                        addedAtMs = rs.getObject(PAT_COL_ADDED_AT_MS)?.let { (it as Number).toLong() },
                        cachedSectionKey = rs.getString(PAT_COL_CACHED_SECTION_KEY),
                        fileSizeBytes = rs.getObject(PAT_COL_FILE_SIZE_BYTES)?.let { (it as Number).toLong() },
                        grandparentRatingKey = rs.getString(PAT_COL_GRANDPARENT_RATING_KEY),
                        videoResolution = rs.getString(PAT_COL_VIDEO_RESOLUTION),
                        playerPlatform = rs.getString(PAT_COL_PLAYER_PLATFORM),
                        playerName = rs.getString(PAT_COL_PLAYER_NAME),
                        location = rs.getString(PAT_COL_LOCATION),
                        playerProduct = rs.getString(PAT_COL_PLAYER_PRODUCT),
                    )
            }
        }
    }
    if (bounded) {
        rows.reverse()
    }
    return rows
}

/**
 * Fetches lightweight prior-year plays (`stopped_at_ms < beforeMs`) for a canonical viewer across all servers
 * so multi-year detectors (Annual Ritual, Long Time No See, Multi-Year Slow Burn, Discovery Rate) can run
 * without loading full history payloads.
 */
internal fun queryPersonalPriorHistoryForPatterns(
    tx: JdbcTransaction,
    userIds: Set<String>,
    beforeMs: Long,
): List<PriorMediaPlayRow> {
    if (userIds.isEmpty()) return emptyList()
    val jdbc = tx.connection.connection as Connection
    val clauses = mutableListOf<String>()
    val params = mutableListOf<Any>()
    appendHistoryScopeClauses(
        clauses = clauses,
        params = params,
        scope = StatsQueryScope(serverId = null, userIds = userIds, fromMs = null, toMs = beforeMs - 1L),
        prefix = SqlColumnPrefix.PH,
    )
    val whereSql = "WHERE ${clauses.joinToString(" AND ")}"
    val sql =
        """
        SELECT m.media_type,
               m.title,
               m.grandparent_title,
               m.year,
               m.parent_index,
               m.media_index,
               m.duration_ms,
               ph.watched_duration_sec,
               ph.is_watched,
               ph.stopped_at_ms,
               ph.server_id,
               m.rating_key,
               mic.grandparent_rating_key
        FROM playback_history ph
        JOIN history_media_dim m ON m.id = ph.media_dim_id
        LEFT JOIN media_items_cache mic
               ON mic.server_id = ph.server_id
              AND mic.rating_key = ph.rating_key
        $whereSql
        ORDER BY ph.stopped_at_ms ASC, ph.id ASC
        """.trimIndent()
    val rows = ArrayList<PriorMediaPlayRow>()
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                rows +=
                    PriorMediaPlayRow(
                        mediaType = rs.getString(PRIOR_COL_MEDIA_TYPE),
                        title = rs.getString(PRIOR_COL_TITLE),
                        grandparentTitle = rs.getString(PRIOR_COL_GRANDPARENT_TITLE),
                        year = rs.getObject(PRIOR_COL_YEAR)?.let { (it as Number).toInt() },
                        parentIndex = rs.getObject(PRIOR_COL_PARENT_INDEX)?.let { (it as Number).toInt() },
                        mediaIndex = rs.getObject(PRIOR_COL_MEDIA_INDEX)?.let { (it as Number).toInt() },
                        durationMs = rs.getLong(PRIOR_COL_DURATION_MS),
                        watchedDurationSec = rs.getInt(PRIOR_COL_WATCHED_DURATION_SEC),
                        isWatched = rs.getBoolean(PRIOR_COL_IS_WATCHED),
                        stoppedAtMs = rs.getLong(PRIOR_COL_STOPPED_AT_MS),
                        serverId = rs.getString(PRIOR_COL_SERVER_ID),
                        ratingKey = rs.getString(PRIOR_COL_RATING_KEY),
                        grandparentRatingKey = rs.getString(PRIOR_COL_GRANDPARENT_RATING_KEY),
                    )
            }
        }
    }
    return rows
}

/**
 * Returns distinct `user_id` values that have at least one play in `[fromMs, toMs]`.
 * Uses `idx_playback_history_stopped_at` / `daily_playback_rollups`.
 */
internal fun queryActiveUserIdsInWindow(
    tx: JdbcTransaction,
    fromMs: Long,
    toMs: Long,
): Set<String> {
    if (fromMs > toMs) return emptySet()
    val jdbc = tx.connection.connection as Connection
    val sql =
        """
        SELECT DISTINCT user_id
        FROM playback_history
        WHERE stopped_at_ms >= ?
          AND stopped_at_ms <= ?
        """.trimIndent()
    val userIds = HashSet<String>()
    jdbc.prepareStatement(sql).use { stmt ->
        stmt.setLong(1, fromMs)
        stmt.setLong(2, toMs)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                userIds += rs.getString(1)
            }
        }
    }
    return userIds
}

private const val SANITIZED_DURATION_MILLIS_DIVISOR = 800L
private const val LEGACY_DURATION_CAP_SEC = 14_400L
private const val MAX_INLINE_YEAR_CASE_SPAN = 30
private const val PRIOR_DIM_LOOKUP_CHUNK_SIZE = 500
private const val PRIOR_DIM_IN_LIST_SCAN_THRESHOLD = 2_000
private const val PRIOR_ASCII_MAX = 127
private const val PRIOR_SHOW_KEY_SQL_EXPR =
    "LOWER(COALESCE(NULLIF(TRIM(grandparent_title), ''), TRIM(title)))"

private data class PriorScalarStats(
    val totalPlayCount: Long,
    val completedMovieCount: Int,
    val completedEpisodeCount: Int,
    val totalWatchedDurationSec: Long,
    val minNonMusicStoppedAtMs: Long?,
    val maxNonMusicStoppedAtMs: Long?,
)

private data class ShowDimEpisodeInfo(
    val showKey: String,
    val season: Int?,
    val episode: Int?,
)

private class SqlPriorTitleAccumulator(
    val mediaType: String,
    val mediaKey: String,
) {
    var latestCompletedAtMs: Long? = null
    val completedDates = HashSet<LocalDate>()
    val episodeProgressYears = HashSet<Int>()
    var maxSeason: Int? = null
    var maxEpisode: Int? = null

    fun recordCompleted(
        stoppedAtMs: Long,
        date: LocalDate,
    ) {
        val existing = latestCompletedAtMs
        if (existing == null || stoppedAtMs > existing) {
            latestCompletedAtMs = stoppedAtMs
        }
        completedDates += date
    }

    fun recordEpisodeProgress(
        year: Int,
        season: Int,
        episode: Int,
    ) {
        episodeProgressYears += year
        val prevS = maxSeason
        val prevE = maxEpisode
        val isNewer = prevS == null || prevE == null || season > prevS || (season == prevS && episode > prevE)
        if (isNewer) {
            maxSeason = season
            maxEpisode = episode
        }
    }

    fun build(): PriorTitlePatternSummary =
        PriorTitlePatternSummary(
            mediaType = mediaType,
            mediaKey = mediaKey,
            latestCompletedAtMs = latestCompletedAtMs,
            completedDates = completedDates,
            episodeProgressYears = episodeProgressYears,
            maxSeason = maxSeason,
            maxEpisode = maxEpisode,
        )
}

private fun isPriorPostgres(jdbc: Connection): Boolean =
    jdbc.metaData.databaseProductName.equals("PostgreSQL", ignoreCase = true)

private fun priorBigintCast(isPg: Boolean): String = if (isPg) "::bigint" else ""

private fun priorWatchedTrueSql(isPg: Boolean): String = if (isPg) "TRUE" else "1"

private fun priorSanitizedSecSql(isPg: Boolean): String =
    if (isPg) {
        "CASE WHEN ph.watched_duration_sec <= 0 THEN 0::bigint " +
            "WHEN m.duration_ms > 0 THEN LEAST(" +
            "ph.watched_duration_sec::bigint, ((m.duration_ms - 1) / $SANITIZED_DURATION_MILLIS_DIVISOR) + 1) " +
            "ELSE LEAST(ph.watched_duration_sec::bigint, $LEGACY_DURATION_CAP_SEC::bigint) END"
    } else {
        "CASE WHEN ph.watched_duration_sec <= 0 THEN 0 " +
            "WHEN m.duration_ms > 0 THEN MIN(" +
            "ph.watched_duration_sec, ((m.duration_ms - 1) / $SANITIZED_DURATION_MILLIS_DIVISOR) + 1) " +
            "ELSE MIN(ph.watched_duration_sec, $LEGACY_DURATION_CAP_SEC) END"
    }

/**
 * Aggregates prior-year personal history (`stopped_at_ms < beforeMs`) directly in SQL for Wrapped
 * multi-year pattern detectors without hydrating full `List<PriorMediaPlayRow>` into JVM heap.
 */
@Suppress("LongParameterList")
internal fun queryPersonalPriorHistorySummaryForPatterns(
    tx: JdbcTransaction,
    userIds: Set<String>,
    beforeMs: Long,
    timeZone: ZoneId,
    candidateMovieKeys: Set<String>,
    candidateShowKeys: Set<String>,
    includePriorGenresFromCache: Boolean,
): PriorHistoryPatternSummary {
    if (userIds.isEmpty()) return PriorHistoryPatternSummary.EMPTY
    val jdbc = tx.connection.connection as Connection
    val isPg = isPriorPostgres(jdbc)
    val scope = StatsQueryScope(serverId = null, userIds = userIds, fromMs = null, toMs = beforeMs - 1L)

    val scalars = queryPriorScalarStats(jdbc, isPg, scope)
    if (scalars.totalPlayCount <= 0L) return PriorHistoryPatternSummary.EMPTY

    val watchSecByYear = queryPriorWatchSecByLocalYear(jdbc, isPg, scope, scalars, timeZone)
    val titleBuilders = HashMap<String, SqlPriorTitleAccumulator>()
    if (candidateMovieKeys.isNotEmpty()) {
        foldPriorCandidateMovies(jdbc, isPg, scope, timeZone, candidateMovieKeys, titleBuilders)
    }
    if (candidateShowKeys.isNotEmpty()) {
        foldPriorCandidateShows(jdbc, isPg, scope, timeZone, candidateShowKeys, titleBuilders)
    }
    val priorGenres =
        if (includePriorGenresFromCache) {
            queryPriorGenresByTitle(jdbc, isPg, scope)
        } else {
            emptyMap()
        }

    return PriorHistoryPatternSummary(
        hasAnyPriorPlays = true,
        completedMovieCount = scalars.completedMovieCount,
        completedEpisodeCount = scalars.completedEpisodeCount,
        totalWatchedDurationSec = scalars.totalWatchedDurationSec,
        watchedDurationSecByYear = watchSecByYear,
        titlesByKey = titleBuilders.mapValues { (_, b) -> b.build() },
        priorGenresByTitle = priorGenres,
    )
}

private fun queryPriorScalarStats(
    jdbc: Connection,
    isPg: Boolean,
    scope: StatsQueryScope,
): PriorScalarStats {
    val cast = priorBigintCast(isPg)
    val watchedTrue = priorWatchedTrueSql(isPg)
    val sanitizedSec = priorSanitizedSecSql(isPg)
    val clauses = mutableListOf<String>()
    val params = mutableListOf<Any>()
    appendHistoryScopeClauses(clauses, params, scope, prefix = SqlColumnPrefix.PH)
    val whereSql = "WHERE ${clauses.joinToString(" AND ")}"
    val sql =
        """
        SELECT COUNT(*)$cast,
               COALESCE(SUM(CASE WHEN ph.is_watched = $watchedTrue AND LOWER(m.media_type) = 'movie' THEN 1 ELSE 0 END)$cast, 0),
               COALESCE(SUM(CASE WHEN ph.is_watched = $watchedTrue AND LOWER(m.media_type) = 'episode' THEN 1 ELSE 0 END)$cast, 0),
               COALESCE(SUM(CASE WHEN LOWER(TRIM(m.media_type)) NOT IN ('track', 'live_tv') THEN $sanitizedSec ELSE 0 END)$cast, 0),
               MIN(CASE WHEN LOWER(TRIM(m.media_type)) NOT IN ('track', 'live_tv') THEN ph.stopped_at_ms END),
               MAX(CASE WHEN LOWER(TRIM(m.media_type)) NOT IN ('track', 'live_tv') THEN ph.stopped_at_ms END)
        FROM playback_history ph
        JOIN history_media_dim m ON m.id = ph.media_dim_id
        $whereSql
        """.trimIndent()
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            if (!rs.next()) return PriorScalarStats(0L, 0, 0, 0L, null, null)
            return PriorScalarStats(
                totalPlayCount = rs.getLong(1),
                completedMovieCount = rs.getLong(2).toInt(),
                completedEpisodeCount = rs.getLong(3).toInt(),
                totalWatchedDurationSec = rs.getLong(4),
                minNonMusicStoppedAtMs = rs.getObject(5)?.let { (it as Number).toLong() },
                maxNonMusicStoppedAtMs = rs.getObject(6)?.let { (it as Number).toLong() },
            )
        }
    }
}

private fun queryPriorWatchSecByLocalYear(
    jdbc: Connection,
    isPg: Boolean,
    scope: StatsQueryScope,
    scalars: PriorScalarStats,
    timeZone: ZoneId,
): Map<Int, Long> {
    val minMs = scalars.minNonMusicStoppedAtMs ?: return emptyMap()
    val maxMs = scalars.maxNonMusicStoppedAtMs ?: return emptyMap()
    val minYear = Instant.ofEpochMilli(minMs).atZone(timeZone).year
    val maxYear = Instant.ofEpochMilli(maxMs).atZone(timeZone).year
    if (minYear == maxYear) {
        return if (scalars.totalWatchedDurationSec > 0L) mapOf(minYear to scalars.totalWatchedDurationSec) else emptyMap()
    }

    val cast = priorBigintCast(isPg)
    val sanitizedSec = priorSanitizedSecSql(isPg)
    val clauses = mutableListOf("LOWER(TRIM(m.media_type)) NOT IN ('track', 'live_tv')")
    val params = mutableListOf<Any>()
    appendHistoryScopeClauses(clauses, params, scope, prefix = SqlColumnPrefix.PH)
    val whereSql = "WHERE ${clauses.joinToString(" AND ")}"

    return if (maxYear - minYear <= MAX_INLINE_YEAR_CASE_SPAN) {
        queryPriorWatchSecByInlineCase(jdbc, cast, sanitizedSec, whereSql, params, minYear, maxYear, timeZone)
    } else {
        streamPriorWatchSecByYear(jdbc, sanitizedSec, whereSql, params, timeZone)
    }
}

@Suppress("LongParameterList")
private fun queryPriorWatchSecByInlineCase(
    jdbc: Connection,
    cast: String,
    sanitizedSec: String,
    whereSql: String,
    params: List<Any>,
    minYear: Int,
    maxYear: Int,
    timeZone: ZoneId,
): Map<Int, Long> {
    val caseParams = mutableListOf<Any>()
    val caseSql =
        buildString {
            append("CASE ")
            for (year in minYear until maxYear) {
                val nextYearStartMs = LocalDate.of(year + 1, 1, 1).atStartOfDay(timeZone).toInstant().toEpochMilli()
                append("WHEN ph.stopped_at_ms < ? THEN ? ")
                caseParams += nextYearStartMs
                caseParams += year
            }
            append("ELSE ? END")
            caseParams += maxYear
        }
    val sql =
        """
        SELECT $caseSql AS local_year,
               COALESCE(SUM($sanitizedSec)$cast, 0) AS total_sec
        FROM playback_history ph
        JOIN history_media_dim m ON m.id = ph.media_dim_id
        $whereSql
        GROUP BY local_year
        """.trimIndent()
    val result = HashMap<Int, Long>(maxYear - minYear + 1)
    jdbc.prepareStatement(sql).use { stmt ->
        val nextIdx = bindParams(stmt, caseParams, startIndex = 1)
        bindParams(stmt, params, startIndex = nextIdx)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val year = rs.getInt(1)
                val sec = rs.getLong(2)
                if (sec > 0L) result[year] = sec
            }
        }
    }
    return result
}

private fun streamPriorWatchSecByYear(
    jdbc: Connection,
    sanitizedSec: String,
    whereSql: String,
    params: List<Any>,
    timeZone: ZoneId,
): Map<Int, Long> {
    val sql =
        """
        SELECT ph.stopped_at_ms, $sanitizedSec
        FROM playback_history ph
        JOIN history_media_dim m ON m.id = ph.media_dim_id
        $whereSql
        """.trimIndent()
    val result = HashMap<Int, Long>()
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val sec = rs.getLong(2)
                if (sec <= 0L) continue
                val year = Instant.ofEpochMilli(rs.getLong(1)).atZone(timeZone).year
                result[year] = (result[year] ?: 0L) + sec
            }
        }
    }
    return result
}

@Suppress("LongParameterList")
private fun foldPriorCandidateMovies(
    jdbc: Connection,
    isPg: Boolean,
    scope: StatsQueryScope,
    timeZone: ZoneId,
    candidateMovieKeys: Set<String>,
    titleBuilders: MutableMap<String, SqlPriorTitleAccumulator>,
) {
    val dimIdToMovieKey = resolveCandidateMovieDimIds(jdbc, isPg, candidateMovieKeys)
    if (dimIdToMovieKey.isEmpty()) return
    val watchedTrue = priorWatchedTrueSql(isPg)

    if (dimIdToMovieKey.size <= PRIOR_DIM_IN_LIST_SCAN_THRESHOLD) {
        for (chunk in dimIdToMovieKey.keys.chunked(PRIOR_DIM_LOOKUP_CHUNK_SIZE)) {
            val clauses =
                mutableListOf(
                    "ph.is_watched = $watchedTrue",
                    "ph.media_dim_id IN (${chunk.joinToString(",") { "?" }})",
                )
            val params = ArrayList<Any>(chunk.size + 4)
            params.addAll(chunk)
            appendHistoryScopeClauses(clauses, params, scope, prefix = SqlColumnPrefix.PH)
            val sql = "SELECT ph.media_dim_id, ph.stopped_at_ms FROM playback_history ph WHERE ${clauses.joinToString(" AND ")}"
            streamCandidateMovieRows(jdbc, sql, params, timeZone, dimIdToMovieKey, titleBuilders)
        }
    } else {
        val clauses = mutableListOf("ph.is_watched = $watchedTrue")
        val params = mutableListOf<Any>()
        appendHistoryScopeClauses(clauses, params, scope, prefix = SqlColumnPrefix.PH)
        val sql = "SELECT ph.media_dim_id, ph.stopped_at_ms FROM playback_history ph WHERE ${clauses.joinToString(" AND ")}"
        streamCandidateMovieRows(jdbc, sql, params, timeZone, dimIdToMovieKey, titleBuilders)
    }
}

@Suppress("LongParameterList")
private fun streamCandidateMovieRows(
    jdbc: Connection,
    sql: String,
    params: List<Any>,
    timeZone: ZoneId,
    dimIdToMovieKey: Map<Long, String>,
    titleBuilders: MutableMap<String, SqlPriorTitleAccumulator>,
) {
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val movieKey = dimIdToMovieKey[rs.getLong(1)] ?: continue
                val stoppedAtMs = rs.getLong(2)
                val date = Instant.ofEpochMilli(stoppedAtMs).atZone(timeZone).toLocalDate()
                titleBuilders
                    .getOrPut("movie:$movieKey") { SqlPriorTitleAccumulator("movie", movieKey) }
                    .recordCompleted(stoppedAtMs, date)
            }
        }
    }
}

private fun resolveCandidateMovieDimIds(
    jdbc: Connection,
    isPg: Boolean,
    candidateMovieKeys: Set<String>,
): Map<Long, String> {
    val asciiKeys = ArrayList<Pair<String, Pair<String, Int?>>>()
    val fallbackKeys = LinkedHashSet<String>()
    for (key in candidateMovieKeys) {
        val parsed = parseMovieKey(key)
        if (parsed.first.all { it.code <= PRIOR_ASCII_MAX }) asciiKeys += key to parsed else fallbackKeys += key
    }

    val dimIdToKey = HashMap<Long, String>()
    if (asciiKeys.isNotEmpty()) {
        val foundKeys =
            if (isPg) {
                collectCandidateMovieDimIdsPg(jdbc, asciiKeys, dimIdToKey)
            } else {
                collectCandidateMovieDimIdsSqlite(jdbc, asciiKeys, dimIdToKey)
            }
        asciiKeys.map { it.first }.filterTo(fallbackKeys) { it !in foundKeys }
    }

    if (fallbackKeys.isNotEmpty()) {
        collectFallbackCandidateMovieDimIds(jdbc, fallbackKeys, dimIdToKey)
    }
    return dimIdToKey
}

private fun collectCandidateMovieDimIdsPg(
    jdbc: Connection,
    asciiKeys: List<Pair<String, Pair<String, Int?>>>,
    dimIdToKey: MutableMap<Long, String>,
): Set<String> {
    val sql =
        """
        SELECT k.media_key, m.id
        FROM UNNEST(?::text[], ?::text[], ?::int[]) AS k(media_key, norm_title, norm_year)
        JOIN history_media_dim m
          ON LOWER(m.media_type) = 'movie'
         AND LOWER(TRIM(m.title)) = k.norm_title
         AND COALESCE(m.year, 0) = k.norm_year
        """.trimIndent()
    val foundKeys = HashSet<String>()
    val keysArr = jdbc.createArrayOf("text", asciiKeys.map { it.first }.toTypedArray())
    val titlesArr = jdbc.createArrayOf("text", asciiKeys.map { it.second.first }.toTypedArray())
    val yearsArr = jdbc.createArrayOf("int4", asciiKeys.map { it.second.second ?: 0 }.toTypedArray())
    try {
        jdbc.prepareStatement(sql).use { stmt ->
            stmt.setArray(1, keysArr)
            stmt.setArray(2, titlesArr)
            stmt.setArray(3, yearsArr)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    val key = rs.getString(1)
                    dimIdToKey[rs.getLong(2)] = key
                    foundKeys += key
                }
            }
        }
    } finally {
        keysArr.free()
        titlesArr.free()
        yearsArr.free()
    }
    return foundKeys
}

private fun collectCandidateMovieDimIdsSqlite(
    jdbc: Connection,
    asciiKeys: List<Pair<String, Pair<String, Int?>>>,
    dimIdToKey: MutableMap<Long, String>,
): Set<String> {
    val sql =
        "SELECT id FROM history_media_dim " +
            "WHERE LOWER(media_type) = 'movie' AND LOWER(TRIM(title)) = ? AND COALESCE(year, 0) = ?"
    val foundKeys = HashSet<String>()
    jdbc.prepareStatement(sql).use { stmt ->
        for ((key, parsed) in asciiKeys) {
            stmt.setString(1, parsed.first)
            stmt.setInt(2, parsed.second ?: 0)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    dimIdToKey[rs.getLong(1)] = key
                    foundKeys += key
                }
            }
        }
    }
    return foundKeys
}

private fun collectFallbackCandidateMovieDimIds(
    jdbc: Connection,
    fallbackKeys: Set<String>,
    dimIdToKey: MutableMap<Long, String>,
) {
    val sql = "SELECT id, title, year FROM history_media_dim WHERE LOWER(media_type) = 'movie'"
    jdbc.prepareStatement(sql).use { stmt ->
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val year = rs.getObject(3)?.let { (it as Number).toInt() }
                val key = normalizeMovieKey(rs.getString(2), year)
                if (key in fallbackKeys) {
                    dimIdToKey[rs.getLong(1)] = key
                }
            }
        }
    }
}

@Suppress("LongParameterList")
private fun foldPriorCandidateShows(
    jdbc: Connection,
    isPg: Boolean,
    scope: StatsQueryScope,
    timeZone: ZoneId,
    candidateShowKeys: Set<String>,
    titleBuilders: MutableMap<String, SqlPriorTitleAccumulator>,
) {
    val dimIdToShow = resolveCandidateShowDimIds(jdbc, isPg, candidateShowKeys)
    if (dimIdToShow.isEmpty()) return

    if (dimIdToShow.size <= PRIOR_DIM_IN_LIST_SCAN_THRESHOLD) {
        for (chunk in dimIdToShow.keys.chunked(PRIOR_DIM_LOOKUP_CHUNK_SIZE)) {
            val clauses = mutableListOf("ph.media_dim_id IN (${chunk.joinToString(",") { "?" }})")
            val params = ArrayList<Any>(chunk.size + 4)
            params.addAll(chunk)
            appendHistoryScopeClauses(clauses, params, scope, prefix = SqlColumnPrefix.PH)
            val sql =
                "SELECT ph.media_dim_id, ph.stopped_at_ms, ph.is_watched " +
                    "FROM playback_history ph WHERE ${clauses.joinToString(" AND ")}"
            streamCandidateShowRows(jdbc, sql, params, timeZone, dimIdToShow, titleBuilders)
        }
    } else {
        val clauses = mutableListOf<String>()
        val params = mutableListOf<Any>()
        appendHistoryScopeClauses(clauses, params, scope, prefix = SqlColumnPrefix.PH)
        val sql =
            "SELECT ph.media_dim_id, ph.stopped_at_ms, ph.is_watched " +
                "FROM playback_history ph WHERE ${clauses.joinToString(" AND ")}"
        streamCandidateShowRows(jdbc, sql, params, timeZone, dimIdToShow, titleBuilders)
    }
}

@Suppress("LongParameterList")
private fun streamCandidateShowRows(
    jdbc: Connection,
    sql: String,
    params: List<Any>,
    timeZone: ZoneId,
    dimIdToShow: Map<Long, ShowDimEpisodeInfo>,
    titleBuilders: MutableMap<String, SqlPriorTitleAccumulator>,
) {
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val info = dimIdToShow[rs.getLong(1)] ?: continue
                val stoppedAtMs = rs.getLong(2)
                val isWatched = rs.getBoolean(3)
                val season = info.season
                val episode = info.episode
                val validProgress = season != null && episode != null && season >= 0 && episode >= 0
                if (!isWatched && !validProgress) continue
                val date = Instant.ofEpochMilli(stoppedAtMs).atZone(timeZone).toLocalDate()
                val builder = titleBuilders.getOrPut("show:${info.showKey}") { SqlPriorTitleAccumulator("show", info.showKey) }
                if (isWatched) {
                    builder.recordCompleted(stoppedAtMs, date)
                }
                if (validProgress) {
                    builder.recordEpisodeProgress(date.year, season, episode)
                }
            }
        }
    }
}

private fun resolveCandidateShowDimIds(
    jdbc: Connection,
    isPg: Boolean,
    candidateShowKeys: Set<String>,
): Map<Long, ShowDimEpisodeInfo> {
    val asciiKeys = ArrayList<String>()
    val fallbackKeys = LinkedHashSet<String>()
    for (key in candidateShowKeys) {
        if (key.all { it.code <= PRIOR_ASCII_MAX }) asciiKeys += key else fallbackKeys += key
    }

    val dimIdToShow = HashMap<Long, ShowDimEpisodeInfo>()
    if (asciiKeys.isNotEmpty()) {
        val foundKeys =
            if (isPg) {
                collectCandidateShowDimIdsPg(jdbc, asciiKeys, dimIdToShow)
            } else {
                collectCandidateShowDimIdsSqlite(jdbc, asciiKeys, dimIdToShow)
            }
        asciiKeys.filterTo(fallbackKeys) { it !in foundKeys }
    }

    if (fallbackKeys.isNotEmpty()) {
        collectFallbackCandidateShowDimIds(jdbc, fallbackKeys, dimIdToShow)
    }
    return dimIdToShow
}

@Suppress("LongParameterList")
private fun readCandidateShowDimRow(
    rs: java.sql.ResultSet,
    showKey: String,
    idCol: Int,
    seasonCol: Int,
    episodeCol: Int,
    dimIdToShow: MutableMap<Long, ShowDimEpisodeInfo>,
) {
    val season = rs.getObject(seasonCol)?.let { (it as Number).toInt() }
    val episode = rs.getObject(episodeCol)?.let { (it as Number).toInt() }
    dimIdToShow[rs.getLong(idCol)] = ShowDimEpisodeInfo(showKey, season, episode)
}

private fun collectCandidateShowDimIdsPg(
    jdbc: Connection,
    asciiKeys: List<String>,
    dimIdToShow: MutableMap<Long, ShowDimEpisodeInfo>,
): Set<String> {
    val sql =
        """
        SELECT k.show_key, m.id, m.parent_index, m.media_index
        FROM UNNEST(?::text[]) AS k(show_key)
        JOIN history_media_dim m
          ON LOWER(m.media_type) = 'episode'
         AND $PRIOR_SHOW_KEY_SQL_EXPR = k.show_key
        """.trimIndent()
    val foundKeys = HashSet<String>()
    val keysArr = jdbc.createArrayOf("text", asciiKeys.toTypedArray())
    try {
        jdbc.prepareStatement(sql).use { stmt ->
            stmt.setArray(1, keysArr)
            readKeyedShowDimRows(stmt, dimIdToShow, foundKeys)
        }
    } finally {
        keysArr.free()
    }
    return foundKeys
}

private fun readKeyedShowDimRows(
    stmt: java.sql.PreparedStatement,
    dimIdToShow: MutableMap<Long, ShowDimEpisodeInfo>,
    foundKeys: MutableSet<String>,
) {
    stmt.executeQuery().use { rs ->
        while (rs.next()) {
            val key = rs.getString(1)
            readCandidateShowDimRow(rs, key, idCol = 2, seasonCol = 3, episodeCol = 4, dimIdToShow)
            foundKeys += key
        }
    }
}

private fun collectCandidateShowDimIdsSqlite(
    jdbc: Connection,
    asciiKeys: List<String>,
    dimIdToShow: MutableMap<Long, ShowDimEpisodeInfo>,
): Set<String> {
    val sql =
        "SELECT id, parent_index, media_index FROM history_media_dim " +
            "WHERE LOWER(media_type) = 'episode' AND $PRIOR_SHOW_KEY_SQL_EXPR = ?"
    val foundKeys = HashSet<String>()
    jdbc.prepareStatement(sql).use { stmt ->
        for (showKey in asciiKeys) {
            stmt.setString(1, showKey)
            readShowDimRowsForKey(stmt, showKey, dimIdToShow, foundKeys)
        }
    }
    return foundKeys
}

private fun readShowDimRowsForKey(
    stmt: java.sql.PreparedStatement,
    showKey: String,
    dimIdToShow: MutableMap<Long, ShowDimEpisodeInfo>,
    foundKeys: MutableSet<String>,
) {
    stmt.executeQuery().use { rs ->
        while (rs.next()) {
            readCandidateShowDimRow(rs, showKey, idCol = 1, seasonCol = 2, episodeCol = 3, dimIdToShow)
            foundKeys += showKey
        }
    }
}

private fun collectFallbackCandidateShowDimIds(
    jdbc: Connection,
    fallbackKeys: Set<String>,
    dimIdToShow: MutableMap<Long, ShowDimEpisodeInfo>,
) {
    val sql =
        "SELECT id, title, grandparent_title, parent_index, media_index " +
            "FROM history_media_dim WHERE LOWER(media_type) = 'episode'"
    jdbc.prepareStatement(sql).use { stmt ->
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val showKey = normalizeShowKey(rs.getString(3), rs.getString(2))
                if (showKey !in fallbackKeys) continue
                readCandidateShowDimRow(rs, showKey, idCol = 1, seasonCol = 4, episodeCol = 5, dimIdToShow)
            }
        }
    }
}

private fun queryPriorGenresByTitle(
    jdbc: Connection,
    isPg: Boolean,
    scope: StatsQueryScope,
): Map<String, List<String>> {
    val watchedTrue = priorWatchedTrueSql(isPg)
    val gpHasEnriched =
        "((mic_gp.genres_json IS NOT NULL AND mic_gp.genres_json NOT IN ('', '[]')) " +
            "OR (mic_gp.directors_json IS NOT NULL AND mic_gp.directors_json NOT IN ('', '[]')) " +
            "OR (mic_gp.cast_json IS NOT NULL AND mic_gp.cast_json NOT IN ('', '[]')) " +
            "OR (mic_gp.studio IS NOT NULL AND TRIM(mic_gp.studio) <> ''))"
    val resolvedGenresExpr =
        "CASE WHEN LOWER(m.media_type) = 'episode' AND $gpHasEnriched THEN mic_gp.genres_json ELSE mic.genres_json END"
    val clauses =
        mutableListOf(
            "ph.is_watched = $watchedTrue",
            "LOWER(m.media_type) IN ('movie', 'episode')",
            "COALESCE($resolvedGenresExpr, '') NOT IN ('', '[]')",
        )
    val params = mutableListOf<Any>()
    appendHistoryScopeClauses(clauses, params, scope, prefix = SqlColumnPrefix.PH)
    val whereSql = "WHERE ${clauses.joinToString(" AND ")}"
    val sql =
        """
        SELECT LOWER(m.media_type),
               CASE WHEN LOWER(m.media_type) = 'episode'
                    THEN COALESCE(NULLIF(TRIM(m.grandparent_title), ''), TRIM(m.title))
                    ELSE m.title END AS title_raw,
               CASE WHEN LOWER(m.media_type) = 'movie' THEN m.year ELSE NULL END AS movie_year,
               $resolvedGenresExpr AS genres_json,
               MIN(ph.stopped_at_ms) AS first_stopped_at_ms,
               MIN(ph.id) AS first_play_id
        FROM playback_history ph
        JOIN history_media_dim m ON m.id = ph.media_dim_id
        LEFT JOIN media_items_cache mic
               ON mic.server_id = ph.server_id
              AND mic.rating_key = ph.rating_key
        LEFT JOIN media_items_cache mic_gp
               ON LOWER(m.media_type) = 'episode'
              AND mic.grandparent_rating_key IS NOT NULL
              AND TRIM(mic.grandparent_rating_key) <> ''
              AND mic_gp.server_id = ph.server_id
              AND mic_gp.rating_key = TRIM(mic.grandparent_rating_key)
        $whereSql
        GROUP BY 1, 2, 3, 4
        ORDER BY first_stopped_at_ms ASC, first_play_id ASC
        """.trimIndent()
    val result = LinkedHashMap<String, List<String>>()
    jdbc.prepareStatement(sql).use { stmt ->
        bindParams(stmt, params, startIndex = 1)
        stmt.executeQuery().use { rs ->
            while (rs.next()) {
                val mediaType = rs.getString(1)
                val titleRaw = rs.getString(2)
                val year = rs.getObject(3)?.let { (it as Number).toInt() }
                val genresJson = rs.getString(4) ?: continue
                val titleKey =
                    if (mediaType == "movie") {
                        "movie:${normalizeMovieKey(titleRaw, year)}"
                    } else {
                        "show:${titleRaw.trim().lowercase()}"
                    }
                if (titleKey in result) continue
                val cleaned = decodePriorGenresJson(genresJson)
                if (cleaned.isNotEmpty()) {
                    result[titleKey] = cleaned
                }
            }
        }
    }
    return result
}

private fun decodePriorGenresJson(rawJson: String): List<String> =
    runCatching {
        MiruJson
            .decodeFromString<List<String>>(rawJson)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
    }.getOrDefault(emptyList())
