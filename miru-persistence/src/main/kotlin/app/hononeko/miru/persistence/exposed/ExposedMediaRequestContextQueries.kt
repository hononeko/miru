package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.foldTitleForGraph
import app.hononeko.miru.integration.ExternalMediaType
import app.hononeko.miru.integration.SeerrDeepLinkUrl
import app.hononeko.miru.persistence.SqlDialectOps
import app.hononeko.miru.persistence.buildSql
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.MediaRequestCacheRecord
import app.hononeko.miru.persistence.model.MediaRequestContextRecord
import app.hononeko.miru.persistence.model.MediaRequestDeduplicator
import app.hononeko.miru.persistence.model.MediaRequestMirrorSourceRef
import app.hononeko.miru.persistence.model.MediaRequestProvenanceRecord
import app.hononeko.miru.persistence.model.MediaSeerrLookupInput
import arrow.core.Either
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.ResultSet

private const val MAX_MEDIA_REQUEST_CONTEXT_LIMIT = 50
private const val UNSCOPED_CONTEXT_KEY_LOOKUP_LIMIT = 5

/**
 * Dual-DB (SQLite + PostgreSQL) query engine resolving a movie or TV title's canonical
 * `media_entity_id`, TMDB ID, and deduplicated non-declined/non-failed/non-cancelled
 * `media_requests_cache` rows across all canonical request providers (MRU-324).
 */
internal class ExposedMediaRequestContextQueries(
    private val readDatabase: Database,
) {
    suspend fun findMediaRequestContext(
        input: MediaSeerrLookupInput,
    ): Either<MiruError.PersistenceError, MediaRequestContextRecord> =
        readDatabase.exposedReadQuery("media_requests_find_media_context") {
            val normalizedServerId = input.serverId?.trim()?.takeIf(String::isNotEmpty)
            val normalizedRootKey = input.rootRatingKey?.trim()?.takeIf(String::isNotEmpty)
            val normalizedItemKey = input.itemRatingKey.trim().takeIf(String::isNotEmpty)
            val normalizedLiveTmdb = input.liveTmdbId?.takeIf { it > 0L }
            val safeLimit = input.limit.coerceIn(1, MAX_MEDIA_REQUEST_CONTEXT_LIMIT)

            val entity =
                resolveCanonicalEntity(
                    mediaType = input.mediaType,
                    serverId = normalizedServerId,
                    rootRatingKey = normalizedRootKey,
                    itemRatingKey = normalizedItemKey,
                    liveTmdbId = normalizedLiveTmdb,
                    showTitleFallback = input.showTitleFallback,
                )

            val resolvedTmdbId = normalizedLiveTmdb ?: resolveEntityTmdbId(entity)
            val fallbackKeys =
                if (entity == null && resolvedTmdbId == null) {
                    listOfNotNull(normalizedRootKey, normalizedItemKey).distinct()
                } else {
                    emptyList()
                }

            val activeSources = input.activeSources
            val rawRows =
                if (activeSources != null && activeSources.isEmpty()) {
                    emptyList()
                } else {
                    loadMatchingRequests(
                        mediaType = input.mediaType,
                        mediaEntityId = entity?.id,
                        tmdbId = resolvedTmdbId,
                        fallbackKeys = fallbackKeys,
                        limit = safeLimit * 2,
                        activeSources = activeSources,
                    )
                }
            val deduplicated =
                MediaRequestDeduplicator
                    .deduplicate(rawRows)
                    .take(safeLimit)
                    .map { dedup ->
                        val merged = dedup.merged
                        MediaRequestProvenanceRecord(
                            id = merged.id,
                            sourceType = merged.sourceType,
                            sourceInstanceId = merged.sourceInstanceId,
                            serverId = merged.serverId,
                            externalRequestId = merged.externalRequestId,
                            legacyRequestId = merged.legacyNumericRequestId(),
                            requestStatus = merged.requestStatus,
                            mediaStatus = merged.mediaStatus,
                            is4k = merged.is4k,
                            tmdbId = merged.tmdbId,
                            requesterDisplayName = merged.requesterDisplayName,
                            miruUserId = merged.miruUserId,
                            miruAccountId = merged.miruAccountId,
                            requestedAtMs = merged.requestedAtMs,
                            availableAtMs = merged.availableAtMs,
                            mirroredSources =
                                dedup.mirroredPartners.map { partner ->
                                    MediaRequestMirrorSourceRef(
                                        sourceType = partner.sourceType,
                                        sourceInstanceId = partner.sourceInstanceId,
                                        externalRequestId = partner.externalRequestId,
                                    )
                                },
                        )
                    }

            val effectiveTmdbId = resolvedTmdbId ?: deduplicated.firstNotNullOfOrNull { it.tmdbId }
            MediaRequestContextRecord(
                mediaEntityId = entity?.id,
                tmdbId = effectiveTmdbId,
                requests = deduplicated,
            )
        }

    private fun JdbcTransaction.resolveCanonicalEntity(
        mediaType: ExternalMediaType,
        serverId: String?,
        rootRatingKey: String?,
        itemRatingKey: String?,
        liveTmdbId: Long?,
        showTitleFallback: String?,
    ): ResolvedEntityRef? {
        val targetMediaType = mediaType.miruMediaType

        if (rootRatingKey != null) {
            lookupEntityByRatingKey(serverId, rootRatingKey, targetMediaType)?.let { return it }
        }
        if (itemRatingKey != null && itemRatingKey != rootRatingKey) {
            lookupEntityByRatingKey(serverId, itemRatingKey, targetMediaType)?.let { return it }
            if (mediaType == ExternalMediaType.TV) {
                lookupCachedGrandparentKey(serverId, itemRatingKey)?.let { (gpServerId, gpKey) ->
                    lookupEntityByRatingKey(gpServerId, gpKey, targetMediaType)?.let { return it }
                }
            }
        }
        if (rootRatingKey != null) {
            lookupEntityInHistoryDim(serverId, rootRatingKey, targetMediaType)?.let { return it }
        }
        if (itemRatingKey != null && itemRatingKey != rootRatingKey) {
            lookupEntityInHistoryDim(serverId, itemRatingKey, targetMediaType)?.let { return it }
        }
        if (liveTmdbId != null) {
            lookupEntityByTmdbGuid(targetMediaType, liveTmdbId)?.let { return it }
        }
        if (mediaType == ExternalMediaType.TV && !showTitleFallback.isNullOrBlank()) {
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
                        LIMIT $UNSCOPED_CONTEXT_KEY_LOOKUP_LIMIT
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
                val serverClause =
                    if (serverId != null) {
                        bind("serverId", serverId)
                        "h.server_id = :serverId AND "
                    } else {
                        ""
                    }
                bind("ratingKey", ratingKey)
                append(
                    """
                    SELECT e.id, e.media_type, e.provider_guid, e.parent_entity_id
                    FROM history_media_dim h
                    JOIN media_entities e ON e.id = h.media_entity_id
                    WHERE ${serverClause}h.rating_key = :ratingKey
                    ORDER BY h.id DESC
                    LIMIT $UNSCOPED_CONTEXT_KEY_LOOKUP_LIMIT
                    """.trimIndent(),
                )
            }.query(this, dialect) { rs -> readEntityRows(rs) }
        return resolveTargetEntityFromCandidates(candidates, targetMediaType)
    }

    private fun JdbcTransaction.lookupEntityByTmdbGuid(
        targetMediaType: String,
        tmdbId: Long,
    ): ResolvedEntityRef? {
        val dialect = SqlDialectOps.forDatabase(readDatabase)
        return buildSql(dialect) {
            append(
                """
                SELECT e.id, e.provider_guid
                FROM media_entity_guids g
                JOIN media_entities e ON e.id = g.entity_id
                WHERE g.media_type = :mediaType AND g.provider_guid = :guid
                LIMIT 1
                """.trimIndent(),
            )
            bind("mediaType", targetMediaType)
            bind("guid", "tmdb://$tmdbId")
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

    private fun JdbcTransaction.resolveEntityTmdbId(entity: ResolvedEntityRef?): Long? {
        if (entity == null) return null
        SeerrDeepLinkUrl.extractTmdbIdFromGuid(entity.providerGuid)?.let { return it }
        val dialect = SqlDialectOps.forDatabase(readDatabase)
        val guids =
            buildSql(dialect) {
                append("SELECT provider_guid FROM media_entity_guids WHERE entity_id = :entityId")
                bind("entityId", entity.id)
            }.query(this, dialect) { rs ->
                val list = ArrayList<String>(4)
                while (rs.next()) {
                    rs.getString("provider_guid")?.let { list += it }
                }
                list
            }
        return SeerrDeepLinkUrl.extractTmdbId(guids)
    }

    private fun JdbcTransaction.loadMatchingRequests(
        mediaType: ExternalMediaType,
        mediaEntityId: Long?,
        tmdbId: Long?,
        fallbackKeys: List<String>,
        limit: Int,
        activeSources: Set<Pair<String, String>>? = null,
    ): List<MediaRequestCacheRecord> {
        if (mediaEntityId == null && tmdbId == null && fallbackKeys.isEmpty()) return emptyList()
        if (activeSources != null && activeSources.isEmpty()) return emptyList()
        val dialect = SqlDialectOps.forDatabase(readDatabase)
        return buildSql(dialect) {
            append(
                """
                SELECT
                    r.id,
                    r.source_type,
                    r.source_instance_id,
                    r.server_id,
                    r.external_request_id,
                    r.request_status,
                    r.media_status,
                    r.is_4k,
                    r.media_type,
                    r.title,
                    r.year,
                    r.seasons_json,
                    r.tmdb_id,
                    r.tvdb_id,
                    r.rating_key,
                    r.rating_key_4k,
                    r.jellyfin_media_id,
                    r.jellyfin_media_id_4k,
                    r.media_entity_id,
                    r.external_requester_id,
                    r.miru_user_id,
                    COALESCE(r.miru_account_id, req_link.account_id) AS effective_account_id,
                    r.requester_display_name,
                    r.source_origin,
                    r.mirrored_provider_hint,
                    r.mirrored_external_id,
                    r.detail_json,
                    r.requested_at_ms,
                    r.approved_at_ms,
                    r.available_at_ms,
                    r.updated_at_ms,
                    r.synced_at_ms
                FROM media_requests_cache r
                LEFT JOIN auth_account_media_users req_link ON req_link.media_user_id = r.miru_user_id
                WHERE r.request_status NOT IN ('declined', 'failed', 'cancelled')
                  AND r.media_type =
                """.trimIndent() + " ",
            )
            param(mediaType.wireValue)
            append(" AND ")
            when {
                mediaEntityId != null && tmdbId != null -> {
                    append("(r.media_entity_id = ")
                    param(mediaEntityId)
                    append(" OR r.tmdb_id = ")
                    param(tmdbId)
                    append(")")
                }
                mediaEntityId != null -> {
                    append("r.media_entity_id = ")
                    param(mediaEntityId)
                }
                tmdbId != null -> {
                    append("r.tmdb_id = ")
                    param(tmdbId)
                }
                else -> {
                    append("(")
                    inStrings("r.rating_key", fallbackKeys)
                    append(" OR ")
                    inStrings("r.rating_key_4k", fallbackKeys)
                    append(" OR ")
                    inStrings("r.jellyfin_media_id", fallbackKeys)
                    append(" OR ")
                    inStrings("r.jellyfin_media_id_4k", fallbackKeys)
                    append(")")
                }
            }
            if (activeSources != null) {
                append(" AND (")
                activeSources.forEachIndexed { idx, (srcType, srcInstanceId) ->
                    if (idx > 0) append(" OR ")
                    append("(LOWER(r.source_type) = ")
                    param(srcType.lowercase(java.util.Locale.ROOT))
                    append(" AND r.source_instance_id = ")
                    param(srcInstanceId)
                    append(")")
                }
                append(")")
            }
            append(" ORDER BY r.requested_at_ms DESC, r.id DESC LIMIT ")
            param(limit)
        }.query(this, dialect) { rs ->
            val rows = mutableListOf<MediaRequestCacheRecord>()
            while (rs.next()) {
                rs.toJoinedMediaRequestCacheRecord()?.let { rows += it }
            }
            rows
        }
    }

    private fun readEntityRows(rs: ResultSet): List<RawEntityRow> {
        val rows = ArrayList<RawEntityRow>(2)
        while (rs.next()) {
            rows +=
                RawEntityRow(
                    id = rs.getLong("id"),
                    mediaType = rs.getString("media_type")?.trim()?.lowercase().orEmpty(),
                    providerGuid = rs.getString("provider_guid")?.trim()?.takeIf(String::isNotEmpty),
                    parentEntityId = (rs.getObject("parent_entity_id") as? Number)?.toLong(),
                )
        }
        return rows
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
