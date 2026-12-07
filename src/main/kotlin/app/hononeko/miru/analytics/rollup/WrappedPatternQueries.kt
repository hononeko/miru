package app.hononeko.miru.analytics.rollup

import app.hononeko.miru.persistence.model.PersonalPatternPlayRow
import app.hononeko.miru.persistence.model.PriorMediaPlayRow
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.Connection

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
 * Fetches all personal plays (movies, episodes, etc.) across all linked servers for a wrapped year,
 * left-joining `media_items_cache` for arrival timestamps and file sizes.
 */
internal fun queryPersonalPlaysForPatterns(
    tx: JdbcTransaction,
    userIds: Set<String>,
    fromMs: Long,
    toMs: Long,
): List<PersonalPatternPlayRow> {
    if (userIds.isEmpty() || fromMs > toMs) return emptyList()
    val jdbc = tx.connection.connection as Connection
    val clauses = mutableListOf<String>()
    val params = mutableListOf<Any>()
    appendHistoryScopeClauses(
        clauses = clauses,
        params = params,
        scope = StatsQueryScope(serverId = null, userIds = userIds, fromMs = fromMs, toMs = toMs),
        prefix = "ph.",
    )
    val whereSql = "WHERE ${clauses.joinToString(" AND ")}"
    val sql =
        """
        SELECT ph.server_id,
               CASE WHEN ph.media_dim_id IS NOT NULL THEN m.rating_key ELSE ph.rating_key END,
               CASE WHEN ph.media_dim_id IS NOT NULL THEN m.media_type ELSE ph.media_type END,
               CASE WHEN ph.media_dim_id IS NOT NULL THEN m.title ELSE ph.title END,
               CASE WHEN ph.media_dim_id IS NOT NULL THEN m.parent_title ELSE ph.parent_title END,
               CASE WHEN ph.media_dim_id IS NOT NULL THEN m.grandparent_title ELSE ph.grandparent_title END,
               CASE WHEN ph.media_dim_id IS NOT NULL THEN m.parent_index ELSE ph.parent_index END,
               CASE WHEN ph.media_dim_id IS NOT NULL THEN m.media_index ELSE ph.media_index END,
               CASE WHEN ph.media_dim_id IS NOT NULL THEN m.year ELSE ph.year END,
               CASE WHEN ph.media_dim_id IS NOT NULL THEN m.thumb_path ELSE ph.thumb_path END,
               CASE WHEN ph.media_dim_id IS NOT NULL THEN m.duration_ms ELSE ph.duration_ms END,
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
               CASE WHEN ph.stream_profile_dim_id IS NOT NULL THEN s.video_resolution ELSE ph.video_resolution END,
               CASE WHEN ph.device_dim_id IS NOT NULL THEN d.player_platform ELSE ph.player_platform END,
               CASE WHEN ph.device_dim_id IS NOT NULL THEN d.player_name ELSE ph.player_name END,
               ph.location,
               CASE WHEN ph.device_dim_id IS NOT NULL THEN d.player_product ELSE ph.player_product END
        FROM playback_history ph
        LEFT JOIN history_media_dim m ON m.id = ph.media_dim_id
        LEFT JOIN history_device_dim d ON d.id = ph.device_dim_id
        LEFT JOIN history_stream_profile_dim s ON s.id = ph.stream_profile_dim_id
        LEFT JOIN media_items_cache mic
               ON mic.server_id = ph.server_id
              AND mic.rating_key = ph.rating_key
        $whereSql
        ORDER BY ph.stopped_at_ms ASC, ph.id ASC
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
        prefix = "ph.",
    )
    val whereSql = "WHERE ${clauses.joinToString(" AND ")}"
    val sql =
        """
        SELECT CASE WHEN ph.media_dim_id IS NOT NULL THEN m.media_type ELSE ph.media_type END,
               CASE WHEN ph.media_dim_id IS NOT NULL THEN m.title ELSE ph.title END,
               CASE WHEN ph.media_dim_id IS NOT NULL THEN m.grandparent_title ELSE ph.grandparent_title END,
               CASE WHEN ph.media_dim_id IS NOT NULL THEN m.year ELSE ph.year END,
               CASE WHEN ph.media_dim_id IS NOT NULL THEN m.parent_index ELSE ph.parent_index END,
               CASE WHEN ph.media_dim_id IS NOT NULL THEN m.media_index ELSE ph.media_index END,
               CASE WHEN ph.media_dim_id IS NOT NULL THEN m.duration_ms ELSE ph.duration_ms END,
               ph.watched_duration_sec,
               ph.is_watched,
               ph.stopped_at_ms,
               ph.server_id,
               CASE WHEN ph.media_dim_id IS NOT NULL THEN m.rating_key ELSE ph.rating_key END,
               mic.grandparent_rating_key
        FROM playback_history ph
        LEFT JOIN history_media_dim m ON m.id = ph.media_dim_id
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
