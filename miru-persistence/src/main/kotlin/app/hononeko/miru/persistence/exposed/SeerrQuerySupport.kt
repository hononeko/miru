package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.integration.ExternalMediaType
import app.hononeko.miru.persistence.SqlDialectOps
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction

internal const val SEERR_QUERY_CHUNK_SIZE = 400
internal const val SEERR_RES_RANK_4K = 2160
internal const val SEERR_RES_RANK_1440 = 1440
internal const val SEERR_RES_RANK_1080 = 1080
internal const val SEERR_RES_RANK_720 = 720
internal const val SEERR_RES_RANK_480 = 480

/**
 * Shared live media footprint resolved from `media_entity_keys` + `media_items_cache`
 * for both Seerr Zombie Request Detection (MRU-165) and Request-to-Play Funnel Analytics (MRU-167).
 */
internal data class SeerrLiveMediaFootprint(
    val entityId: Long,
    val serverId: String,
    val ratingKey: String,
    val sectionKey: String? = null,
    val title: String?,
    val year: Int?,
    val thumbPath: String?,
    val fileSizeBytes: Long?,
    val videoResolution: String?,
    val resolutionRank: Int?,
    val minAddedAtMs: Long,
    val episodeCount: Int?,
)

/**
 * Shared media-target selection descriptor for a cached Seerr request row.
 */
internal interface SeerrMediaRequestDescriptor {
    val mediaType: ExternalMediaType
    val is4k: Boolean
    val ratingKey: String?
    val ratingKey4k: String?
    val jellyfinMediaId: String?
    val jellyfinMediaId4k: String?
    val entityLiveServerId: String?

    fun preferredRatingKeys(): Set<String> {
        val raw =
            if (is4k) {
                listOfNotNull(ratingKey4k, jellyfinMediaId4k)
            } else {
                listOfNotNull(ratingKey, jellyfinMediaId)
            }
        return raw.toSet()
    }
}

internal fun canonicalSeerrRequesterKey(
    effectiveAccountId: String?,
    miruUserId: String?,
    seerrUserId: Long?,
): String =
    when {
        effectiveAccountId != null -> "account:$effectiveAccountId"
        miruUserId != null -> "user:$miruUserId"
        seerrUserId != null -> "seerr:$seerrUserId"
        else -> "unknown"
    }

internal fun resolveSeerrRequesterMediaUserIds(
    miruUserId: String?,
    effectiveAccountId: String?,
    mediaUserIdsByAccount: Map<String, Set<String>>,
): Set<String> {
    val ids = LinkedHashSet<String>()
    miruUserId?.let { ids += it }
    effectiveAccountId?.let { accountId ->
        mediaUserIdsByAccount[accountId]?.let { ids.addAll(it) }
    }
    return ids
}

internal fun JdbcTransaction.loadSeerrLiveFootprints(
    movieEntityIds: List<Long>,
    showEntityIds: List<Long>,
    serverId: String?,
    dialect: SqlDialectOps,
): Map<Long, List<SeerrLiveMediaFootprint>> {
    val result = HashMap<Long, MutableList<SeerrLiveMediaFootprint>>()
    if (movieEntityIds.isNotEmpty()) {
        loadSeerrLiveMovieFootprints(movieEntityIds, serverId, dialect, result)
    }
    if (showEntityIds.isNotEmpty()) {
        loadSeerrLiveShowFootprints(showEntityIds, serverId, dialect, result)
    }
    return result
}

private fun JdbcTransaction.loadSeerrLiveMovieFootprints(
    entityIds: List<Long>,
    serverId: String?,
    dialect: SqlDialectOps,
    out: MutableMap<Long, MutableList<SeerrLiveMediaFootprint>>,
) {
    val trueLiteral = dialect.trueLiteral
    val normalizedServerId = serverId?.trim()?.takeIf(String::isNotEmpty)
    for (chunk in entityIds.chunked(SEERR_QUERY_CHUNK_SIZE)) {
        val placeholders = chunk.joinToString(",") { "?" }
        val args = ArrayList<Pair<IColumnType<*>, Any?>>(chunk.size + 1)
        chunk.forEach { args += LongColumnType() to it }
        val serverClause =
            normalizedServerId?.let {
                args += TextColumnType() to it
                "AND m.server_id = ?"
            }.orEmpty()
        val sql =
            """
            SELECT
                mek.entity_id,
                m.server_id,
                m.rating_key,
                m.section_key,
                m.title,
                m.year,
                m.thumb_path,
                mek.thumb_path AS key_thumb_path,
                m.file_size_bytes,
                m.video_resolution,
                ${seerrResolutionRankSql("m.video_resolution")} AS res_rank,
                m.added_at_ms
            FROM media_entity_keys mek
            JOIN media_items_cache m
                ON m.server_id = mek.server_id AND m.rating_key = mek.rating_key
            WHERE mek.entity_id IN ($placeholders)
              AND mek.is_live = $trueLiteral
              $serverClause
              AND NOT EXISTS (
                  SELECT 1 FROM server_excluded_libraries ex
                  WHERE ex.server_id = m.server_id AND ex.section_key = m.section_key
              )
            """.trimIndent()
        exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
            while (rs.next()) {
                val entityId = rs.getLong("entity_id")
                val rawSize = (rs.getObject("file_size_bytes") as? Number)?.toLong()?.takeIf { it > 0L }
                val resRank = (rs.getObject("res_rank") as? Number)?.toInt()
                val rawResolution = rs.getString("video_resolution")?.trim()?.takeIf(String::isNotEmpty)
                out.getOrPut(entityId) { mutableListOf() } +=
                    SeerrLiveMediaFootprint(
                        entityId = entityId,
                        serverId = rs.getString("server_id"),
                        ratingKey = rs.getString("rating_key"),
                        sectionKey = rs.getString("section_key")?.trim()?.takeIf(String::isNotEmpty),
                        title = rs.getString("title")?.trim()?.takeIf(String::isNotEmpty),
                        year = (rs.getObject("year") as? Number)?.toInt()?.takeIf { it > 0 },
                        thumbPath =
                            rs.getString("thumb_path")?.trim()?.takeIf(String::isNotEmpty)
                                ?: rs.getString("key_thumb_path")?.trim()?.takeIf(String::isNotEmpty),
                        fileSizeBytes = rawSize,
                        videoResolution = rawResolution ?: seerrRankToResolutionLabel(resRank),
                        resolutionRank = resRank,
                        minAddedAtMs = rs.getLong("added_at_ms"),
                        episodeCount = null,
                    )
            }
        }
    }
}

private fun JdbcTransaction.loadSeerrLiveShowFootprints(
    entityIds: List<Long>,
    serverId: String?,
    dialect: SqlDialectOps,
    out: MutableMap<Long, MutableList<SeerrLiveMediaFootprint>>,
) {
    val trueLiteral = dialect.trueLiteral
    val normalizedServerId = serverId?.trim()?.takeIf(String::isNotEmpty)
    for (chunk in entityIds.chunked(SEERR_QUERY_CHUNK_SIZE)) {
        loadSeerrShowEpisodeFootprintsChunk(chunk, normalizedServerId, trueLiteral, out)
        val missing = chunk.filter { it !in out }
        if (missing.isNotEmpty()) {
            loadSeerrDirectShowFootprintsChunk(missing, normalizedServerId, trueLiteral, out)
        }
    }
}

private fun JdbcTransaction.loadSeerrShowEpisodeFootprintsChunk(
    chunk: List<Long>,
    normalizedServerId: String?,
    trueLiteral: String,
    out: MutableMap<Long, MutableList<SeerrLiveMediaFootprint>>,
) {
    val placeholders = chunk.joinToString(",") { "?" }
    val args = ArrayList<Pair<IColumnType<*>, Any?>>(chunk.size + 1)
    chunk.forEach { args += LongColumnType() to it }
    val serverClause =
        normalizedServerId?.let {
            args += TextColumnType() to it
            "AND mek.server_id = ?"
        }.orEmpty()
    val sql =
        """
        SELECT
            mek.entity_id,
            mek.server_id,
            mek.rating_key AS show_rating_key,
            mek.thumb_path AS key_thumb_path,
            MAX(m.section_key) AS section_key,
            SUM(CASE WHEN m.file_size_bytes > 0 THEN m.file_size_bytes ELSE 0 END) AS sum_size_bytes,
            MAX(CASE WHEN m.file_size_bytes > 0 THEN 1 ELSE 0 END) AS has_size,
            MIN(m.added_at_ms) AS min_added_at_ms,
            MIN(CASE WHEN m.year > 0 THEN m.year ELSE NULL END) AS min_year,
            MAX(${seerrResolutionRankSql("m.video_resolution")}) AS max_res_rank,
            MAX(m.grandparent_title) AS show_title,
            MAX(m.thumb_path) AS item_thumb_path,
            COUNT(*) AS episode_count
        FROM media_entity_keys mek
        JOIN media_items_cache m
            ON m.server_id = mek.server_id AND m.grandparent_rating_key = mek.rating_key
        WHERE mek.entity_id IN ($placeholders)
          AND mek.is_live = $trueLiteral
          $serverClause
          AND NOT EXISTS (
              SELECT 1 FROM server_excluded_libraries ex
              WHERE ex.server_id = m.server_id AND ex.section_key = m.section_key
          )
        GROUP BY mek.entity_id, mek.server_id, mek.rating_key, mek.thumb_path
        """.trimIndent()
    exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
        while (rs.next()) {
            val entityId = rs.getLong("entity_id")
            val hasSize = rs.getInt("has_size") > 0
            val sizeBytes = if (hasSize) rs.getLong("sum_size_bytes") else null
            val resRank = (rs.getObject("max_res_rank") as? Number)?.toInt()
            out.getOrPut(entityId) { mutableListOf() } +=
                SeerrLiveMediaFootprint(
                    entityId = entityId,
                    serverId = rs.getString("server_id"),
                    ratingKey = rs.getString("show_rating_key"),
                    sectionKey = rs.getString("section_key")?.trim()?.takeIf(String::isNotEmpty),
                    title = rs.getString("show_title")?.trim()?.takeIf(String::isNotEmpty),
                    year = (rs.getObject("min_year") as? Number)?.toInt(),
                    thumbPath =
                        rs.getString("key_thumb_path")?.trim()?.takeIf(String::isNotEmpty)
                            ?: rs.getString("item_thumb_path")?.trim()?.takeIf(String::isNotEmpty),
                    fileSizeBytes = sizeBytes,
                    videoResolution = seerrRankToResolutionLabel(resRank),
                    resolutionRank = resRank,
                    minAddedAtMs = rs.getLong("min_added_at_ms"),
                    episodeCount = rs.getInt("episode_count"),
                )
        }
    }
}

private fun JdbcTransaction.loadSeerrDirectShowFootprintsChunk(
    chunk: List<Long>,
    normalizedServerId: String?,
    trueLiteral: String,
    out: MutableMap<Long, MutableList<SeerrLiveMediaFootprint>>,
) {
    val placeholders = chunk.joinToString(",") { "?" }
    val args = ArrayList<Pair<IColumnType<*>, Any?>>(chunk.size + 1)
    chunk.forEach { args += LongColumnType() to it }
    val serverClause =
        normalizedServerId?.let {
            args += TextColumnType() to it
            "AND m.server_id = ?"
        }.orEmpty()
    val sql =
        """
        SELECT
            mek.entity_id,
            m.server_id,
            m.rating_key,
            m.section_key,
            m.title,
            m.year,
            m.thumb_path,
            mek.thumb_path AS key_thumb_path,
            m.file_size_bytes,
            m.video_resolution,
            ${seerrResolutionRankSql("m.video_resolution")} AS res_rank,
            m.added_at_ms
        FROM media_entity_keys mek
        JOIN media_items_cache m
            ON m.server_id = mek.server_id AND m.rating_key = mek.rating_key
        WHERE mek.entity_id IN ($placeholders)
          AND mek.is_live = $trueLiteral
          $serverClause
          AND NOT EXISTS (
              SELECT 1 FROM server_excluded_libraries ex
              WHERE ex.server_id = m.server_id AND ex.section_key = m.section_key
          )
        """.trimIndent()
    exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
        while (rs.next()) {
            val entityId = rs.getLong("entity_id")
            val rawSize = (rs.getObject("file_size_bytes") as? Number)?.toLong()?.takeIf { it > 0L }
            val resRank = (rs.getObject("res_rank") as? Number)?.toInt()
            val rawResolution = rs.getString("video_resolution")?.trim()?.takeIf(String::isNotEmpty)
            out.getOrPut(entityId) { mutableListOf() } +=
                SeerrLiveMediaFootprint(
                    entityId = entityId,
                    serverId = rs.getString("server_id"),
                    ratingKey = rs.getString("rating_key"),
                    sectionKey = rs.getString("section_key")?.trim()?.takeIf(String::isNotEmpty),
                    title = rs.getString("title")?.trim()?.takeIf(String::isNotEmpty),
                    year = (rs.getObject("year") as? Number)?.toInt()?.takeIf { it > 0 },
                    thumbPath =
                        rs.getString("key_thumb_path")?.trim()?.takeIf(String::isNotEmpty)
                            ?: rs.getString("thumb_path")?.trim()?.takeIf(String::isNotEmpty),
                    fileSizeBytes = rawSize,
                    videoResolution = rawResolution ?: seerrRankToResolutionLabel(resRank),
                    resolutionRank = resRank,
                    minAddedAtMs = rs.getLong("added_at_ms"),
                    episodeCount = null,
                )
        }
    }
}

internal fun selectSeerrFootprintForRequest(
    request: SeerrMediaRequestDescriptor,
    footprints: List<SeerrLiveMediaFootprint>,
): SeerrLiveMediaFootprint? {
    if (footprints.isEmpty()) return null
    val preferredKeys = request.preferredRatingKeys()
    val keyMatches =
        if (preferredKeys.isNotEmpty()) {
            footprints.filter { it.ratingKey in preferredKeys }
        } else {
            emptyList()
        }
    val pool =
        when {
            keyMatches.isNotEmpty() -> keyMatches
            request.mediaType == ExternalMediaType.MOVIE -> filterSeerrBy4kPreference(footprints, request.is4k)
            else -> footprints
        }
    return pool.minWithOrNull(seerrFootprintPreferenceComparator(request.entityLiveServerId))
}

private fun filterSeerrBy4kPreference(
    footprints: List<SeerrLiveMediaFootprint>,
    is4k: Boolean,
): List<SeerrLiveMediaFootprint> {
    val preferred =
        if (is4k) {
            footprints.filter { (it.resolutionRank ?: 0) >= SEERR_RES_RANK_4K }
        } else {
            footprints.filter { (it.resolutionRank ?: 0) < SEERR_RES_RANK_4K }
        }
    return preferred.ifEmpty { footprints }
}

private fun seerrFootprintPreferenceComparator(liveServerId: String?): Comparator<SeerrLiveMediaFootprint> =
    compareByDescending<SeerrLiveMediaFootprint> { it.fileSizeBytes ?: -1L }
        .thenByDescending { liveServerId != null && it.serverId == liveServerId }
        .thenByDescending { it.thumbPath != null }
        .thenBy { it.serverId }
        .thenBy { it.ratingKey }

internal fun JdbcTransaction.loadSeerrChildEntityToRootMap(rootEntityIds: Set<Long>): Map<Long, Long> {
    val result = HashMap<Long, Long>()
    for (chunk in rootEntityIds.chunked(SEERR_QUERY_CHUNK_SIZE)) {
        val placeholders = chunk.joinToString(",") { "?" }
        val args = chunk.map { LongColumnType() to it }
        val sql = "SELECT id, parent_entity_id FROM media_entities WHERE parent_entity_id IN ($placeholders)"
        exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
            while (rs.next()) {
                result[rs.getLong("id")] = rs.getLong("parent_entity_id")
            }
        }
    }
    return result
}

internal fun JdbcTransaction.loadSeerrLinkedMediaUserIdsByAccount(accountIds: Set<String>): Map<String, Set<String>> {
    if (accountIds.isEmpty()) return emptyMap()
    val result = HashMap<String, MutableSet<String>>(accountIds.size)
    for (chunk in accountIds.chunked(SEERR_QUERY_CHUNK_SIZE)) {
        val placeholders = chunk.joinToString(",") { "?" }
        val args = chunk.map { TextColumnType() to it }
        val sql =
            "SELECT account_id, media_user_id FROM auth_account_media_users " +
                "WHERE account_id IN ($placeholders)"
        exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
            while (rs.next()) {
                result.getOrPut(rs.getString("account_id")) { LinkedHashSet() } += rs.getString("media_user_id")
            }
        }
    }
    return result
}

internal fun seerrResolutionRankSql(column: String): String =
    """
    CASE LOWER(TRIM(COALESCE($column, '')))
        WHEN '8k' THEN 4320
        WHEN '4320' THEN 4320
        WHEN '4320p' THEN 4320
        WHEN '4k' THEN $SEERR_RES_RANK_4K
        WHEN 'uhd' THEN $SEERR_RES_RANK_4K
        WHEN '2160' THEN $SEERR_RES_RANK_4K
        WHEN '2160p' THEN $SEERR_RES_RANK_4K
        WHEN '1440' THEN $SEERR_RES_RANK_1440
        WHEN '1440p' THEN $SEERR_RES_RANK_1440
        WHEN '2k' THEN $SEERR_RES_RANK_1440
        WHEN '1080' THEN $SEERR_RES_RANK_1080
        WHEN '1080p' THEN $SEERR_RES_RANK_1080
        WHEN '1080i' THEN $SEERR_RES_RANK_1080
        WHEN '720' THEN $SEERR_RES_RANK_720
        WHEN '720p' THEN $SEERR_RES_RANK_720
        WHEN '720i' THEN $SEERR_RES_RANK_720
        WHEN '576' THEN 576
        WHEN '576p' THEN 576
        WHEN '576i' THEN 576
        WHEN '540' THEN 540
        WHEN '540p' THEN 540
        WHEN '480' THEN $SEERR_RES_RANK_480
        WHEN '480p' THEN $SEERR_RES_RANK_480
        WHEN '480i' THEN $SEERR_RES_RANK_480
        WHEN 'sd' THEN $SEERR_RES_RANK_480
        WHEN '360' THEN 360
        WHEN '360p' THEN 360
        WHEN '240' THEN 240
        WHEN '240p' THEN 240
        ELSE NULL
    END
    """.trimIndent()

internal fun seerrRankToResolutionLabel(rank: Int?): String? =
    when {
        rank == null -> null
        rank >= SEERR_RES_RANK_4K -> "4k"
        rank >= SEERR_RES_RANK_1440 -> "1440"
        rank >= SEERR_RES_RANK_1080 -> "1080"
        rank >= SEERR_RES_RANK_720 -> "720"
        else -> "480"
    }
