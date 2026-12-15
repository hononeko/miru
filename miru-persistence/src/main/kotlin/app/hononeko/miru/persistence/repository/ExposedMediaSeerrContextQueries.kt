package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.foldTitleForGraph
import app.hononeko.miru.integration.ExternalMediaAvailabilityStatus
import app.hononeko.miru.integration.ExternalMediaType
import app.hononeko.miru.integration.ExternalRequestStatus
import app.hononeko.miru.integration.SeerrDeepLinkUrl
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.MediaSeerrContextRecord
import app.hononeko.miru.persistence.model.MediaSeerrLookupInput
import app.hononeko.miru.persistence.model.MediaSeerrRequestRecord
import arrow.core.Either
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import java.sql.ResultSet

private const val MAX_MEDIA_SEERR_LIMIT = 50
private const val UNSCOPED_KEY_LOOKUP_LIMIT = 5

/**
 * Lightweight dual-DB (SQLite + PostgreSQL) query engine resolving a movie or TV title's
 * canonical `media_entity_id`, TMDB ID, and non-declined/non-failed `seerr_requests_cache`
 * rows for `MediaDetailsModal` provenance & deep-links (MRU-264).
 */
@Suppress("TooManyFunctions")
internal class ExposedMediaSeerrContextQueries(
    private val readDatabase: Database,
) {
    suspend fun findMediaSeerrContext(input: MediaSeerrLookupInput): Either<MiruError.PersistenceError, MediaSeerrContextRecord> =
        readDatabase.exposedReadQuery("seerr_find_media_context") {
            val normalizedServerId = input.serverId?.trim()?.takeIf(String::isNotEmpty)
            val normalizedRootKey = input.rootRatingKey?.trim()?.takeIf(String::isNotEmpty)
            val normalizedItemKey = input.itemRatingKey.trim().takeIf(String::isNotEmpty)
            val normalizedLiveTmdb = input.liveTmdbId?.takeIf { it > 0L }
            val safeLimit = input.limit.coerceIn(1, MAX_MEDIA_SEERR_LIMIT)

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

            val requests =
                loadMatchingRequests(
                    mediaType = input.mediaType,
                    mediaEntityId = entity?.id,
                    tmdbId = resolvedTmdbId,
                    fallbackKeys = fallbackKeys,
                    limit = safeLimit,
                )

            val effectiveTmdbId = resolvedTmdbId ?: requests.firstNotNullOfOrNull { it.tmdbId }
            MediaSeerrContextRecord(
                mediaEntityId = entity?.id,
                tmdbId = effectiveTmdbId,
                requests = requests,
            )
        }

    @Suppress("LongParameterList")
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
        val candidates =
            if (serverId != null) {
                val sql =
                    """
                    SELECT e.id, e.media_type, e.provider_guid, e.parent_entity_id
                    FROM media_entity_keys k
                    JOIN media_entities e ON e.id = k.entity_id
                    WHERE k.server_id = ? AND k.rating_key = ?
                    LIMIT 1
                    """.trimIndent()
                exec(
                    sql,
                    args = listOf(TextColumnType() to serverId, TextColumnType() to ratingKey),
                    explicitStatementType = StatementType.SELECT,
                ) { rs -> readEntityRows(rs) }.orEmpty()
            } else {
                val sql =
                    """
                    SELECT e.id, e.media_type, e.provider_guid, e.parent_entity_id
                    FROM media_entity_keys k
                    JOIN media_entities e ON e.id = k.entity_id
                    WHERE k.rating_key = ?
                    ORDER BY k.is_live DESC, k.last_seen_at_ms DESC, k.server_id ASC
                    LIMIT $UNSCOPED_KEY_LOOKUP_LIMIT
                    """.trimIndent()
                exec(
                    sql,
                    args = listOf(TextColumnType() to ratingKey),
                    explicitStatementType = StatementType.SELECT,
                ) { rs -> readEntityRows(rs) }.orEmpty()
            }
        return resolveTargetEntityFromCandidates(candidates, targetMediaType)
    }

    private fun JdbcTransaction.lookupCachedGrandparentKey(
        serverId: String?,
        ratingKey: String,
    ): Pair<String, String>? {
        val sql: String
        val args: List<Pair<IColumnType<*>, Any?>>
        if (serverId != null) {
            sql =
                """
                SELECT server_id, grandparent_rating_key
                FROM media_items_cache
                WHERE server_id = ? AND rating_key = ? AND grandparent_rating_key IS NOT NULL
                LIMIT 1
                """.trimIndent()
            args = listOf(TextColumnType() to serverId, TextColumnType() to ratingKey)
        } else {
            sql =
                """
                SELECT server_id, grandparent_rating_key
                FROM media_items_cache
                WHERE rating_key = ? AND grandparent_rating_key IS NOT NULL
                ORDER BY added_at_ms DESC, server_id ASC
                LIMIT 1
                """.trimIndent()
            args = listOf(TextColumnType() to ratingKey)
        }
        return exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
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
        val args = ArrayList<Pair<IColumnType<*>, Any?>>(2)
        val serverClause =
            if (serverId != null) {
                args += TextColumnType() to serverId
                "h.server_id = ? AND "
            } else {
                ""
            }
        args += TextColumnType() to ratingKey
        val sql =
            """
            SELECT e.id, e.media_type, e.provider_guid, e.parent_entity_id
            FROM history_media_dim h
            JOIN media_entities e ON e.id = h.media_entity_id
            WHERE ${serverClause}h.rating_key = ?
            ORDER BY h.id DESC
            LIMIT $UNSCOPED_KEY_LOOKUP_LIMIT
            """.trimIndent()
        val candidates =
            exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
                readEntityRows(rs)
            }.orEmpty()
        return resolveTargetEntityFromCandidates(candidates, targetMediaType)
    }

    private fun JdbcTransaction.lookupEntityByTmdbGuid(
        targetMediaType: String,
        tmdbId: Long,
    ): ResolvedEntityRef? {
        val sql =
            """
            SELECT e.id, e.provider_guid
            FROM media_entity_guids g
            JOIN media_entities e ON e.id = g.entity_id
            WHERE g.media_type = ? AND g.provider_guid = ?
            LIMIT 1
            """.trimIndent()
        return exec(
            sql,
            args = listOf(TextColumnType() to targetMediaType, TextColumnType() to "tmdb://$tmdbId"),
            explicitStatementType = StatementType.SELECT,
        ) { rs ->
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
        val sql =
            """
            SELECT id, provider_guid
            FROM media_entities
            WHERE media_type = 'show' AND norm_title = ?
            LIMIT 2
            """.trimIndent()
        val matches =
            exec(
                sql,
                args = listOf(TextColumnType() to normTitle),
                explicitStatementType = StatementType.SELECT,
            ) { rs ->
                val list = ArrayList<ResolvedEntityRef>(2)
                while (rs.next()) {
                    list +=
                        ResolvedEntityRef(
                            id = rs.getLong("id"),
                            providerGuid = rs.getString("provider_guid")?.trim()?.takeIf(String::isNotEmpty),
                        )
                }
                list
            }.orEmpty()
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
        val sql =
            """
            SELECT id, media_type, provider_guid, parent_entity_id
            FROM media_entities
            WHERE id = ?
            LIMIT 1
            """.trimIndent()
        return exec(
            sql,
            args = listOf(LongColumnType() to entityId),
            explicitStatementType = StatementType.SELECT,
        ) { rs ->
            readEntityRows(rs).singleOrNull()
        }
    }

    private fun JdbcTransaction.resolveEntityTmdbId(entity: ResolvedEntityRef?): Long? {
        if (entity == null) return null
        SeerrDeepLinkUrl.extractTmdbIdFromGuid(entity.providerGuid)?.let { return it }
        val sql = "SELECT provider_guid FROM media_entity_guids WHERE entity_id = ?"
        val guids =
            exec(
                sql,
                args = listOf(LongColumnType() to entity.id),
                explicitStatementType = StatementType.SELECT,
            ) { rs ->
                val list = ArrayList<String>(4)
                while (rs.next()) {
                    rs.getString("provider_guid")?.let { list += it }
                }
                list
            }.orEmpty()
        return SeerrDeepLinkUrl.extractTmdbId(guids)
    }

    private fun JdbcTransaction.loadMatchingRequests(
        mediaType: ExternalMediaType,
        mediaEntityId: Long?,
        tmdbId: Long?,
        fallbackKeys: List<String>,
        limit: Int,
    ): List<MediaSeerrRequestRecord> {
        val args = ArrayList<Pair<IColumnType<*>, Any?>>()
        args += TextColumnType() to mediaType.wireValue

        val matchClause =
            when {
                mediaEntityId != null && tmdbId != null -> {
                    args += LongColumnType() to mediaEntityId
                    args += LongColumnType() to tmdbId
                    "(r.media_entity_id = ? OR r.tmdb_id = ?)"
                }

                mediaEntityId != null -> {
                    args += LongColumnType() to mediaEntityId
                    "r.media_entity_id = ?"
                }

                tmdbId != null -> {
                    args += LongColumnType() to tmdbId
                    "r.tmdb_id = ?"
                }

                fallbackKeys.isNotEmpty() -> {
                    val placeholders = fallbackKeys.joinToString(",") { "?" }
                    repeat(4) {
                        fallbackKeys.forEach { key -> args += TextColumnType() to key }
                    }
                    "(r.rating_key IN ($placeholders) OR r.rating_key_4k IN ($placeholders) " +
                        "OR r.jellyfin_media_id IN ($placeholders) OR r.jellyfin_media_id_4k IN ($placeholders))"
                }

                else -> return emptyList()
            }

        args += IntegerColumnType() to limit
        val sql =
            """
            SELECT
                r.request_id,
                r.request_status,
                r.media_status,
                r.is_4k,
                r.tmdb_id,
                r.requester_display_name,
                r.miru_user_id,
                COALESCE(r.miru_account_id, req_link.account_id) AS effective_account_id,
                r.requested_at_ms,
                r.available_at_ms
            FROM seerr_requests_cache r
            LEFT JOIN auth_account_media_users req_link ON req_link.media_user_id = r.miru_user_id
            WHERE r.request_status NOT IN ('declined', 'failed')
              AND r.media_type = ?
              AND $matchClause
            ORDER BY r.requested_at_ms DESC, r.request_id DESC
            LIMIT ?
            """.trimIndent()

        return exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
            val seen = LinkedHashMap<Long, MediaSeerrRequestRecord>()
            while (rs.next()) {
                val reqId = rs.getLong("request_id")
                if (reqId in seen) continue
                seen[reqId] =
                    MediaSeerrRequestRecord(
                        requestId = reqId,
                        requestStatus = ExternalRequestStatus.parse(rs.getString("request_status")),
                        mediaStatus = ExternalMediaAvailabilityStatus.parse(rs.getString("media_status")),
                        is4k = rs.getBoolean("is_4k"),
                        tmdbId = (rs.getObject("tmdb_id") as? Number)?.toLong()?.takeIf { it > 0L },
                        requesterDisplayName = rs.getString("requester_display_name")?.trim()?.takeIf(String::isNotEmpty),
                        miruUserId = rs.getString("miru_user_id")?.trim()?.takeIf(String::isNotEmpty),
                        miruAccountId = rs.getString("effective_account_id")?.trim()?.takeIf(String::isNotEmpty),
                        requestedAtMs = rs.getLong("requested_at_ms"),
                        availableAtMs = (rs.getObject("available_at_ms") as? Number)?.toLong(),
                    )
            }
            seen.values.toList()
        }.orEmpty()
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
