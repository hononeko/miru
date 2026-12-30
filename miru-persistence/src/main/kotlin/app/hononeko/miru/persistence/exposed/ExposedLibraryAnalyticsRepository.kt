package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.PreparedQuery
import app.hononeko.miru.persistence.SqlDialectOps
import app.hononeko.miru.persistence.buildSql
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.BundleHygieneSummaryRecord
import app.hononeko.miru.persistence.model.BundleStorageRoiQueryResult
import app.hononeko.miru.persistence.model.BundledLibrarySummaryRecord
import app.hononeko.miru.persistence.model.BundledRecentMediaItemRecord
import app.hononeko.miru.persistence.model.BundledStaleMediaReportRecord
import app.hononeko.miru.persistence.model.CachedSectionStatsRecord
import app.hononeko.miru.persistence.model.LibraryBundleOverlapPairRecord
import app.hononeko.miru.persistence.model.LibraryGrowthDayRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaItemTechRecord
import app.hononeko.miru.persistence.model.SectionStaleSummaryRecord
import app.hononeko.miru.persistence.model.StaleMediaItemRecord
import app.hononeko.miru.persistence.model.StaleMediaReportRecord
import app.hononeko.miru.persistence.model.StaleMediaSort
import app.hononeko.miru.persistence.model.StorageRoiBucketRecord
import app.hononeko.miru.persistence.repository.LibraryAnalyticsRepository
import app.hononeko.miru.persistence.table.MediaItemsCacheTable
import arrow.core.Either
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.selectAll
import java.sql.ResultSet
import java.util.Locale

class ExposedLibraryAnalyticsRepository(
    private val readDatabase: Database,
) : LibraryAnalyticsRepository {
    constructor(handle: DatabaseHandle) : this(readDatabase = handle.readDatabase)

    private val bundleQueries = ExposedLibraryBundleQueries(readDatabase)

    override suspend fun findDailyGrowth(
        serverId: String,
        sectionKey: String,
        limit: Int,
        fromMs: Long?,
        toMs: Long?,
    ): Either<MiruError.PersistenceError, List<LibraryGrowthDayRecord>> =
        readDatabase.exposedReadQuery("library_find_daily_growth") {
            val safeLimit = limit.coerceAtLeast(0)
            if (safeLimit == 0) return@exposedReadQuery emptyList()

            val dialect = SqlDialectOps.forDatabase(readDatabase)
            val epochDayExpr = dialect.utcDayBucket("captured_at_ms")
            val query =
                buildSql(dialect) {
                    bind("serverId", serverId)
                    bind("sectionKey", sectionKey)
                    bind("limit", safeLimit)
                    // A window still reads the snapshot before it, which its first delta is relative to
                    val scanPredicates =
                        buildString {
                            toMs?.let {
                                bind("toMs", it)
                                append(" AND captured_at_ms <= :toMs")
                            }
                            fromMs?.let {
                                bind("fromMs", it)
                                append(
                                    " AND captured_at_ms >= COALESCE((SELECT MAX(captured_at_ms) FROM library_snapshots" +
                                        " WHERE server_id = :serverId AND section_key = :sectionKey" +
                                        " AND captured_at_ms < :fromMs), :fromMs)",
                                )
                            }
                        }
                    val windowPredicate = if (fromMs != null) " AND captured_at_ms >= :fromMs" else ""
                    append(
                        """
                        SELECT
                            epoch_day,
                            SUM(CASE WHEN leaf_delta > 0 THEN leaf_delta ELSE 0 END) AS added,
                            SUM(CASE WHEN leaf_delta < 0 THEN -leaf_delta ELSE 0 END) AS removed,
                            SUM(size_delta) AS size_delta_bytes
                        FROM (
                            SELECT
                                captured_at_ms,
                                $epochDayExpr AS epoch_day,
                                leaf_count - LAG(leaf_count) OVER (ORDER BY captured_at_ms, id) AS leaf_delta,
                                total_size_bytes - LAG(total_size_bytes) OVER (ORDER BY captured_at_ms, id) AS size_delta
                            FROM library_snapshots
                            WHERE server_id = :serverId AND section_key = :sectionKey$scanPredicates
                        ) deltas
                        WHERE leaf_delta IS NOT NULL$windowPredicate
                        GROUP BY epoch_day
                        HAVING SUM(ABS(leaf_delta)) > 0
                        ORDER BY epoch_day DESC
                        LIMIT :limit
                        """.trimIndent(),
                    )
                }

            query.query(this, dialect) { rs ->
                val days = mutableListOf<LibraryGrowthDayRecord>()
                while (rs.next()) {
                    days +=
                        LibraryGrowthDayRecord(
                            epochDay = rs.getLong("epoch_day"),
                            added = rs.getLong("added"),
                            removed = rs.getLong("removed"),
                            sizeDeltaBytes = rs.getLong("size_delta_bytes"),
                        )
                }
                days
            }
        }

    override suspend fun findRecentlyAdded(
        serverId: String,
        sectionKey: String?,
        limit: Int,
    ): Either<MiruError.PersistenceError, List<MediaItemCacheRecord>> =
        readDatabase.exposedReadQuery("library_find_recently_added") {
            val safeLimit = limit.coerceAtLeast(0)
            if (safeLimit == 0) return@exposedReadQuery emptyList()

            val condition =
                if (sectionKey != null) {
                    (MediaItemsCacheTable.serverId eq serverId) and (MediaItemsCacheTable.sectionKey eq sectionKey)
                } else {
                    MediaItemsCacheTable.serverId eq serverId
                }

            MediaItemsCacheTable
                .selectAll()
                .where { condition }
                .orderBy(MediaItemsCacheTable.addedAtMs to SortOrder.DESC, MediaItemsCacheTable.ratingKey to SortOrder.ASC)
                .limit(safeLimit)
                .map { it.toMediaItemCacheRecord() }
        }

    override suspend fun findRecentlyAddedAcrossSections(
        sections: Set<Pair<String, String>>,
        limit: Int,
    ): Either<MiruError.PersistenceError, List<MediaItemCacheRecord>> {
        val safeLimit = limit.coerceAtLeast(0)
        if (safeLimit == 0 || sections.isEmpty()) return Either.Right(emptyList())
        return readDatabase.exposedReadQuery("library_find_recently_added_across_sections") {
            val dialect = SqlDialectOps.forDatabase(readDatabase)
            val sectionList = sections.toList()
            val candidates = ArrayList<MediaItemCacheRecord>(sectionList.size * safeLimit)
            for (chunk in sectionList.chunked(RECENT_UNION_CHUNK_SIZE)) {
                val query =
                    buildSql(dialect) {
                        appendLine("SELECT * FROM (")
                        chunk.forEachIndexed { idx, (serverId, sectionKey) ->
                            if (idx > 0) appendLine("UNION ALL")
                            append(
                                """
                                SELECT * FROM (
                                    SELECT
                                        $FULL_MEDIA_ITEM_CACHE_COLUMNS
                                    FROM media_items_cache m
                                    WHERE m.server_id =
                                """.trimIndent() + " ",
                            )
                            param(serverId)
                            append(" AND m.section_key = ")
                            param(sectionKey)
                            append(" ORDER BY m.added_at_ms DESC, m.rating_key ASC LIMIT ")
                            param(safeLimit)
                            appendLine(") AS s$idx")
                        }
                        append(") AS merged ORDER BY added_at_ms DESC, server_id ASC, rating_key ASC LIMIT ")
                        param(safeLimit)
                    }
                query.forEachRow(this, dialect) { rs ->
                    candidates += rs.toFullMediaItemCacheRecord()
                }
            }
            candidates
                .sortedWith(
                    compareByDescending<MediaItemCacheRecord> { it.addedAtMs }
                        .thenBy { it.serverId }
                        .thenBy { it.ratingKey },
                ).take(safeLimit)
        }
    }

    override suspend fun summarizeCachedSectionMedia(
        serverId: String,
        sectionKey: String,
    ): Either<MiruError.PersistenceError, Pair<Long, Long>> =
        readDatabase.exposedReadQuery("library_summarize_cached_section_media") {
            val dialect = SqlDialectOps.forDatabase(readDatabase)
            val query =
                buildSql(dialect) {
                    append(
                        """
                        SELECT
                            COALESCE(SUM(CASE WHEN file_size_bytes > 0 THEN file_size_bytes ELSE 0 END), 0) AS total_size_bytes,
                            COALESCE(SUM(CASE WHEN duration_ms > 0 THEN duration_ms ELSE 0 END), 0) AS total_duration_ms
                        FROM media_items_cache
                        WHERE server_id = :serverId AND section_key = :sectionKey
                        """.trimIndent(),
                    )
                    bind("serverId", serverId)
                    bind("sectionKey", sectionKey)
                }
            query.query(this, dialect) { rs ->
                if (rs.next()) {
                    rs.getLong("total_size_bytes") to rs.getLong("total_duration_ms")
                } else {
                    0L to 0L
                }
            }
        }

    override suspend fun summarizeCachedSectionStats(
        serverId: String,
        sectionKey: String,
        sectionType: String,
    ): Either<MiruError.PersistenceError, CachedSectionStatsRecord> =
        readDatabase.exposedReadQuery("library_summarize_cached_section_stats") {
            val dialect = SqlDialectOps.forDatabase(readDatabase)
            val normalizedType = sectionType.trim().lowercase(Locale.ROOT)
            val (itemCountSql, childCountSql) = cachedSectionCountExpressions(normalizedType)
            val query =
                buildSql(dialect) {
                    append(
                        """
                        SELECT
                            COUNT(*) AS total_rows,
                            $itemCountSql AS item_count,
                            $childCountSql AS child_count,
                            COALESCE(SUM(CASE WHEN file_size_bytes > 0 THEN file_size_bytes ELSE 0 END), 0) AS total_size_bytes,
                            COALESCE(SUM(CASE WHEN duration_ms > 0 THEN duration_ms ELSE 0 END), 0) AS total_duration_ms
                        FROM media_items_cache
                        WHERE server_id = :serverId AND section_key = :sectionKey
                        """.trimIndent(),
                    )
                    bind("serverId", serverId)
                    bind("sectionKey", sectionKey)
                }
            query.query(this, dialect) { rs ->
                if (rs.next()) {
                    CachedSectionStatsRecord(
                        itemCount = rs.getInt("item_count"),
                        childCount = rs.getInt("child_count"),
                        leafCount = rs.getInt("total_rows"),
                        totalSizeBytes = rs.getLong("total_size_bytes"),
                        totalDurationMs = rs.getLong("total_duration_ms"),
                    )
                } else {
                    CachedSectionStatsRecord(0, 0, 0, 0L, 0L)
                }
            }
        }

    private fun cachedSectionCountExpressions(normalizedType: String): Pair<String, String> =
        when (normalizedType) {
            "show" -> {
                val gpExpr = "TRIM(grandparent_rating_key)"
                val gpPresent = "NULLIF(TRIM(COALESCE(grandparent_rating_key, '')), '') IS NOT NULL"
                val itemSql = "COUNT(DISTINCT CASE WHEN $gpPresent THEN $gpExpr END)"
                val seasonKey = "CAST(LENGTH($gpExpr) AS TEXT) || ':' || $gpExpr || ':' || CAST(parent_index AS TEXT)"
                val childSql = "COUNT(DISTINCT CASE WHEN $gpPresent AND parent_index IS NOT NULL THEN $seasonKey END)"
                itemSql to childSql
            }

            "artist" -> {
                val gpPresent = "NULLIF(TRIM(COALESCE(grandparent_rating_key, '')), '') IS NOT NULL"
                val itemSql = "COUNT(DISTINCT CASE WHEN $gpPresent THEN TRIM(grandparent_rating_key) END)"
                val artistExpr =
                    "LOWER(COALESCE(NULLIF(TRIM(grandparent_rating_key), ''), NULLIF(TRIM(grandparent_title), ''), ''))"
                val albumPresent = "NULLIF(TRIM(COALESCE(parent_title, '')), '') IS NOT NULL"
                val albumKey = "CAST(LENGTH($artistExpr) AS TEXT) || ':' || $artistExpr || ':' || LOWER(TRIM(parent_title))"
                val childSql = "COUNT(DISTINCT CASE WHEN $albumPresent THEN $albumKey END)"
                itemSql to childSql
            }

            else -> "COUNT(*)" to "0"
        }

    override suspend fun summarizeStaleMediaBySection(
        serverId: String?,
        unwatchedCutoffMs: Long?,
        neverPlayedOnly: Boolean,
    ): Either<MiruError.PersistenceError, List<SectionStaleSummaryRecord>> =
        readDatabase.exposedReadQuery("library_summarize_stale_by_section") {
            val normalizedServerId = serverId?.trim()?.takeIf { it.isNotEmpty() }
            val dialect = SqlDialectOps.forDatabase(readDatabase)
            val query =
                buildSql(dialect) {
                    if (normalizedServerId != null) bind("serverId", normalizedServerId)
                    val historyWhere = if (normalizedServerId != null) "WHERE server_id = :serverId" else ""
                    val mediaServerPredicate = if (normalizedServerId != null) "m.server_id = :serverId AND " else ""
                    val stalePredicate =
                        when {
                            neverPlayedOnly -> "(p.play_count IS NULL OR p.play_count = 0 OR p.last_played_at_ms IS NULL)"
                            unwatchedCutoffMs != null -> {
                                bind("cutoffMs", unwatchedCutoffMs)
                                "(p.last_played_at_ms IS NULL OR p.last_played_at_ms <= :cutoffMs)"
                            }
                            else -> "(p.last_played_at_ms IS NULL)"
                        }
                    append(
                        """
                        SELECT
                            m.server_id,
                            m.section_key,
                            COUNT(*) AS stale_count,
                            SUM(CASE WHEN m.file_size_bytes > 0 THEN m.file_size_bytes ELSE 0 END) AS reclaimable_bytes,
                            SUM(
                                CASE WHEN p.play_count IS NULL OR p.play_count = 0 OR p.last_played_at_ms IS NULL THEN 1 ELSE 0 END
                            ) AS never_played_count
                        FROM media_items_cache m
                        LEFT JOIN (
                            SELECT server_id, rating_key, COUNT(*) AS play_count, MAX(stopped_at_ms) AS last_played_at_ms
                            FROM playback_history
                            $historyWhere
                            GROUP BY server_id, rating_key
                        ) p ON p.server_id = m.server_id AND p.rating_key = m.rating_key
                        WHERE $mediaServerPredicate$stalePredicate
                          AND NOT EXISTS (
                              SELECT 1 FROM server_excluded_libraries ex
                              WHERE ex.server_id = m.server_id AND ex.section_key = m.section_key
                          )
                        GROUP BY m.server_id, m.section_key
                        ORDER BY reclaimable_bytes DESC, stale_count DESC, m.server_id ASC, m.section_key ASC
                        """.trimIndent(),
                    )
                }
            query.query(this, dialect) { rs ->
                val summaries = mutableListOf<SectionStaleSummaryRecord>()
                while (rs.next()) {
                    summaries +=
                        SectionStaleSummaryRecord(
                            serverId = rs.getString("server_id"),
                            sectionKey = rs.getString("section_key"),
                            staleCount = rs.getInt("stale_count"),
                            reclaimableBytes = rs.getLong("reclaimable_bytes"),
                            neverPlayedCount = rs.getInt("never_played_count"),
                        )
                }
                summaries
            }
        }

    override suspend fun summarizeStorageRoi(
        serverId: String?,
        sectionKey: String?,
        fromMs: Long?,
    ): Either<MiruError.PersistenceError, List<StorageRoiBucketRecord>> =
        readDatabase.exposedReadQuery("library_summarize_storage_roi") {
            val dialect = SqlDialectOps.forDatabase(readDatabase)
            val query = buildStorageRoiQuery(serverId, sectionKey, fromMs)
            query.query(this, dialect) { rs ->
                val buckets = mutableListOf<StorageRoiBucketRecord>()
                while (rs.next()) {
                    val archiveBytes = rs.getLong("archive_size_bytes")
                    val neverPlayedBytes = rs.getLong("never_played_size_bytes")
                    buckets +=
                        StorageRoiBucketRecord(
                            serverId = rs.getString("server_id"),
                            sectionKey = rs.getString("section_key"),
                            videoResolution = rs.getString("video_resolution"),
                            itemCount = rs.getInt("item_count"),
                            totalSizeBytes = rs.getLong("total_size_bytes"),
                            activeSizeBytes = rs.getLong("active_size_bytes"),
                            archiveSizeBytes = archiveBytes,
                            neverPlayedSizeBytes = neverPlayedBytes,
                            dormantSizeBytes = archiveBytes + neverPlayedBytes,
                            playCount = rs.getLong("play_count"),
                            watchDurationSec = rs.getLong("watch_duration_sec"),
                            videoTranscodePlayCount = rs.getLong("video_transcode_play_count"),
                            downscaledPlayCount = rs.getLong("downscaled_play_count"),
                        )
                }
                buckets
            }
        }

    internal fun buildStorageRoiQuery(
        serverId: String?,
        sectionKey: String?,
        fromMs: Long?,
    ): PreparedQuery {
        val normalizedServerId = serverId?.trim()?.takeIf { it.isNotEmpty() }
        val normalizedSectionKey = sectionKey?.trim()?.takeIf { it.isNotEmpty() }
        val videoTranscodeExpr = "LOWER(COALESCE(NULLIF(TRIM(sp.video_decision), ''), sp.stream_decision, '')) = 'transcode'"
        val downscaledExpr =
            "$videoTranscodeExpr AND (${resolutionRankSql("sp.video_resolution")}) > (${resolutionRankSql("sp.transcode_video_resolution")})"

        return buildSql(SqlDialectOps.forDatabase(readDatabase)) {
            val windowFilter =
                if (fromMs != null) {
                    bind("fromMs", fromMs)
                    "ph.stopped_at_ms >= :fromMs AND "
                } else {
                    ""
                }
            val windowPlayExpr = if (fromMs != null) "SUM(CASE WHEN ph.stopped_at_ms >= :fromMs THEN 1 ELSE 0 END)" else "COUNT(*)"
            val watchDurationExpr =
                "COALESCE(SUM(CASE WHEN ${windowFilter}ph.watched_duration_sec > 0 THEN ph.watched_duration_sec ELSE 0 END), 0)"
            val transcodePlayExpr = "SUM(CASE WHEN ${windowFilter}$videoTranscodeExpr THEN 1 ELSE 0 END)"
            val downscaledPlayExpr = "SUM(CASE WHEN ${windowFilter}$downscaledExpr THEN 1 ELSE 0 END)"
            val streamProfileJoin =
                if (fromMs != null) {
                    "LEFT JOIN history_stream_profile_dim sp ON sp.id = ph.stream_profile_dim_id AND ph.stopped_at_ms >= :fromMs"
                } else {
                    "JOIN history_stream_profile_dim sp ON sp.id = ph.stream_profile_dim_id"
                }
            val mediaPredicates =
                mutableListOf(
                    "NOT EXISTS (SELECT 1 FROM server_excluded_libraries ex " +
                        "WHERE ex.server_id = m.server_id AND ex.section_key = m.section_key)",
                )
            val historyWhere =
                if (normalizedServerId != null) {
                    bind("serverId", normalizedServerId)
                    mediaPredicates += "m.server_id = :serverId"
                    "WHERE ph.server_id = :serverId"
                } else {
                    ""
                }
            if (normalizedSectionKey != null) {
                bind("sectionKey", normalizedSectionKey)
                mediaPredicates += "m.section_key = :sectionKey"
            }
            val mediaWhere = "WHERE ${mediaPredicates.joinToString(" AND ")}"

            append(
                storageRoiSelectSql(
                    mediaWhere = mediaWhere,
                    historyWhere = historyWhere,
                    streamProfileJoin = streamProfileJoin,
                    windowPlayExpr = windowPlayExpr,
                    watchDurationExpr = watchDurationExpr,
                    transcodePlayExpr = transcodePlayExpr,
                    downscaledPlayExpr = downscaledPlayExpr,
                ),
            )
        }
    }

    override suspend fun findStaleMedia(
        serverId: String,
        sectionKey: String,
        unwatchedCutoffMs: Long?,
        neverPlayedOnly: Boolean,
        sort: StaleMediaSort,
        limit: Int,
        offset: Int,
    ): Either<MiruError.PersistenceError, StaleMediaReportRecord> =
        readDatabase.exposedReadQuery("library_find_stale_media") {
            val dialect = SqlDialectOps.forDatabase(readDatabase)
            val safeLimit = limit.coerceAtLeast(0)
            val safeOffset = offset.coerceAtLeast(0)
            val pageQuery =
                buildStaleMediaQuery(
                    dialect = dialect,
                    serverId = serverId,
                    sectionKey = sectionKey,
                    unwatchedCutoffMs = unwatchedCutoffMs,
                    neverPlayedOnly = neverPlayedOnly,
                    sort = sort,
                    limit = maxOf(safeLimit, 1),
                    offset = safeOffset,
                )
            val emptyReport =
                StaleMediaReportRecord(items = emptyList(), totalStaleCount = 0, totalReclaimableBytes = 0L, neverPlayedCount = 0)
            // Every row carries the totals, so a summary without items still reads one row
            val pagedReport =
                pageQuery.query(this, dialect) { rs ->
                    var report = emptyReport
                    val items = ArrayList<StaleMediaItemRecord>()
                    while (rs.next()) {
                        if (items.isEmpty()) {
                            report =
                                report.copy(
                                    totalStaleCount = rs.getInt("total_stale_count"),
                                    totalReclaimableBytes = rs.getLong("total_reclaimable_bytes"),
                                    neverPlayedCount = rs.getInt("never_played_count"),
                                )
                        }
                        items += rs.toStaleMediaItemRecord()
                    }
                    report.copy(items = if (safeLimit == 0) emptyList() else items)
                }

            // If an out-of-range offset returned no rows, read the summary totals from offset 0
            if (safeOffset > 0 && pagedReport.items.isEmpty() && pagedReport.totalStaleCount == 0) {
                val summaryQuery =
                    buildStaleMediaQuery(
                        dialect = dialect,
                        serverId = serverId,
                        sectionKey = sectionKey,
                        unwatchedCutoffMs = unwatchedCutoffMs,
                        neverPlayedOnly = neverPlayedOnly,
                        sort = sort,
                        limit = 1,
                        offset = 0,
                    )
                summaryQuery.query(this, dialect) { rs ->
                    if (rs.next()) {
                        emptyReport.copy(
                            totalStaleCount = rs.getInt("total_stale_count"),
                            totalReclaimableBytes = rs.getLong("total_reclaimable_bytes"),
                            neverPlayedCount = rs.getInt("never_played_count"),
                        )
                    } else {
                        emptyReport
                    }
                }
            } else {
                pagedReport
            }
        }

    override suspend fun summarizeBundledCatalog(
        bundleSpecs: List<Triple<String, String, Set<Pair<String, String>>>>,
    ): Either<MiruError.PersistenceError, Map<String, BundledLibrarySummaryRecord>> =
        bundleQueries.summarizeBundledCatalog(bundleSpecs)

    override suspend fun summarizeBundleStorageRoi(
        members: Set<Pair<String, String>>,
        fromMs: Long?,
    ): Either<MiruError.PersistenceError, BundleStorageRoiQueryResult> =
        bundleQueries.summarizeBundleStorageRoi(members, fromMs)

    override suspend fun summarizeBundledStaleMedia(
        bundleMembers: Map<String, Set<Pair<String, String>>>,
        unwatchedCutoffMs: Long?,
        neverPlayedOnly: Boolean,
    ): Either<MiruError.PersistenceError, Map<String, BundleHygieneSummaryRecord>> =
        bundleQueries.summarizeBundledStaleMedia(bundleMembers, unwatchedCutoffMs, neverPlayedOnly)

    override suspend fun findBundledStaleMedia(
        members: Set<Pair<String, String>>,
        unwatchedCutoffMs: Long?,
        neverPlayedOnly: Boolean,
        sort: StaleMediaSort,
        limit: Int,
        offset: Int,
    ): Either<MiruError.PersistenceError, BundledStaleMediaReportRecord> =
        bundleQueries.findBundledStaleMedia(members, unwatchedCutoffMs, neverPlayedOnly, sort, limit, offset)

    override suspend fun findBundledRecentlyAdded(
        standaloneSections: Set<Pair<String, String>>,
        bundleMembersByBundleId: Map<String, Set<Pair<String, String>>>,
        limit: Int,
        includeHoldingServers: Boolean,
    ): Either<MiruError.PersistenceError, List<BundledRecentMediaItemRecord>> =
        bundleQueries.findBundledRecentlyAdded(
            standaloneSections = standaloneSections,
            bundleMembersByBundleId = bundleMembersByBundleId,
            limit = limit,
            includeHoldingServers = includeHoldingServers,
        )

    override suspend fun findBundleOverlapPairs(
        candidateSections: List<Triple<String, String, String>>,
    ): Either<MiruError.PersistenceError, List<LibraryBundleOverlapPairRecord>> =
        bundleQueries.findBundleOverlapPairs(candidateSections)

    private fun storageRoiSelectSql(
        mediaWhere: String,
        historyWhere: String,
        streamProfileJoin: String,
        windowPlayExpr: String,
        watchDurationExpr: String,
        transcodePlayExpr: String,
        downscaledPlayExpr: String,
    ): String =
        """
        WITH scoped_media AS (
            SELECT m.server_id, m.section_key, m.rating_key, m.video_resolution, m.file_size_bytes
            FROM media_items_cache m
            $mediaWhere
        ),
        scoped_plays AS (
            SELECT
                ph.server_id,
                ph.rating_key,
                COUNT(*) AS all_time_play_count,
                $windowPlayExpr AS window_play_count,
                $watchDurationExpr AS watch_duration_sec,
                $transcodePlayExpr AS video_transcode_play_count,
                $downscaledPlayExpr AS downscaled_play_count
            FROM playback_history ph
            JOIN scoped_media sm ON sm.server_id = ph.server_id AND sm.rating_key = ph.rating_key
            $streamProfileJoin
            $historyWhere
            GROUP BY ph.server_id, ph.rating_key
        )
        SELECT
            sm.server_id,
            sm.section_key,
            sm.video_resolution,
            COUNT(*) AS item_count,
            COALESCE(SUM(CASE WHEN sm.file_size_bytes > 0 THEN sm.file_size_bytes ELSE 0 END), 0) AS total_size_bytes,
            COALESCE(
                SUM(CASE WHEN COALESCE(p.window_play_count, 0) > 0 AND sm.file_size_bytes > 0 THEN sm.file_size_bytes ELSE 0 END),
                0
            ) AS active_size_bytes,
            COALESCE(
                SUM(
                    CASE
                        WHEN COALESCE(p.window_play_count, 0) = 0
                            AND COALESCE(p.all_time_play_count, 0) > 0
                            AND sm.file_size_bytes > 0
                        THEN sm.file_size_bytes
                        ELSE 0
                    END
                ),
                0
            ) AS archive_size_bytes,
            COALESCE(
                SUM(CASE WHEN COALESCE(p.all_time_play_count, 0) = 0 AND sm.file_size_bytes > 0 THEN sm.file_size_bytes ELSE 0 END),
                0
            ) AS never_played_size_bytes,
            COALESCE(SUM(COALESCE(p.window_play_count, 0)), 0) AS play_count,
            COALESCE(SUM(COALESCE(p.watch_duration_sec, 0)), 0) AS watch_duration_sec,
            COALESCE(SUM(COALESCE(p.video_transcode_play_count, 0)), 0) AS video_transcode_play_count,
            COALESCE(SUM(COALESCE(p.downscaled_play_count, 0)), 0) AS downscaled_play_count
        FROM scoped_media sm
        LEFT JOIN scoped_plays p ON p.server_id = sm.server_id AND p.rating_key = sm.rating_key
        GROUP BY sm.server_id, sm.section_key, sm.video_resolution
        ORDER BY sm.server_id ASC, sm.section_key ASC, COALESCE(sm.video_resolution, '') ASC
        """.trimIndent()

    private fun resolutionRankSql(column: String): String =
        """
        CASE LOWER(TRIM(COALESCE($column, '')))
            WHEN '8k' THEN 4320
            WHEN '4320' THEN 4320
            WHEN '4320p' THEN 4320
            WHEN '4k' THEN 2160
            WHEN 'uhd' THEN 2160
            WHEN '2160' THEN 2160
            WHEN '2160p' THEN 2160
            WHEN '1440' THEN 1440
            WHEN '1440p' THEN 1440
            WHEN '2k' THEN 1440
            WHEN '1080' THEN 1080
            WHEN '1080p' THEN 1080
            WHEN '1080i' THEN 1080
            WHEN '720' THEN 720
            WHEN '720p' THEN 720
            WHEN '720i' THEN 720
            WHEN '576' THEN 576
            WHEN '576p' THEN 576
            WHEN '576i' THEN 576
            WHEN '540' THEN 540
            WHEN '540p' THEN 540
            WHEN '480' THEN 480
            WHEN '480p' THEN 480
            WHEN '480i' THEN 480
            WHEN 'sd' THEN 480
            WHEN '360' THEN 360
            WHEN '360p' THEN 360
            WHEN '240' THEN 240
            WHEN '240p' THEN 240
            ELSE NULL
        END
        """.trimIndent()

    @Suppress("LongParameterList")
    private fun buildStaleMediaQuery(
        dialect: SqlDialectOps,
        serverId: String,
        sectionKey: String,
        unwatchedCutoffMs: Long?,
        neverPlayedOnly: Boolean,
        sort: StaleMediaSort,
        limit: Int,
        offset: Int,
    ): PreparedQuery =
        buildSql(dialect) {
            bind("serverId", serverId)
            bind("sectionKey", sectionKey)
            bind("limit", limit)
            bind("offset", offset)
            val stalePredicate =
                when {
                    neverPlayedOnly -> "(p.play_count IS NULL OR p.play_count = 0 OR p.last_played_at_ms IS NULL)"
                    unwatchedCutoffMs != null -> {
                        bind("cutoffMs", unwatchedCutoffMs)
                        "(p.last_played_at_ms IS NULL OR p.last_played_at_ms <= :cutoffMs)"
                    }
                    else -> "(p.last_played_at_ms IS NULL)"
                }
            val orderByClause = staleSortOrderByClause(sort)
            // The totals are window functions over every stale item, so the plays of the server are aggregated once for
            // both the totals and the page. COUNT(*) rather than COUNT(id) keeps that aggregation within its index.
            append(
                """
                SELECT
                    m.server_id,
                    m.rating_key,
                    m.section_key,
                    m.media_type,
                    m.title,
                    m.parent_title,
                    m.grandparent_title,
                    m.year,
                    m.thumb_path,
                    m.duration_ms,
                    m.file_size_bytes,
                    m.video_resolution,
                    m.video_codec,
                    m.audio_codec,
                    m.added_at_ms,
                    m.updated_at_ms,
                    COALESCE(p.play_count, 0) AS play_count,
                    p.last_played_at_ms,
                    COUNT(*) OVER () AS total_stale_count,
                    SUM(CASE WHEN m.file_size_bytes > 0 THEN m.file_size_bytes ELSE 0 END) OVER () AS total_reclaimable_bytes,
                    SUM(
                        CASE WHEN p.play_count IS NULL OR p.play_count = 0 OR p.last_played_at_ms IS NULL THEN 1 ELSE 0 END
                    ) OVER () AS never_played_count
                FROM media_items_cache m
                LEFT JOIN (
                    SELECT rating_key, COUNT(*) AS play_count, MAX(stopped_at_ms) AS last_played_at_ms
                    FROM playback_history
                    WHERE server_id = :serverId
                    GROUP BY rating_key
                ) p ON p.rating_key = m.rating_key
                WHERE m.server_id = :serverId AND m.section_key = :sectionKey AND $stalePredicate
                $orderByClause
                LIMIT :limit OFFSET :offset
                """.trimIndent(),
            )
        }

    private fun staleSortOrderByClause(sort: StaleMediaSort): String =
        when (sort) {
            StaleMediaSort.SIZE_DESC ->
                "ORDER BY COALESCE(m.file_size_bytes, 0) DESC, m.added_at_ms ASC, m.rating_key ASC"
            StaleMediaSort.SIZE_ASC ->
                "ORDER BY COALESCE(m.file_size_bytes, 0) ASC, m.added_at_ms ASC, m.rating_key ASC"
            StaleMediaSort.AGE_DESC ->
                "ORDER BY COALESCE(p.last_played_at_ms, m.added_at_ms) ASC, m.added_at_ms ASC, " +
                    "COALESCE(m.file_size_bytes, 0) DESC, m.rating_key ASC"
            StaleMediaSort.AGE_ASC ->
                "ORDER BY COALESCE(p.last_played_at_ms, m.added_at_ms) DESC, m.added_at_ms DESC, " +
                    "COALESCE(m.file_size_bytes, 0) DESC, m.rating_key ASC"
        }

    private fun ResultSet.toFullMediaItemCacheRecord(): MediaItemCacheRecord {
        val rawYear = getInt("year")
        val year = if (wasNull()) null else rawYear
        val rawDuration = getLong("duration_ms")
        val durationMs = if (wasNull()) null else rawDuration
        val rawFileSize = getLong("file_size_bytes")
        val fileSizeBytes = if (wasNull()) null else rawFileSize
        val rawMetadataSyncedAt = getLong("metadata_synced_at_ms")
        val metadataSyncedAtMs = if (wasNull()) null else rawMetadataSyncedAt
        val rawParentIndex = getInt("parent_index")
        val parentIndex = if (wasNull()) null else rawParentIndex
        val rawMediaIndex = getInt("media_index")
        val mediaIndex = if (wasNull()) null else rawMediaIndex
        return MediaItemCacheRecord(
            serverId = getString("server_id"),
            ratingKey = getString("rating_key"),
            sectionKey = getString("section_key"),
            mediaType = getString("media_type"),
            title = getString("title"),
            parentTitle = getString("parent_title"),
            grandparentTitle = getString("grandparent_title"),
            year = year,
            thumbPath = getString("thumb_path"),
            durationMs = durationMs,
            tech =
                MediaItemTechRecord(
                    fileSizeBytes = fileSizeBytes,
                    videoResolution = getString("video_resolution"),
                    videoCodec = getString("video_codec"),
                    audioCodec = getString("audio_codec"),
                ),
            addedAtMs = getLong("added_at_ms"),
            updatedAtMs = getLong("updated_at_ms"),
            grandparentRatingKey = getString("grandparent_rating_key"),
            genres = decodeStringListJson(getString("genres_json")),
            directors = decodeStringListJson(getString("directors_json")),
            cast = decodeStringListJson(getString("cast_json")),
            studio = getString("studio")?.trim()?.takeIf { it.isNotEmpty() },
            metadataSyncedAtMs = metadataSyncedAtMs,
            providerGuid = getString("provider_guid")?.trim()?.takeIf { it.isNotEmpty() },
            externalGuids = decodeStringListJson(getString("external_guids_json")),
            grandparentProviderGuid = getString("grandparent_provider_guid")?.trim()?.takeIf { it.isNotEmpty() },
            grandparentExternalGuids = decodeStringListJson(getString("grandparent_external_guids_json")),
            parentIndex = parentIndex,
            mediaIndex = mediaIndex,
        )
    }

    private fun ResultSet.toStaleMediaItemRecord(): StaleMediaItemRecord =
        StaleMediaItemRecord(
            item =
                MediaItemCacheRecord(
                    serverId = getString("server_id"),
                    ratingKey = getString("rating_key"),
                    sectionKey = getString("section_key"),
                    mediaType = getString("media_type"),
                    title = getString("title"),
                    parentTitle = getString("parent_title"),
                    grandparentTitle = getString("grandparent_title"),
                    year = (getObject("year") as? Number)?.toInt(),
                    thumbPath = getString("thumb_path"),
                    durationMs = (getObject("duration_ms") as? Number)?.toLong(),
                    tech =
                        MediaItemTechRecord(
                            fileSizeBytes = (getObject("file_size_bytes") as? Number)?.toLong(),
                            videoResolution = getString("video_resolution"),
                            videoCodec = getString("video_codec"),
                            audioCodec = getString("audio_codec"),
                        ),
                    addedAtMs = getLong("added_at_ms"),
                    updatedAtMs = getLong("updated_at_ms"),
                ),
            playCount = getLong("play_count"),
            lastPlayedAtMs = (getObject("last_played_at_ms") as? Number)?.toLong(),
        )

    private companion object {
        const val RECENT_UNION_CHUNK_SIZE = 50
        val FULL_MEDIA_ITEM_CACHE_COLUMNS =
            """
            m.server_id,
            m.rating_key,
            m.section_key,
            m.media_type,
            m.title,
            m.parent_title,
            m.grandparent_title,
            m.year,
            m.thumb_path,
            m.duration_ms,
            m.file_size_bytes,
            m.video_resolution,
            m.video_codec,
            m.audio_codec,
            m.added_at_ms,
            m.updated_at_ms,
            m.grandparent_rating_key,
            m.genres_json,
            m.directors_json,
            m.cast_json,
            m.studio,
            m.metadata_synced_at_ms,
            m.provider_guid,
            m.external_guids_json,
            m.grandparent_provider_guid,
            m.grandparent_external_guids_json,
            m.parent_index,
            m.media_index
            """.trimIndent()
    }
}
