package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.canonical.CanonicalMediaType
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.foldTitleForGraph
import app.hononeko.miru.issues.CanonicalIssueCategory
import app.hononeko.miru.issues.CanonicalIssueStatus
import app.hononeko.miru.persistence.SqlBuilder
import app.hononeko.miru.persistence.SqlDialectOps
import app.hononeko.miru.persistence.buildSql
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.ReportedIssueCacheRecord
import app.hononeko.miru.persistence.model.ReportedIssueCorrelatedPlayRecord
import app.hononeko.miru.persistence.model.ReportedIssueEntityMetadata
import app.hononeko.miru.persistence.model.ReportedIssueJsonCodec
import app.hononeko.miru.persistence.model.ReportedIssueMediaLookupInput
import arrow.core.Either
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.ResultSet
import java.util.Locale

private const val REPORTED_ISSUE_META_CHUNK_SIZE = 400
private const val CORRELATED_PLAYS_MAX_LIMIT = 50
private const val CORRELATED_PLAYS_LOOKBACK_MS = 7L * 86_400_000L
private const val CORRELATED_PLAYS_CLOCK_SKEW_MS = 5L * 60_000L
private const val MAX_OPEN_MEDIA_ISSUES_LIMIT = 50
private const val UNSCOPED_ENTITY_LOOKUP_LIMIT = 5

/**
 * Lane 2 (`SqlBuilder` + direct JDBC) dual-DB query engine for reported issues metadata hydration,
 * `playback_history` session/reporter correlation, and admin media-details open-issue lookup.
 */
internal class ExposedReportedIssueContextQueries(
    private val readDatabase: Database,
) {
    suspend fun resolveMediaMetadataForEntities(
        entityIds: Collection<Long>,
    ): Either<MiruError.PersistenceError, Map<Long, ReportedIssueEntityMetadata>> {
        val uniqueIds = entityIds.distinct()
        if (uniqueIds.isEmpty()) return Either.Right(emptyMap())
        return readDatabase.exposedReadQuery("reported_issues_resolve_entity_metadata") {
            val dialect = SqlDialectOps.forDatabase(readDatabase)
            val out = HashMap<Long, ReportedIssueEntityMetadata>(uniqueIds.size)
            for (chunk in uniqueIds.chunked(REPORTED_ISSUE_META_CHUNK_SIZE)) {
                val primaryLiveByEntity = loadPrimaryLiveEntityKeys(chunk, dialect)
                buildSql(dialect) {
                    append(
                        """
                        SELECT id, title, year, live_server_id, live_rating_key, thumb_path, is_available
                        FROM media_entities
                        WHERE
                        """.trimIndent() + " ",
                    )
                    inLongs("id", chunk)
                }.forEachRow(this, dialect) { rs ->
                    val entityId = rs.getLong("id")
                    val liveKey = primaryLiveByEntity[entityId]
                    val entityAvailable = rs.getBoolean("is_available")
                    out[entityId] =
                        when {
                            liveKey != null ->
                                ReportedIssueEntityMetadata(
                                    entityId = entityId,
                                    title = rs.getString("title")?.trim()?.takeIf(String::isNotEmpty),
                                    year = (rs.getObject("year") as? Number)?.toInt()?.takeIf { it > 0 },
                                    liveServerId = liveKey.first,
                                    liveRatingKey = liveKey.second,
                                    thumbPath = liveKey.third,
                                    isAvailable = true,
                                )
                            entityAvailable ->
                                ReportedIssueEntityMetadata(
                                    entityId = entityId,
                                    title = rs.getString("title")?.trim()?.takeIf(String::isNotEmpty),
                                    year = (rs.getObject("year") as? Number)?.toInt()?.takeIf { it > 0 },
                                    liveServerId = rs.getString("live_server_id")?.trim()?.takeIf(String::isNotEmpty),
                                    liveRatingKey = rs.getString("live_rating_key")?.trim()?.takeIf(String::isNotEmpty),
                                    thumbPath = rs.getString("thumb_path")?.trim()?.takeIf(String::isNotEmpty),
                                    isAvailable = true,
                                )
                            else ->
                                ReportedIssueEntityMetadata(
                                    entityId = entityId,
                                    title = rs.getString("title")?.trim()?.takeIf(String::isNotEmpty),
                                    year = (rs.getObject("year") as? Number)?.toInt()?.takeIf { it > 0 },
                                    isAvailable = false,
                                )
                        }
                }
            }
            out
        }
    }

    suspend fun findCorrelatedPlays(
        issue: ReportedIssueCacheRecord,
        linkedMediaUserIds: Set<String>,
        limit: Int,
    ): Either<MiruError.PersistenceError, List<ReportedIssueCorrelatedPlayRecord>> {
        val safeLimit = limit.coerceIn(1, CORRELATED_PLAYS_MAX_LIMIT)
        val rawSessionId = issue.playbackSessionId?.trim()?.takeIf(String::isNotEmpty)
        val serverId = issue.serverId?.trim()?.takeIf(String::isNotEmpty)
        val sessionImportKey =
            if (rawSessionId != null && serverId != null) {
                "${issue.sourceType.trim().lowercase(Locale.ROOT)}-native:$serverId:$rawSessionId"
            } else {
                null
            }
        val candidateUserIds =
            linkedSetOf<String>().apply {
                issue.miruUserId?.trim()?.takeIf(String::isNotEmpty)?.let(::add)
                linkedMediaUserIds.mapNotNullTo(this) { it.trim().takeIf(String::isNotEmpty) }
            }.toList()
        val mediaEntityId = issue.mediaEntityId

        val hasSessionClause = rawSessionId != null
        val hasReporterWindowClause = mediaEntityId != null && candidateUserIds.isNotEmpty() && issue.reportedAtMs > 0L
        if (!hasSessionClause && !hasReporterWindowClause) {
            return Either.Right(emptyList())
        }

        val windowStartMs = (issue.reportedAtMs - CORRELATED_PLAYS_LOOKBACK_MS).coerceAtLeast(0L)
        val windowEndMs = issue.reportedAtMs + CORRELATED_PLAYS_CLOCK_SKEW_MS

        return readDatabase.exposedReadQuery("reported_issues_find_correlated_plays") {
            val dialect = SqlDialectOps.forDatabase(readDatabase)
            buildSql(dialect) {
                appendCorrelatedPlaysSelect(rawSessionId, serverId, sessionImportKey)
                appendCorrelatedPlaysWhere(
                    rawSessionId = rawSessionId,
                    serverId = serverId,
                    sessionImportKey = sessionImportKey,
                    mediaEntityId = mediaEntityId,
                    candidateUserIds = candidateUserIds,
                    windowStartMs = windowStartMs,
                    windowEndMs = windowEndMs,
                )
                append(" ORDER BY matched_by_session DESC, ph.stopped_at_ms DESC, ph.id DESC LIMIT ")
                param(safeLimit)
            }.query(this, dialect) { rs ->
                val rows = mutableListOf<ReportedIssueCorrelatedPlayRecord>()
                while (rs.next()) {
                    rows += rs.toCorrelatedPlayRecord()
                }
                rows
            }
        }
    }

    private fun SqlBuilder.appendCorrelatedPlaysSelect(
        rawSessionId: String?,
        serverId: String?,
        sessionImportKey: String?,
    ) {
        append(
            """
            SELECT
                ph.id,
                ph.server_id,
                ph.user_id,
                u.username,
                u.display_name,
                u.alias,
                u.deactivated_at_ms,
                aa.display_name AS account_display_name,
                ph.rating_key,
                hmd.media_type,
                hmd.title,
                hmd.parent_index,
                hmd.media_index,
                hmd.duration_ms,
                ph.view_offset_ms,
                ph.watched_duration_sec,
                ph.paused_duration_sec,
                ph.completion_percent,
                ph.is_watched,
                ph.started_at_ms,
                ph.stopped_at_ms,
                hspd.stream_decision,
                hspd.video_decision,
                hspd.audio_decision,
                hspd.hw_transcode,
                hspd.video_codec,
                hspd.audio_codec,
                hspd.video_resolution,
                ph.bandwidth_kbps,
                hspd.transcode_video_codec,
                hspd.transcode_audio_codec,
                hspd.container,
                hspd.transcode_container,
                hspd.subtitle_decision,
                hdd.player_name,
                hdd.player_platform,
                hdd.player_product,
                hdd.player_machine_id,
                ph.ip_address,
                ph.location,
            """.trimIndent() + " ",
        )
        if (rawSessionId != null) {
            append("CASE WHEN ")
            appendSessionMatchPredicate(rawSessionId, serverId, sessionImportKey)
            append(" THEN 1 ELSE 0 END AS matched_by_session ")
        } else {
            append("0 AS matched_by_session ")
        }
        append(
            """
            FROM playback_history ph
            JOIN users u ON u.id = ph.user_id
            JOIN history_media_dim hmd ON hmd.id = ph.media_dim_id
            JOIN history_device_dim hdd ON hdd.id = ph.device_dim_id
            JOIN history_stream_profile_dim hspd ON hspd.id = ph.stream_profile_dim_id
            LEFT JOIN media_entities hme ON hme.id = hmd.media_entity_id
            LEFT JOIN auth_account_media_users aamu ON aamu.media_user_id = ph.user_id
            LEFT JOIN auth_accounts aa ON aa.id = aamu.account_id
            """.trimIndent(),
        )
    }

    @Suppress("LongParameterList")
    private fun SqlBuilder.appendCorrelatedPlaysWhere(
        rawSessionId: String?,
        serverId: String?,
        sessionImportKey: String?,
        mediaEntityId: Long?,
        candidateUserIds: List<String>,
        windowStartMs: Long,
        windowEndMs: Long,
    ) {
        append(" WHERE (")
        val hasWindow =
            mediaEntityId != null && candidateUserIds.isNotEmpty() && windowEndMs > CORRELATED_PLAYS_CLOCK_SKEW_MS
        if (rawSessionId != null) {
            appendSessionMatchPredicate(rawSessionId, serverId, sessionImportKey)
        }
        if (rawSessionId != null && hasWindow) {
            append(" OR ")
        }
        if (mediaEntityId != null && hasWindow) {
            append("((hmd.media_entity_id = ")
            param(mediaEntityId)
            append(" OR hme.parent_entity_id = ")
            param(mediaEntityId)
            append(") AND ")
            inStrings("ph.user_id", candidateUserIds)
            append(" AND ph.started_at_ms <= ")
            param(windowEndMs)
            append(" AND ph.stopped_at_ms >= ")
            param(windowStartMs)
            append(")")
        }
        append(")")
    }

    suspend fun findOpenIssuesForMedia(
        input: ReportedIssueMediaLookupInput,
    ): Either<MiruError.PersistenceError, List<ReportedIssueCacheRecord>> =
        readDatabase.exposedReadQuery("reported_issues_find_open_for_media") {
            val activeSources = input.activeSources
            val trackerOnlySources = input.trackerOnlySources
            if (activeSources != null && activeSources.isEmpty() && trackerOnlySources.isEmpty()) {
                return@exposedReadQuery emptyList()
            }
            val normalizedServerId = input.serverId?.trim()?.takeIf(String::isNotEmpty)
            val normalizedRootKey = input.rootRatingKey?.trim()?.takeIf(String::isNotEmpty)
            val normalizedItemKey = input.itemRatingKey.trim().takeIf(String::isNotEmpty)
            val liveTmdbId = input.liveTmdbId?.takeIf { it > 0L }
            val liveTvdbId = input.liveTvdbId?.takeIf { it > 0L }
            val liveImdbId = input.liveImdbId?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty)
            val safeLimit = input.limit.coerceIn(1, MAX_OPEN_MEDIA_ISSUES_LIMIT)

            val graphMediaType = input.mediaType.toGraphMediaType()
            val entity =
                resolveCanonicalEntity(
                    mediaType = input.mediaType,
                    graphMediaType = graphMediaType,
                    serverId = normalizedServerId,
                    rootRatingKey = normalizedRootKey,
                    itemRatingKey = normalizedItemKey,
                    liveTmdbId = liveTmdbId,
                    liveTvdbId = liveTvdbId,
                    liveImdbId = liveImdbId,
                    showTitleFallback = input.showTitleFallback,
                )
            val entityGuids = entity?.let { loadEntityGuids(it) }.orEmpty()
            val resolvedTmdbId = liveTmdbId ?: extractNumericGuid(entityGuids, "tmdb://")
            val resolvedTvdbId = liveTvdbId ?: extractNumericGuid(entityGuids, "tvdb://")
            val resolvedImdbId = liveImdbId ?: extractTextGuid(entityGuids, "imdb://")
            val hasResolvedIdentifier =
                entity != null || listOfNotNull(resolvedTmdbId, resolvedTvdbId, resolvedImdbId).isNotEmpty()
            val fallbackKeys =
                if (!hasResolvedIdentifier || normalizedServerId != null) {
                    listOfNotNull(normalizedRootKey, normalizedItemKey).distinct()
                } else {
                    emptyList()
                }
            if (!hasResolvedIdentifier && fallbackKeys.isEmpty()) {
                return@exposedReadQuery emptyList()
            }

            val dialect = SqlDialectOps.forDatabase(readDatabase)
            val openRows =
                buildSql(dialect) {
                    appendOpenIssuesQuery(
                        mediaType = input.mediaType,
                        serverId = normalizedServerId,
                        entityId = entity?.id,
                        tmdbId = resolvedTmdbId,
                        tvdbId = resolvedTvdbId,
                        imdbId = resolvedImdbId,
                        fallbackKeys = fallbackKeys,
                        activeSources = activeSources,
                        trackerOnlySources = trackerOnlySources,
                        limit = safeLimit,
                    )
                }.query(this, dialect) { rs ->
                    val out = mutableListOf<ReportedIssueCacheRecord>()
                    while (rs.next()) {
                        out += rs.toReportedIssueCacheRecord()
                    }
                    out
                }
            if (!input.includeNonOpen || openRows.isEmpty()) {
                return@exposedReadQuery openRows
            }
            val openExternalIds =
                openRows
                    .map { it.externalIssueId.trim() }
                    .filter(String::isNotEmpty)
                    .distinct()
            val openMirrorTargetIds =
                openRows
                    .flatMap { it.allMirrorRefs() }
                    .map { it.externalId.trim() }
                    .filter(String::isNotEmpty)
                    .distinct()
            if (openExternalIds.isEmpty() && openMirrorTargetIds.isEmpty()) {
                return@exposedReadQuery openRows
            }
            val closedPartners =
                buildSql(dialect) {
                    appendClosedMirrorPartnersQuery(
                        activeSources = activeSources,
                        trackerOnlySources = trackerOnlySources,
                        openExternalIds = openExternalIds,
                        openMirrorTargetIds = openMirrorTargetIds,
                    )
                }.query(this, dialect) { rs ->
                    val out = mutableListOf<ReportedIssueCacheRecord>()
                    while (rs.next()) {
                        out += rs.toReportedIssueCacheRecord()
                    }
                    out
                }
            if (closedPartners.isEmpty()) {
                openRows
            } else {
                (openRows + closedPartners).distinctBy { it.id }
            }
        }

    @Suppress("LongParameterList")
    private fun SqlBuilder.appendOpenIssuesQuery(
        mediaType: CanonicalMediaType,
        serverId: String?,
        entityId: Long?,
        tmdbId: Long?,
        tvdbId: Long?,
        imdbId: String?,
        fallbackKeys: List<String>,
        activeSources: Set<Pair<String, String>>? = null,
        trackerOnlySources: Set<Pair<String, String>> = emptySet(),
        limit: Int,
    ) {
        append(
            """
            SELECT
                ri.id,
                ri.source_type,
                ri.source_instance_id,
                ri.server_id,
                ri.external_issue_id,
                ri.revision,
                ri.status,
                ri.category,
                ri.media_type,
                ri.title,
                ri.episode_title,
                ri.year,
                ri.season_number,
                ri.episode_number,
                ri.tmdb_id,
                ri.tvdb_id,
                ri.imdb_id,
                ri.source_content_id,
                ri.source_series_id,
                ri.media_entity_id,
                ri.miru_user_id,
                ri.miru_account_id,
                ri.reporter_display_name,
                ri.report_count,
                ri.summary_text,
                ri.resolution_note,
                ri.mirrored_provider_hint,
                ri.mirrored_external_id,
                ri.mirrored_external_url,
                ri.playback_session_id,
                ri.detail_json,
                ri.reported_at_ms,
                ri.updated_at_ms,
                ri.resolved_at_ms,
                ri.first_seen_at_ms,
                ri.synced_at_ms,
                ri.filing_ref,
                ri.status_generation,
                ri.tracker_managed
            FROM reported_issues_cache ri
            LEFT JOIN media_entities ime ON ime.id = ri.media_entity_id
            WHERE ri.status = 'open'
            """.trimIndent(),
        )
        when (mediaType) {
            CanonicalMediaType.MOVIE -> append(" AND ri.media_type = 'movie'")
            CanonicalMediaType.SHOW,
            CanonicalMediaType.SEASON,
            CanonicalMediaType.EPISODE,
            -> append(" AND ri.media_type IN ('show', 'season', 'episode')")
            CanonicalMediaType.OTHER -> Unit
        }
        appendSourceScopeFilter(activeSources = activeSources, trackerOnlySources = trackerOnlySources)
        append(" AND (")
        var addedClause = false
        fun appendOr() {
            if (addedClause) append(" OR ")
            addedClause = true
        }
        if (entityId != null) {
            appendOr()
            append("(ri.media_entity_id = ")
            param(entityId)
            append(" OR ime.parent_entity_id = ")
            param(entityId)
            append(")")
        }
        if (tmdbId != null) {
            appendOr()
            append("ri.tmdb_id = ")
            param(tmdbId)
        }
        if (tvdbId != null) {
            appendOr()
            append("ri.tvdb_id = ")
            param(tvdbId)
        }
        if (imdbId != null) {
            appendOr()
            append("LOWER(ri.imdb_id) = ")
            param(imdbId)
        }
        if (fallbackKeys.isNotEmpty()) {
            appendOr()
            append("(")
            if (serverId != null) {
                append("ri.server_id = ")
                param(serverId)
                append(" AND (")
            }
            inStrings("ri.source_content_id", fallbackKeys)
            append(" OR ")
            inStrings("ri.source_series_id", fallbackKeys)
            if (serverId != null) {
                append(")")
            }
            append(")")
        }
        append(") ORDER BY ri.reported_at_ms DESC, ri.id DESC LIMIT ")
        param(limit)
    }

    private fun SqlBuilder.appendClosedMirrorPartnersQuery(
        activeSources: Set<Pair<String, String>>?,
        trackerOnlySources: Set<Pair<String, String>> = emptySet(),
        openExternalIds: List<String>,
        openMirrorTargetIds: List<String>,
    ) {
        append(
            """
            SELECT
                ri.id,
                ri.source_type,
                ri.source_instance_id,
                ri.server_id,
                ri.external_issue_id,
                ri.revision,
                ri.status,
                ri.category,
                ri.media_type,
                ri.title,
                ri.episode_title,
                ri.year,
                ri.season_number,
                ri.episode_number,
                ri.tmdb_id,
                ri.tvdb_id,
                ri.imdb_id,
                ri.source_content_id,
                ri.source_series_id,
                ri.media_entity_id,
                ri.miru_user_id,
                ri.miru_account_id,
                ri.reporter_display_name,
                ri.report_count,
                ri.summary_text,
                ri.resolution_note,
                ri.mirrored_provider_hint,
                ri.mirrored_external_id,
                ri.mirrored_external_url,
                ri.playback_session_id,
                ri.detail_json,
                ri.reported_at_ms,
                ri.updated_at_ms,
                ri.resolved_at_ms,
                ri.first_seen_at_ms,
                ri.synced_at_ms,
                ri.filing_ref,
                ri.status_generation,
                ri.tracker_managed
            FROM reported_issues_cache ri
            WHERE ri.status <> 'open'
            """.trimIndent(),
        )
        appendSourceScopeFilter(activeSources = activeSources, trackerOnlySources = trackerOnlySources)
        append(" AND (")
        var addedClause = false
        if (openExternalIds.isNotEmpty()) {
            inStrings("ri.mirrored_external_id", openExternalIds)
            addedClause = true
        }
        if (openMirrorTargetIds.isNotEmpty()) {
            if (addedClause) append(" OR ")
            inStrings("ri.external_issue_id", openMirrorTargetIds)
        }
        append(")")
    }

    private fun extractTextGuid(
        guids: List<String>,
        prefix: String,
    ): String? =
        guids.firstNotNullOfOrNull { guid ->
            if (guid.startsWith(prefix, ignoreCase = true)) {
                guid.substringAfter("://").trim().lowercase(Locale.ROOT).takeIf(String::isNotEmpty)
            } else {
                null
            }
        }

    private fun SqlBuilder.appendSessionMatchPredicate(
        rawSessionId: String,
        serverId: String?,
        sessionImportKey: String?,
    ) {
        append("(")
        if (serverId != null) {
            append("(ph.server_id = ")
            param(serverId)
            append(" AND (ph.external_import_key = ")
            param(rawSessionId)
            if (sessionImportKey != null && sessionImportKey != rawSessionId) {
                append(" OR ph.external_import_key = ")
                param(sessionImportKey)
            }
            append(" OR ph.live_session_key = ")
            param(rawSessionId)
            append("))")
        } else {
            append("ph.external_import_key = ")
            param(rawSessionId)
            if (sessionImportKey != null && sessionImportKey != rawSessionId) {
                append(" OR ph.external_import_key = ")
                param(sessionImportKey)
            }
        }
        append(")")
    }

    private fun JdbcTransaction.loadPrimaryLiveEntityKeys(
        chunk: List<Long>,
        dialect: SqlDialectOps,
    ): Map<Long, Triple<String, String, String?>> {
        val primaryLiveByEntity = HashMap<Long, Triple<String, String, String?>>(chunk.size)
        buildSql(dialect) {
            append(
                """
                SELECT entity_id, server_id, rating_key, thumb_path
                FROM media_entity_keys
                WHERE
                """.trimIndent() + " ",
            )
            inLongs("entity_id", chunk)
            append(
                " AND is_live = ${dialect.trueLiteral} " +
                    "ORDER BY entity_id ASC, " +
                    "CASE WHEN thumb_path IS NOT NULL AND TRIM(thumb_path) <> '' THEN 0 ELSE 1 END ASC, " +
                    "server_id ASC, rating_key ASC",
            )
        }.forEachRow(this, dialect) { rs ->
            val entityId = rs.getLong("entity_id")
            if (entityId in primaryLiveByEntity) return@forEachRow
            val serverId = rs.getString("server_id")?.trim()?.takeIf(String::isNotEmpty) ?: return@forEachRow
            val ratingKey = rs.getString("rating_key")?.trim()?.takeIf(String::isNotEmpty) ?: return@forEachRow
            val thumbPath = rs.getString("thumb_path")?.trim()?.takeIf(String::isNotEmpty)
            primaryLiveByEntity[entityId] = Triple(serverId, ratingKey, thumbPath)
        }
        return primaryLiveByEntity
    }

    @Suppress("LongParameterList")
    private fun JdbcTransaction.resolveCanonicalEntity(
        mediaType: CanonicalMediaType,
        graphMediaType: String,
        serverId: String?,
        rootRatingKey: String?,
        itemRatingKey: String?,
        liveTmdbId: Long?,
        liveTvdbId: Long?,
        liveImdbId: String?,
        showTitleFallback: String?,
    ): ResolvedEntityRef? {
        val isTv = graphMediaType == "show"
        if (rootRatingKey != null) {
            lookupEntityByRatingKey(serverId, rootRatingKey, graphMediaType)?.let { return it }
        }
        if (itemRatingKey != null && itemRatingKey != rootRatingKey) {
            lookupEntityByRatingKey(serverId, itemRatingKey, graphMediaType)?.let { return it }
            if (isTv) {
                lookupCachedGrandparentKey(serverId, itemRatingKey)?.let { (gpServerId, gpKey) ->
                    lookupEntityByRatingKey(gpServerId, gpKey, graphMediaType)?.let { return it }
                }
            }
        }
        if (rootRatingKey != null) {
            lookupEntityInHistoryDim(serverId, rootRatingKey, graphMediaType)?.let { return it }
        }
        if (itemRatingKey != null && itemRatingKey != rootRatingKey) {
            lookupEntityInHistoryDim(serverId, itemRatingKey, graphMediaType)?.let { return it }
        }
        if (liveTmdbId != null) {
            lookupEntityByGuid(graphMediaType, "tmdb://$liveTmdbId")?.let { return it }
        }
        if (liveTvdbId != null) {
            lookupEntityByGuid(graphMediaType, "tvdb://$liveTvdbId")?.let { return it }
        }
        if (liveImdbId != null) {
            lookupEntityByGuid(graphMediaType, "imdb://$liveImdbId")?.let { return it }
        }
        if (isTv && !showTitleFallback.isNullOrBlank() && mediaType != CanonicalMediaType.MOVIE) {
            lookupUnambiguousShowByTitle(showTitleFallback)?.let { return it }
        }
        return null
    }

    private fun JdbcTransaction.lookupEntityByRatingKey(
        serverId: String?,
        ratingKey: String,
        targetMediaType: String,
    ): ResolvedEntityRef? {
        val dialect = SqlDialectOps.forDatabase(readDatabase)
        val candidates =
            buildSql(dialect) {
                if (serverId != null) {
                    append(
                        """
                        SELECT e.id, e.media_type, e.provider_guid, e.parent_entity_id
                        FROM media_entity_keys k
                        JOIN media_entities e ON e.id = k.entity_id
                        WHERE k.server_id = :serverId AND k.rating_key = :ratingKey
                        LIMIT 1
                        """.trimIndent(),
                    )
                    bind("serverId", serverId)
                    bind("ratingKey", ratingKey)
                } else {
                    append(
                        """
                        SELECT e.id, e.media_type, e.provider_guid, e.parent_entity_id
                        FROM media_entity_keys k
                        JOIN media_entities e ON e.id = k.entity_id
                        WHERE k.rating_key = :ratingKey
                        ORDER BY k.is_live DESC, k.last_seen_at_ms DESC, k.server_id ASC
                        LIMIT $UNSCOPED_ENTITY_LOOKUP_LIMIT
                        """.trimIndent(),
                    )
                    bind("ratingKey", ratingKey)
                }
            }.query(this, dialect) { rs -> readEntityRows(rs) }
        return resolveTargetEntityFromCandidates(candidates, targetMediaType)
    }

    private fun JdbcTransaction.lookupCachedGrandparentKey(
        serverId: String?,
        ratingKey: String,
    ): Pair<String, String>? {
        val dialect = SqlDialectOps.forDatabase(readDatabase)
        return buildSql(dialect) {
            if (serverId != null) {
                append(
                    """
                    SELECT server_id, grandparent_rating_key
                    FROM media_items_cache
                    WHERE server_id = :serverId AND rating_key = :ratingKey AND grandparent_rating_key IS NOT NULL
                    LIMIT 1
                    """.trimIndent(),
                )
                bind("serverId", serverId)
                bind("ratingKey", ratingKey)
            } else {
                append(
                    """
                    SELECT server_id, grandparent_rating_key
                    FROM media_items_cache
                    WHERE rating_key = :ratingKey AND grandparent_rating_key IS NOT NULL
                    ORDER BY added_at_ms DESC, server_id ASC
                    LIMIT 1
                    """.trimIndent(),
                )
                bind("ratingKey", ratingKey)
            }
        }.query(this, dialect) { rs ->
            if (rs.next()) {
                val sid = rs.getString("server_id")?.trim()?.takeIf(String::isNotEmpty)
                val gp = rs.getString("grandparent_rating_key")?.trim()?.takeIf(String::isNotEmpty)
                if (sid != null && gp != null) sid to gp else null
            } else {
                null
            }
        }
    }

    private fun JdbcTransaction.lookupEntityInHistoryDim(
        serverId: String?,
        ratingKey: String,
        targetMediaType: String,
    ): ResolvedEntityRef? {
        val dialect = SqlDialectOps.forDatabase(readDatabase)
        val candidates =
            buildSql(dialect) {
                if (serverId != null) {
                    bind("serverId", serverId)
                }
                bind("ratingKey", ratingKey)
                val serverClause = if (serverId != null) "h.server_id = :serverId AND " else ""
                append(
                    """
                    SELECT e.id, e.media_type, e.provider_guid, e.parent_entity_id
                    FROM history_media_dim h
                    JOIN media_entities e ON e.id = h.media_entity_id
                    WHERE ${serverClause}h.rating_key = :ratingKey
                    ORDER BY h.id DESC
                    LIMIT $UNSCOPED_ENTITY_LOOKUP_LIMIT
                    """.trimIndent(),
                )
            }.query(this, dialect) { rs -> readEntityRows(rs) }
        return resolveTargetEntityFromCandidates(candidates, targetMediaType)
    }

    private fun JdbcTransaction.lookupEntityByGuid(
        targetMediaType: String,
        guid: String,
    ): ResolvedEntityRef? {
        val dialect = SqlDialectOps.forDatabase(readDatabase)
        return buildSql(dialect) {
            append(
                """
                SELECT e.id, e.provider_guid
                FROM media_entity_guids g
                JOIN media_entities e ON e.id = g.entity_id
                WHERE g.media_type = :mediaType AND LOWER(g.provider_guid) = :guid
                LIMIT 1
                """.trimIndent(),
            )
            bind("mediaType", targetMediaType)
            bind("guid", guid.lowercase(Locale.ROOT))
        }.query(this, dialect) { rs ->
            if (rs.next()) {
                ResolvedEntityRef(
                    id = rs.getLong("id"),
                    providerGuid = rs.getString("provider_guid")?.trim()?.takeIf(String::isNotEmpty),
                )
            } else {
                null
            }
        }
    }

    private fun JdbcTransaction.lookupUnambiguousShowByTitle(rawTitle: String): ResolvedEntityRef? {
        val normTitle = foldTitleForGraph(rawTitle).takeIf { it.isNotEmpty() } ?: return null
        val dialect = SqlDialectOps.forDatabase(readDatabase)
        val matches =
            buildSql(dialect) {
                append(
                    """
                    SELECT id, provider_guid
                    FROM media_entities
                    WHERE media_type = 'show' AND norm_title = :normTitle
                    LIMIT 2
                    """.trimIndent(),
                )
                bind("normTitle", normTitle)
            }.query(this, dialect) { rs ->
                val list = ArrayList<ResolvedEntityRef>(2)
                while (rs.next()) {
                    list +=
                        ResolvedEntityRef(
                            id = rs.getLong("id"),
                            providerGuid = rs.getString("provider_guid")?.trim()?.takeIf(String::isNotEmpty),
                        )
                }
                list
            }
        return matches.singleOrNull()
    }

    private fun JdbcTransaction.resolveTargetEntityFromCandidates(
        candidates: List<RawEntityRow>,
        targetMediaType: String,
    ): ResolvedEntityRef? {
        if (candidates.isEmpty()) return null
        candidates.firstOrNull { it.mediaType == targetMediaType }?.let { direct ->
            return ResolvedEntityRef(id = direct.id, providerGuid = direct.providerGuid)
        }
        val parentIds = candidates.mapNotNull { it.parentEntityId }.distinct()
        for (parentId in parentIds) {
            val parent = loadEntityById(parentId)
            if (parent != null && parent.mediaType == targetMediaType) {
                return ResolvedEntityRef(id = parent.id, providerGuid = parent.providerGuid)
            }
        }
        return null
    }

    private fun JdbcTransaction.loadEntityById(entityId: Long): RawEntityRow? {
        val dialect = SqlDialectOps.forDatabase(readDatabase)
        return buildSql(dialect) {
            append(
                """
                SELECT id, media_type, provider_guid, parent_entity_id
                FROM media_entities
                WHERE id = :entityId
                LIMIT 1
                """.trimIndent(),
            )
            bind("entityId", entityId)
        }.query(this, dialect) { rs -> readEntityRows(rs).singleOrNull() }
    }

    private fun JdbcTransaction.loadEntityGuids(entity: ResolvedEntityRef): List<String> {
        val dialect = SqlDialectOps.forDatabase(readDatabase)
        val out = ArrayList<String>(4)
        entity.providerGuid?.let(out::add)
        buildSql(dialect) {
            append("SELECT provider_guid FROM media_entity_guids WHERE entity_id = :entityId")
            bind("entityId", entity.id)
        }.forEachRow(this, dialect) { rs ->
            rs.getString("provider_guid")?.trim()?.takeIf(String::isNotEmpty)?.let(out::add)
        }
        return out.distinct()
    }

    private fun readEntityRows(rs: ResultSet): List<RawEntityRow> {
        val rows = ArrayList<RawEntityRow>(2)
        while (rs.next()) {
            rows +=
                RawEntityRow(
                    id = rs.getLong("id"),
                    mediaType = rs.getString("media_type")?.trim()?.lowercase(Locale.ROOT).orEmpty(),
                    providerGuid = rs.getString("provider_guid")?.trim()?.takeIf(String::isNotEmpty),
                    parentEntityId = (rs.getObject("parent_entity_id") as? Number)?.toLong(),
                )
        }
        return rows
    }

    private fun ResultSet.toReportedIssueCacheRecord(): ReportedIssueCacheRecord =
        ReportedIssueCacheRecord(
            id = getString("id"),
            sourceType = getString("source_type"),
            sourceInstanceId = getString("source_instance_id"),
            serverId = getString("server_id"),
            externalIssueId = getString("external_issue_id"),
            revision = getString("revision"),
            status = CanonicalIssueStatus.parse(getString("status")),
            category = CanonicalIssueCategory.parse(getString("category")),
            mediaType = CanonicalMediaType.parse(getString("media_type")),
            title = getString("title"),
            episodeTitle = getString("episode_title"),
            year = (getObject("year") as? Number)?.toInt(),
            seasonNumber = (getObject("season_number") as? Number)?.toInt(),
            episodeNumber = (getObject("episode_number") as? Number)?.toInt(),
            tmdbId = (getObject("tmdb_id") as? Number)?.toLong(),
            tvdbId = (getObject("tvdb_id") as? Number)?.toLong(),
            imdbId = getString("imdb_id"),
            sourceContentId = getString("source_content_id"),
            sourceSeriesId = getString("source_series_id"),
            mediaEntityId = (getObject("media_entity_id") as? Number)?.toLong(),
            miruUserId = getString("miru_user_id"),
            miruAccountId = getString("miru_account_id"),
            reporterDisplayName = getString("reporter_display_name"),
            reportCount = getInt("report_count"),
            summaryText = getString("summary_text"),
            resolutionNote = getString("resolution_note"),
            mirroredProviderHint = getString("mirrored_provider_hint"),
            mirroredExternalId = getString("mirrored_external_id"),
            mirroredExternalUrl = getString("mirrored_external_url"),
            playbackSessionId = getString("playback_session_id"),
            detail = ReportedIssueJsonCodec.decodeDetail(getString("detail_json")),
            reportedAtMs = getLong("reported_at_ms"),
            updatedAtMs = getLong("updated_at_ms"),
            resolvedAtMs = (getObject("resolved_at_ms") as? Number)?.toLong(),
            firstSeenAtMs = getLong("first_seen_at_ms"),
            syncedAtMs = getLong("synced_at_ms"),
            filingRef = getString("filing_ref"),
            statusGeneration = (getObject("status_generation") as? Number)?.toLong() ?: 0L,
            trackerManaged =
                when (val raw = getObject("tracker_managed")) {
                    is Boolean -> raw
                    is Number -> raw.toInt() != 0
                    else -> false
                },
        )

    private fun SqlBuilder.appendSourceScopeFilter(
        activeSources: Set<Pair<String, String>>?,
        trackerOnlySources: Set<Pair<String, String>>,
    ) {
        if (activeSources == null && trackerOnlySources.isEmpty()) return
        append(" AND (")
        var wroteClause = false
        activeSources.orEmpty().forEach { (srcType, srcInstanceId) ->
            if (wroteClause) append(" OR ")
            wroteClause = true
            append("(LOWER(ri.source_type) = ")
            param(srcType.lowercase(Locale.ROOT))
            append(" AND ri.source_instance_id = ")
            param(srcInstanceId)
            append(")")
        }
        trackerOnlySources.forEach { (srcType, srcInstanceId) ->
            if (wroteClause) append(" OR ")
            wroteClause = true
            append("(LOWER(ri.source_type) = ")
            param(srcType.lowercase(Locale.ROOT))
            append(" AND ri.source_instance_id = ")
            param(srcInstanceId)
            append(" AND ri.tracker_managed = ${dialect.trueLiteral})")
        }
        if (!wroteClause) {
            append("1 = 0")
        }
        append(")")
    }

    private fun ResultSet.toCorrelatedPlayRecord(): ReportedIssueCorrelatedPlayRecord {
        val deactivatedAtMs = (getObject("deactivated_at_ms") as? Number)?.toLong()
        return ReportedIssueCorrelatedPlayRecord(
            id = getString("id"),
            serverId = getString("server_id"),
            userId = getString("user_id"),
            username = getString("username"),
            displayName = getString("display_name"),
            alias = getString("alias"),
            accountDisplayName = getString("account_display_name"),
            userDeactivated = deactivatedAtMs != null,
            ratingKey = getString("rating_key"),
            mediaType = getString("media_type"),
            title = getString("title"),
            parentIndex = (getObject("parent_index") as? Number)?.toInt(),
            mediaIndex = (getObject("media_index") as? Number)?.toInt(),
            durationMs = getLong("duration_ms"),
            viewOffsetMs = getLong("view_offset_ms"),
            watchedDurationSec = getInt("watched_duration_sec"),
            pausedDurationSec = getInt("paused_duration_sec"),
            completionPercent = getDouble("completion_percent"),
            isWatched = getBoolean("is_watched"),
            startedAtMs = getLong("started_at_ms"),
            stoppedAtMs = getLong("stopped_at_ms"),
            streamDecision = getString("stream_decision"),
            videoDecision = getString("video_decision"),
            audioDecision = getString("audio_decision"),
            hwTranscode = getBoolean("hw_transcode"),
            videoCodec = getString("video_codec"),
            audioCodec = getString("audio_codec"),
            videoResolution = getString("video_resolution"),
            bandwidthKbps = (getObject("bandwidth_kbps") as? Number)?.toInt(),
            transcodeVideoCodec = getString("transcode_video_codec"),
            transcodeAudioCodec = getString("transcode_audio_codec"),
            container = getString("container"),
            transcodeContainer = getString("transcode_container"),
            subtitleDecision = getString("subtitle_decision"),
            playerName = getString("player_name"),
            playerPlatform = getString("player_platform"),
            playerProduct = getString("player_product"),
            playerMachineId = getString("player_machine_id"),
            ipAddress = getString("ip_address"),
            location = getString("location"),
            matchedBySessionId = getInt("matched_by_session") == 1,
        )
    }

    private fun CanonicalMediaType.toGraphMediaType(): String =
        when (this) {
            CanonicalMediaType.MOVIE -> "movie"
            CanonicalMediaType.SHOW,
            CanonicalMediaType.SEASON,
            CanonicalMediaType.EPISODE,
            -> "show"
            CanonicalMediaType.OTHER -> "movie"
        }

    private fun extractNumericGuid(
        guids: List<String>,
        prefix: String,
    ): Long? =
        guids.firstNotNullOfOrNull { guid ->
            if (guid.startsWith(prefix, ignoreCase = true)) {
                guid.substringAfter("://").trim().toLongOrNull()?.takeIf { it > 0L }
            } else {
                null
            }
        }

    private data class RawEntityRow(
        val id: Long,
        val mediaType: String,
        val providerGuid: String?,
        val parentEntityId: Long?,
    )

    private data class ResolvedEntityRef(
        val id: Long,
        val providerGuid: String?,
    )
}
