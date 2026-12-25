package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.domain.MediaProviderGuid
import app.hononeko.miru.domain.foldTitleForGraph
import app.hononeko.miru.domain.normalizeShowTitle
import app.hononeko.miru.persistence.SqlDialectOps
import app.hononeko.miru.persistence.model.CanonicalMediaEntityLookupInput
import app.hononeko.miru.persistence.model.CanonicalMediaGuidMatchRecord
import app.hononeko.miru.persistence.model.CanonicalMediaGuidTargetRecord
import app.hononeko.miru.persistence.model.MovieTargetLookup
import app.hononeko.miru.persistence.model.ResolvedMediaTarget
import app.hononeko.miru.persistence.model.ShowTargetLookup
import app.hononeko.miru.persistence.model.TrackTargetLookup
import java.sql.Connection
import java.util.Locale

private const val QUERY_CHUNK_SIZE = 500
private val RESOLVABLE_GUID_MEDIA_TYPES = listOf("movie", "show", "episode", "artist", "album", "track")

/**
 * Indexed read queries over the Canonical Media Graph (`media_entities` + `media_entity_keys`),
 * replacing query-time `media_items_cache` scans and non-ASCII full-table reconciliation.
 */
@Suppress("TooManyFunctions")
internal object MediaGraphQueries {
    private data class KeyWithEntity(
        val serverId: String,
        val ratingKey: String,
        val entityId: Long,
        val keyMediaType: String,
        val isLive: Boolean,
        val thumbPath: String?,
        val entityMediaType: String,
        val parentEntityId: Long?,
        val entityIsAvailable: Boolean,
    )

    private data class LiveMovieCandidate(
        val serverId: String,
        val ratingKey: String,
        val year: Int?,
        val hasThumb: Boolean,
    )

    private data class LiveTrackCandidate(
        val serverId: String,
        val ratingKey: String,
        val normArtist: String?,
        val hasThumb: Boolean,
    )

    fun findLiveKeysInServer(
        conn: Connection,
        serverId: String,
        ratingKeys: Set<String>,
    ): Set<String> {
        if (ratingKeys.isEmpty()) return emptySet()
        val trueLiteral = SqlDialectOps.forConnection(conn).trueLiteral
        val found = HashSet<String>(ratingKeys.size)
        for (chunk in ratingKeys.chunked(QUERY_CHUNK_SIZE)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val sql =
                "SELECT rating_key FROM media_entity_keys " +
                    "WHERE server_id = ? AND rating_key IN ($placeholders) AND is_live = $trueLiteral"
            conn.prepareStatement(sql).use { stmt ->
                stmt.setString(1, serverId)
                chunk.forEachIndexed { idx, rk -> stmt.setString(idx + 2, rk) }
                stmt.executeQuery().use { rs ->
                    while (rs.next()) found += rs.getString(1)
                }
            }
        }
        return found
    }

    fun findLiveKeysInAnyServer(
        conn: Connection,
        ratingKeys: Set<String>,
    ): Set<String> {
        if (ratingKeys.isEmpty()) return emptySet()
        val trueLiteral = SqlDialectOps.forConnection(conn).trueLiteral
        val found = HashSet<String>(ratingKeys.size)
        for (chunk in ratingKeys.chunked(QUERY_CHUNK_SIZE)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val sql =
                "SELECT DISTINCT rating_key FROM media_entity_keys " +
                    "WHERE rating_key IN ($placeholders) AND is_live = $trueLiteral"
            conn.prepareStatement(sql).use { stmt ->
                chunk.forEachIndexed { idx, rk -> stmt.setString(idx + 1, rk) }
                stmt.executeQuery().use { rs ->
                    while (rs.next()) found += rs.getString(1)
                }
            }
        }
        return found
    }

    fun resolveLiveShowTargets(
        conn: Connection,
        lookups: List<ShowTargetLookup>,
        scopeServerId: String?,
    ): Map<ShowTargetLookup, ResolvedMediaTarget> {
        if (lookups.isEmpty()) return emptyMap()
        val allKeys = lookups.mapNotNullTo(LinkedHashSet()) { it.ratingKey.trim().takeIf(String::isNotEmpty) }
        val keysByRatingKey = loadKeysWithEntities(conn, allKeys, scopeServerId)

        val referencedShowEntityIds = LinkedHashSet<Long>()
        for (rows in keysByRatingKey.values) {
            for (row in rows) {
                when {
                    row.entityMediaType == "episode" && row.parentEntityId != null -> referencedShowEntityIds += row.parentEntityId
                    row.entityMediaType == "show" && !row.isLive && row.entityIsAvailable -> referencedShowEntityIds += row.entityId
                }
            }
        }
        val liveKeysByEntity = loadLiveKeysByEntityIds(conn, referencedShowEntityIds, scopeServerId)

        val result = LinkedHashMap<ShowTargetLookup, ResolvedMediaTarget>(lookups.size)
        val unresolved = ArrayList<ShowTargetLookup>()
        for (lookup in lookups) {
            val matched = matchShowLookupByKey(lookup, keysByRatingKey[lookup.ratingKey.trim()].orEmpty(), liveKeysByEntity, scopeServerId)
            if (matched != null) {
                result[lookup] = matched
            } else {
                unresolved += lookup
            }
        }

        if (unresolved.isNotEmpty()) {
            val foldedTitles = unresolved.mapNotNullTo(LinkedHashSet()) { foldTitleForGraph(it.title).takeIf(String::isNotEmpty) }
            if (foldedTitles.isNotEmpty()) {
                val candidatesByNormTitle = loadLiveShowCandidatesByNormTitle(conn, foldedTitles, scopeServerId)
                for (lookup in unresolved) {
                    val normTitle = foldTitleForGraph(lookup.title)
                    val pref = lookup.preferredServerId?.trim()?.takeIf(String::isNotEmpty)
                    pickBestTarget(candidatesByNormTitle[normTitle], pref, scopeServerId)?.let { result[lookup] = it }
                }
            }
        }
        return result
    }

    fun resolveLiveMovieTargets(
        conn: Connection,
        lookups: List<MovieTargetLookup>,
        scopeServerId: String?,
    ): Map<MovieTargetLookup, ResolvedMediaTarget> {
        if (lookups.isEmpty()) return emptyMap()
        val allKeys = lookups.mapNotNullTo(LinkedHashSet()) { it.ratingKey.trim().takeIf(String::isNotEmpty) }
        val keysByRatingKey = loadKeysWithEntities(conn, allKeys, scopeServerId)

        val offlineMovieEntityIds = LinkedHashSet<Long>()
        val offlineLookups = ArrayList<Pair<MovieTargetLookup, Long>>()
        val titleFallbackLookups = ArrayList<MovieTargetLookup>()

        for (lookup in lookups) {
            val key = lookup.ratingKey.trim()
            val pref = lookup.preferredServerId?.trim()?.takeIf(String::isNotEmpty)
            val checkServer = pref ?: scopeServerId
            val rows = keysByRatingKey[key].orEmpty()
            val liveServers = rows.filter { it.isLive }.mapTo(HashSet()) { it.serverId }
            val alreadyLive = if (checkServer != null) checkServer in liveServers else liveServers.isNotEmpty()
            if (alreadyLive) continue

            val offlineMatch =
                rows.firstOrNull {
                    !it.isLive &&
                        it.entityMediaType == "movie" &&
                        it.entityIsAvailable &&
                        (checkServer == null || it.serverId == checkServer)
                }
            if (offlineMatch != null) {
                offlineMovieEntityIds += offlineMatch.entityId
                offlineLookups += lookup to offlineMatch.entityId
            } else {
                titleFallbackLookups += lookup
            }
        }

        val result = LinkedHashMap<MovieTargetLookup, ResolvedMediaTarget>(lookups.size)
        if (offlineLookups.isNotEmpty()) {
            val liveKeysByEntity = loadLiveKeysByEntityIds(conn, offlineMovieEntityIds, scopeServerId)
            for ((lookup, entityId) in offlineLookups) {
                val pref = lookup.preferredServerId?.trim()?.takeIf(String::isNotEmpty)
                val target = pickBestTarget(liveKeysByEntity[entityId], pref, scopeServerId)
                if (target != null) {
                    result[lookup] = target
                } else {
                    titleFallbackLookups += lookup
                }
            }
        }

        if (titleFallbackLookups.isNotEmpty()) {
            val foldedTitles =
                titleFallbackLookups.mapNotNullTo(LinkedHashSet()) { foldTitleForGraph(it.title).takeIf(String::isNotEmpty) }
            if (foldedTitles.isNotEmpty()) {
                val candidatesByNormTitle = loadLiveMovieCandidatesByNormTitle(conn, foldedTitles, scopeServerId)
                for (lookup in titleFallbackLookups) {
                    val normTitle = foldTitleForGraph(lookup.title)
                    val candidates = candidatesByNormTitle[normTitle].orEmpty()
                    if (candidates.isEmpty()) continue
                    val pref = lookup.preferredServerId?.trim()?.takeIf(String::isNotEmpty)
                    pickMovieCandidate(candidates, lookup.year, pref, scopeServerId)?.let { result[lookup] = it }
                }
            }
        }
        return result
    }

    fun resolveLiveTrackTargets(
        conn: Connection,
        lookups: List<TrackTargetLookup>,
        scopeServerId: String?,
    ): Map<TrackTargetLookup, ResolvedMediaTarget> {
        if (lookups.isEmpty()) return emptyMap()
        val allKeys = lookups.mapNotNullTo(LinkedHashSet()) { it.ratingKey.trim().takeIf(String::isNotEmpty) }
        val keysByRatingKey = loadKeysWithEntities(conn, allKeys, scopeServerId)

        val offlineTrackEntityIds = LinkedHashSet<Long>()
        val offlineLookups = ArrayList<Pair<TrackTargetLookup, Long>>()
        val titleFallbackLookups = ArrayList<TrackTargetLookup>()

        for (lookup in lookups) {
            val key = lookup.ratingKey.trim()
            val pref = lookup.preferredServerId?.trim()?.takeIf(String::isNotEmpty)
            val checkServer = pref ?: scopeServerId
            val rows = keysByRatingKey[key].orEmpty()
            val liveServers = rows.filter { it.isLive }.mapTo(HashSet()) { it.serverId }
            val alreadyLive = if (checkServer != null) checkServer in liveServers else liveServers.isNotEmpty()
            if (alreadyLive) continue

            val offlineMatch =
                rows.firstOrNull {
                    !it.isLive &&
                        it.entityMediaType == "track" &&
                        it.entityIsAvailable &&
                        (checkServer == null || it.serverId == checkServer)
                }
            if (offlineMatch != null) {
                offlineTrackEntityIds += offlineMatch.entityId
                offlineLookups += lookup to offlineMatch.entityId
            } else {
                titleFallbackLookups += lookup
            }
        }

        val result = LinkedHashMap<TrackTargetLookup, ResolvedMediaTarget>(lookups.size)
        if (offlineLookups.isNotEmpty()) {
            val liveKeysByEntity = loadLiveKeysByEntityIds(conn, offlineTrackEntityIds, scopeServerId)
            for ((lookup, entityId) in offlineLookups) {
                val pref = lookup.preferredServerId?.trim()?.takeIf(String::isNotEmpty)
                val target = pickBestTarget(liveKeysByEntity[entityId], pref, scopeServerId)
                if (target != null) {
                    result[lookup] = target
                } else {
                    titleFallbackLookups += lookup
                }
            }
        }

        if (titleFallbackLookups.isNotEmpty()) {
            val foldedTitles =
                titleFallbackLookups.mapNotNullTo(LinkedHashSet()) { foldTitleForGraph(it.title).takeIf(String::isNotEmpty) }
            if (foldedTitles.isNotEmpty()) {
                val candidatesByNormTitle = loadLiveTrackCandidatesByNormTitle(conn, foldedTitles, scopeServerId)
                for (lookup in titleFallbackLookups) {
                    val normTitle = foldTitleForGraph(lookup.title)
                    val candidates = candidatesByNormTitle[normTitle].orEmpty()
                    if (candidates.isEmpty()) continue
                    val pref = lookup.preferredServerId?.trim()?.takeIf(String::isNotEmpty)
                    val normArtist = lookup.artist?.let(::foldTitleForGraph)?.takeIf(String::isNotEmpty)
                    pickTrackCandidate(candidates, normArtist, pref, scopeServerId)?.let { result[lookup] = it }
                }
            }
        }
        return result
    }

    private fun matchShowLookupByKey(
        lookup: ShowTargetLookup,
        rows: List<KeyWithEntity>,
        liveKeysByEntity: Map<Long, Map<Pair<String, String>, Boolean>>,
        scopeServerId: String?,
    ): ResolvedMediaTarget? {
        if (rows.isEmpty()) return null
        val pref = lookup.preferredServerId?.trim()?.takeIf(String::isNotEmpty)

        // 1. Direct live show match (strictly scoped to pref when provided so recycled/colliding keys on another server never match)
        val liveShows =
            rows.filter {
                it.isLive &&
                    it.entityMediaType == "show" &&
                    (pref == null || it.serverId == pref) &&
                    (scopeServerId == null || it.serverId == scopeServerId)
            }
        if (liveShows.isNotEmpty()) {
            val best = liveShows.minWith(compareBy<KeyWithEntity> { it.serverId }.thenBy { it.ratingKey })
            return ResolvedMediaTarget(
                serverId = best.serverId,
                ratingKey = best.ratingKey,
                hasThumb = !best.thumbPath.isNullOrBlank(),
            )
        }

        // 2. Direct live episode -> parent show target on the same server
        val liveEpisodes =
            rows.filter {
                it.isLive &&
                    it.entityMediaType == "episode" &&
                    it.parentEntityId != null &&
                    (pref == null || it.serverId == pref) &&
                    (scopeServerId == null || it.serverId == scopeServerId)
            }
        if (liveEpisodes.isNotEmpty()) {
            val ep = liveEpisodes.minWith(compareBy<KeyWithEntity> { it.serverId }.thenBy { it.ratingKey })
            val showTargets = ep.parentEntityId?.let { liveKeysByEntity[it] }
            val target =
                pickBestTarget(
                    candidates = showTargets,
                    preferredServerId = ep.serverId,
                    scopeServerId = scopeServerId,
                    requirePreferredServer = true,
                )
            if (target != null) return target
        }

        // 3. Stale/replaced episode or show key -> live canonical show entity via direct PK join
        val offlineMatch =
            rows.firstOrNull {
                !it.isLive &&
                    (pref == null || it.serverId == pref) &&
                    (
                        (it.entityMediaType == "show" && it.entityIsAvailable) ||
                            (it.entityMediaType == "episode" && it.parentEntityId != null)
                    )
            }
        if (offlineMatch != null) {
            val showEntityId =
                if (offlineMatch.entityMediaType == "show") offlineMatch.entityId else offlineMatch.parentEntityId
            val target = showEntityId?.let { pickBestTarget(liveKeysByEntity[it], pref, scopeServerId) }
            if (target != null) return target
        }

        return null
    }

    private fun loadKeysWithEntities(
        conn: Connection,
        ratingKeys: Set<String>,
        scopeServerId: String?,
    ): Map<String, List<KeyWithEntity>> {
        if (ratingKeys.isEmpty()) return emptyMap()
        val result = HashMap<String, MutableList<KeyWithEntity>>(ratingKeys.size)
        val serverClause = if (scopeServerId != null) " AND k.server_id = ?" else ""
        for (chunk in ratingKeys.chunked(QUERY_CHUNK_SIZE)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val sql =
                "SELECT k.server_id, k.rating_key, k.entity_id, k.media_type, k.is_live, k.thumb_path, " +
                    "e.media_type, e.parent_entity_id, e.is_available " +
                    "FROM media_entity_keys k " +
                    "JOIN media_entities e ON e.id = k.entity_id " +
                    "WHERE k.rating_key IN ($placeholders)$serverClause"
            conn.prepareStatement(sql).use { stmt ->
                chunk.forEachIndexed { idx, rk -> stmt.setString(idx + 1, rk) }
                if (scopeServerId != null) {
                    stmt.setString(chunk.size + 1, scopeServerId)
                }
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        val row =
                            KeyWithEntity(
                                serverId = rs.getString(1),
                                ratingKey = rs.getString(2),
                                entityId = rs.getLong(3),
                                keyMediaType = rs.getString(4),
                                isLive = rs.getBoolean(5),
                                thumbPath = rs.getString(6),
                                entityMediaType = rs.getString(7),
                                parentEntityId = (rs.getObject(8) as? Number)?.toLong(),
                                entityIsAvailable = rs.getBoolean(9),
                            )
                        result.getOrPut(row.ratingKey) { ArrayList(2) } += row
                    }
                }
            }
        }
        return result
    }

    private fun loadLiveKeysByEntityIds(
        conn: Connection,
        entityIds: Set<Long>,
        scopeServerId: String?,
    ): Map<Long, Map<Pair<String, String>, Boolean>> {
        if (entityIds.isEmpty()) return emptyMap()
        val trueLiteral = SqlDialectOps.forConnection(conn).trueLiteral
        val serverClause = if (scopeServerId != null) " AND server_id = ?" else ""
        val result = HashMap<Long, MutableMap<Pair<String, String>, Boolean>>(entityIds.size)
        for (chunk in entityIds.chunked(QUERY_CHUNK_SIZE)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val sql =
                "SELECT entity_id, server_id, rating_key, thumb_path FROM media_entity_keys " +
                    "WHERE entity_id IN ($placeholders) AND is_live = $trueLiteral$serverClause"
            conn.prepareStatement(sql).use { stmt ->
                chunk.forEachIndexed { idx, id -> stmt.setLong(idx + 1, id) }
                if (scopeServerId != null) {
                    stmt.setString(chunk.size + 1, scopeServerId)
                }
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        val eid = rs.getLong(1)
                        val pair = rs.getString(2) to rs.getString(3)
                        val hasThumb = !rs.getString(4).isNullOrBlank()
                        val map = result.getOrPut(eid) { LinkedHashMap() }
                        map[pair] = (map[pair] == true) || hasThumb
                    }
                }
            }
        }
        return result
    }

    private fun loadLiveShowCandidatesByNormTitle(
        conn: Connection,
        foldedTitles: Set<String>,
        scopeServerId: String?,
    ): Map<String, Map<Pair<String, String>, Boolean>> {
        val trueLiteral = SqlDialectOps.forConnection(conn).trueLiteral
        val serverClause = if (scopeServerId != null) " AND k.server_id = ?" else ""
        val result = HashMap<String, MutableMap<Pair<String, String>, Boolean>>(foldedTitles.size)
        for (chunk in foldedTitles.chunked(QUERY_CHUNK_SIZE)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val sql =
                "SELECT e.norm_title, k.server_id, k.rating_key, k.thumb_path " +
                    "FROM media_entities e " +
                    "JOIN media_entity_keys k ON k.entity_id = e.id AND k.is_live = $trueLiteral " +
                    "WHERE e.media_type = 'show' AND e.is_available = $trueLiteral " +
                    "AND e.norm_title IN ($placeholders)$serverClause"
            conn.prepareStatement(sql).use { stmt ->
                chunk.forEachIndexed { idx, t -> stmt.setString(idx + 1, t) }
                if (scopeServerId != null) {
                    stmt.setString(chunk.size + 1, scopeServerId)
                }
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        val normTitle = rs.getString(1)
                        val pair = rs.getString(2) to rs.getString(3)
                        val hasThumb = !rs.getString(4).isNullOrBlank()
                        val map = result.getOrPut(normTitle) { LinkedHashMap() }
                        map[pair] = (map[pair] == true) || hasThumb
                    }
                }
            }
        }
        return result
    }

    private fun loadLiveMovieCandidatesByNormTitle(
        conn: Connection,
        foldedTitles: Set<String>,
        scopeServerId: String?,
    ): Map<String, List<LiveMovieCandidate>> {
        val trueLiteral = SqlDialectOps.forConnection(conn).trueLiteral
        val serverClause = if (scopeServerId != null) " AND k.server_id = ?" else ""
        val grouped = HashMap<String, MutableList<LiveMovieCandidate>>(foldedTitles.size)
        for (chunk in foldedTitles.chunked(QUERY_CHUNK_SIZE)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val sql =
                "SELECT e.norm_title, e.year, k.server_id, k.rating_key, k.thumb_path " +
                    "FROM media_entities e " +
                    "JOIN media_entity_keys k ON k.entity_id = e.id AND k.is_live = $trueLiteral " +
                    "WHERE e.media_type = 'movie' AND e.is_available = $trueLiteral " +
                    "AND e.norm_title IN ($placeholders)$serverClause"
            conn.prepareStatement(sql).use { stmt ->
                chunk.forEachIndexed { idx, t -> stmt.setString(idx + 1, t) }
                if (scopeServerId != null) {
                    stmt.setString(chunk.size + 1, scopeServerId)
                }
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        val normTitle = rs.getString(1)
                        grouped.getOrPut(normTitle) { ArrayList() } +=
                            LiveMovieCandidate(
                                serverId = rs.getString(3),
                                ratingKey = rs.getString(4),
                                year = (rs.getObject(2) as? Number)?.toInt(),
                                hasThumb = !rs.getString(5).isNullOrBlank(),
                            )
                    }
                }
            }
        }
        val comparator = compareBy<LiveMovieCandidate> { it.serverId }.thenBy { it.ratingKey }
        return grouped.mapValues { (_, list) -> list.sortedWith(comparator) }
    }

    private fun loadLiveTrackCandidatesByNormTitle(
        conn: Connection,
        foldedTitles: Set<String>,
        scopeServerId: String?,
    ): Map<String, List<LiveTrackCandidate>> {
        val trueLiteral = SqlDialectOps.forConnection(conn).trueLiteral
        val serverClause = if (scopeServerId != null) " AND k.server_id = ?" else ""
        val grouped = HashMap<String, MutableList<LiveTrackCandidate>>(foldedTitles.size)
        for (chunk in foldedTitles.chunked(QUERY_CHUNK_SIZE)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val sql =
                "SELECT e.norm_title, e.norm_parent_title, k.server_id, k.rating_key, k.thumb_path " +
                    "FROM media_entities e " +
                    "JOIN media_entity_keys k ON k.entity_id = e.id AND k.is_live = $trueLiteral " +
                    "WHERE e.media_type = 'track' AND e.is_available = $trueLiteral " +
                    "AND e.norm_title IN ($placeholders)$serverClause"
            conn.prepareStatement(sql).use { stmt ->
                chunk.forEachIndexed { idx, t -> stmt.setString(idx + 1, t) }
                if (scopeServerId != null) {
                    stmt.setString(chunk.size + 1, scopeServerId)
                }
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        val normTitle = rs.getString(1)
                        grouped.getOrPut(normTitle) { ArrayList() } +=
                            LiveTrackCandidate(
                                serverId = rs.getString(3),
                                ratingKey = rs.getString(4),
                                normArtist = rs.getString(2)?.takeIf(String::isNotEmpty),
                                hasThumb = !rs.getString(5).isNullOrBlank(),
                            )
                    }
                }
            }
        }
        val comparator = compareBy<LiveTrackCandidate> { it.serverId }.thenBy { it.ratingKey }
        return grouped.mapValues { (_, list) -> list.sortedWith(comparator) }
    }

    private fun pickBestTarget(
        candidates: Map<Pair<String, String>, Boolean>?,
        preferredServerId: String?,
        scopeServerId: String?,
        requirePreferredServer: Boolean = false,
    ): ResolvedMediaTarget? {
        if (candidates.isNullOrEmpty()) return null
        val sorted =
            candidates.entries
                .map { (pair, hasThumb) -> ResolvedMediaTarget(serverId = pair.first, ratingKey = pair.second, hasThumb = hasThumb) }
                .sortedWith(compareBy<ResolvedMediaTarget> { it.serverId }.thenBy { it.ratingKey })
        if (preferredServerId != null) {
            sorted.firstOrNull { it.serverId == preferredServerId }?.let { return it }
            if (requirePreferredServer) {
                return null
            }
            if (scopeServerId != null && preferredServerId != scopeServerId) {
                return sorted.firstOrNull { it.serverId == scopeServerId }
            }
        }
        return if (scopeServerId == null) {
            sorted.firstOrNull()
        } else {
            sorted.firstOrNull { it.serverId == scopeServerId }
        }
    }

    private fun pickMovieCandidate(
        candidates: List<LiveMovieCandidate>,
        year: Int?,
        preferredServerId: String?,
        scopeServerId: String?,
    ): ResolvedMediaTarget? {
        val matching = if (year != null) candidates.filter { it.year == year } else candidates
        if (matching.isEmpty()) return null
        val chosen =
            if (preferredServerId != null) {
                val onPreferred = matching.filter { it.serverId == preferredServerId }
                when {
                    year != null && onPreferred.isNotEmpty() -> onPreferred.first()
                    year == null && onPreferred.size == 1 -> onPreferred.single()
                    year == null && onPreferred.size > 1 -> null
                    scopeServerId == null -> if (year != null) matching.firstOrNull() else matching.singleOrNull()
                    else -> null
                }
            } else {
                if (year != null) matching.firstOrNull() else matching.singleOrNull()
            }
        return chosen?.let { ResolvedMediaTarget(serverId = it.serverId, ratingKey = it.ratingKey, hasThumb = it.hasThumb) }
    }

    private fun pickTrackCandidate(
        candidates: List<LiveTrackCandidate>,
        normArtist: String?,
        preferredServerId: String?,
        scopeServerId: String?,
    ): ResolvedMediaTarget? {
        val matching = if (normArtist != null) candidates.filter { it.normArtist == normArtist } else candidates
        if (matching.isEmpty()) return null
        val chosen =
            if (preferredServerId != null) {
                val onPreferred = matching.filter { it.serverId == preferredServerId }
                when {
                    normArtist != null && onPreferred.isNotEmpty() -> onPreferred.first()
                    normArtist == null && onPreferred.size == 1 -> onPreferred.single()
                    normArtist == null && onPreferred.size > 1 -> null
                    scopeServerId == null -> if (normArtist != null) matching.firstOrNull() else matching.singleOrNull()
                    else -> null
                }
            } else {
                if (normArtist != null) matching.firstOrNull() else matching.singleOrNull()
            }
        return chosen?.let { ResolvedMediaTarget(serverId = it.serverId, ratingKey = it.ratingKey, hasThumb = it.hasThumb) }
    }

    private data class EntityRow(
        val id: Long,
        val mediaType: String,
        val title: String,
        val year: Int?,
        val isAvailable: Boolean,
        val primaryGuid: String?,
    )

    private data class RawTargetKeyRow(
        val entityId: Long,
        val serverId: String,
        val ratingKey: String,
        val isLive: Boolean,
        val thumbPath: String?,
    )

    fun findMediaByExternalGuid(
        conn: Connection,
        providerGuid: String,
        mediaType: String? = null,
        serverId: String? = null,
    ): List<CanonicalMediaGuidMatchRecord> {
        val normalizedGuid = providerGuid.trim()
        if (normalizedGuid.isEmpty()) return emptyList()
        val normalizedType = mediaType?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val normalizedServerId = serverId?.trim()?.takeIf { it.isNotEmpty() }

        val entityIds = findEntityIdsByProviderGuid(conn, normalizedGuid, normalizedType)
        if (entityIds.isEmpty()) return emptyList()

        val entities = loadEntitiesByIds(conn, entityIds)
        if (entities.isEmpty()) return emptyList()

        val guidsByEntity = loadAllGuidsByEntityIds(conn, entities.keys)
        val rawTargetsByEntity = loadTargetKeysByEntityIds(conn, entities.keys, normalizedServerId)
        val allTargetPairs =
            rawTargetsByEntity.values
                .flatten()
                .mapTo(LinkedHashSet()) { it.serverId to it.ratingKey }
        val sectionsByPair = loadSectionKeysForTargetPairs(conn, allTargetPairs)

        return entities.values
            .mapNotNull { entity ->
                val rawTargets = rawTargetsByEntity[entity.id].orEmpty()
                if (normalizedServerId != null && rawTargets.isEmpty()) {
                    return@mapNotNull null
                }
                val targets =
                    rawTargets
                        .map { target ->
                            CanonicalMediaGuidTargetRecord(
                                serverId = target.serverId,
                                ratingKey = target.ratingKey,
                                sectionKey = sectionsByPair[target.serverId to target.ratingKey],
                                isLive = target.isLive,
                                thumbPath = target.thumbPath,
                            )
                        }.sortedWith(
                            compareByDescending<CanonicalMediaGuidTargetRecord> { it.isLive }
                                .thenBy { it.serverId }
                                .thenBy { it.ratingKey },
                        )
                val allGuids =
                    MediaProviderGuid.normalizeAll(
                        guidsByEntity[entity.id].orEmpty() + listOfNotNull(entity.primaryGuid),
                    )
                CanonicalMediaGuidMatchRecord(
                    entityId = entity.id,
                    mediaType = entity.mediaType,
                    title = entity.title,
                    year = entity.year,
                    isAvailable = if (normalizedServerId != null) targets.any { it.isLive } else entity.isAvailable,
                    guids = allGuids,
                    targets = targets,
                )
            }.sortedWith(
                compareBy<CanonicalMediaGuidMatchRecord> { it.mediaType }
                    .thenBy { it.title.lowercase() }
                    .thenBy { it.year ?: Int.MAX_VALUE }
                    .thenBy { it.entityId },
            )
    }

    private fun findEntityIdsByProviderGuid(
        conn: Connection,
        providerGuid: String,
        mediaType: String?,
    ): Set<Long> {
        val types = if (mediaType != null) listOf(mediaType) else RESOLVABLE_GUID_MEDIA_TYPES
        val placeholders = types.joinToString(",") { "?" }
        val sql =
            "SELECT DISTINCT entity_id FROM media_entity_guids " +
                "WHERE media_type IN ($placeholders) AND provider_guid = ?"
        val ids = LinkedHashSet<Long>()
        conn.prepareStatement(sql).use { stmt ->
            types.forEachIndexed { idx, type -> stmt.setString(idx + 1, type) }
            stmt.setString(types.size + 1, providerGuid)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    ids += rs.getLong(1)
                }
            }
        }
        val primarySql =
            "SELECT id FROM media_entities " +
                "WHERE media_type IN ($placeholders) AND provider_guid = ?"
        conn.prepareStatement(primarySql).use { stmt ->
            types.forEachIndexed { idx, type -> stmt.setString(idx + 1, type) }
            stmt.setString(types.size + 1, providerGuid)
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    ids += rs.getLong(1)
                }
            }
        }
        return ids
    }

    private fun loadEntitiesByIds(
        conn: Connection,
        entityIds: Set<Long>,
    ): Map<Long, EntityRow> {
        val result = LinkedHashMap<Long, EntityRow>(entityIds.size)
        for (chunk in entityIds.chunked(QUERY_CHUNK_SIZE)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val sql =
                "SELECT id, media_type, title, year, is_available, provider_guid " +
                    "FROM media_entities WHERE id IN ($placeholders)"
            conn.prepareStatement(sql).use { stmt ->
                chunk.forEachIndexed { idx, id -> stmt.setLong(idx + 1, id) }
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        val row =
                            EntityRow(
                                id = rs.getLong(1),
                                mediaType = rs.getString(2),
                                title = rs.getString(3),
                                year = (rs.getObject(4) as? Number)?.toInt(),
                                isAvailable = rs.getBoolean(5),
                                primaryGuid = rs.getString(6),
                            )
                        result[row.id] = row
                    }
                }
            }
        }
        return result
    }

    private fun loadAllGuidsByEntityIds(
        conn: Connection,
        entityIds: Set<Long>,
    ): Map<Long, List<String>> {
        val result = HashMap<Long, MutableList<String>>(entityIds.size)
        for (chunk in entityIds.chunked(QUERY_CHUNK_SIZE)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val sql = "SELECT entity_id, provider_guid FROM media_entity_guids WHERE entity_id IN ($placeholders)"
            conn.prepareStatement(sql).use { stmt ->
                chunk.forEachIndexed { idx, id -> stmt.setLong(idx + 1, id) }
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        result.getOrPut(rs.getLong(1)) { ArrayList(2) } += rs.getString(2)
                    }
                }
            }
        }
        return result
    }

    private fun loadTargetKeysByEntityIds(
        conn: Connection,
        entityIds: Set<Long>,
        serverId: String?,
    ): Map<Long, List<RawTargetKeyRow>> {
        val result = HashMap<Long, MutableList<RawTargetKeyRow>>(entityIds.size)
        val serverClause = if (serverId != null) " AND server_id = ?" else ""
        for (chunk in entityIds.chunked(QUERY_CHUNK_SIZE)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val sql =
                "SELECT entity_id, server_id, rating_key, is_live, thumb_path " +
                    "FROM media_entity_keys WHERE entity_id IN ($placeholders)$serverClause"
            conn.prepareStatement(sql).use { stmt ->
                chunk.forEachIndexed { idx, id -> stmt.setLong(idx + 1, id) }
                if (serverId != null) {
                    stmt.setString(chunk.size + 1, serverId)
                }
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        val row =
                            RawTargetKeyRow(
                                entityId = rs.getLong(1),
                                serverId = rs.getString(2),
                                ratingKey = rs.getString(3),
                                isLive = rs.getBoolean(4),
                                thumbPath = rs.getString(5),
                            )
                        result.getOrPut(row.entityId) { ArrayList(2) } += row
                    }
                }
            }
        }
        return result
    }

    private fun loadSectionKeysForTargetPairs(
        conn: Connection,
        targetPairs: Set<Pair<String, String>>,
    ): Map<Pair<String, String>, String> {
        if (targetPairs.isEmpty()) return emptyMap()
        val result = HashMap<Pair<String, String>, String>(targetPairs.size)
        val byServer = targetPairs.groupBy({ it.first }, { it.second })

        for ((serverId, keys) in byServer) {
            val unresolved = LinkedHashSet(keys)
            for (chunk in keys.chunked(QUERY_CHUNK_SIZE)) {
                val found = querySectionKeysChunk(conn, serverId, "rating_key", chunk)
                for ((rk, section) in found) {
                    result[serverId to rk] = section
                    unresolved.remove(rk)
                }
            }
            if (unresolved.isNotEmpty()) {
                for (chunk in unresolved.chunked(QUERY_CHUNK_SIZE)) {
                    val found = querySectionKeysChunk(conn, serverId, "grandparent_rating_key", chunk)
                    for ((rk, section) in found) {
                        result.putIfAbsent(serverId to rk, section)
                    }
                }
            }
        }
        return result
    }

    private fun querySectionKeysChunk(
        conn: Connection,
        serverId: String,
        keyColumn: String,
        chunk: List<String>,
    ): Map<String, String> {
        val placeholders = chunk.joinToString(",") { "?" }
        val sql =
            "SELECT DISTINCT $keyColumn, section_key FROM media_items_cache " +
                "WHERE server_id = ? AND $keyColumn IN ($placeholders)"
        val out = HashMap<String, String>(chunk.size)
        conn.prepareStatement(sql).use { stmt ->
            stmt.setString(1, serverId)
            chunk.forEachIndexed { idx, rk -> stmt.setString(idx + 2, rk) }
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    val rk = rs.getString(1) ?: continue
                    val section = rs.getString(2)?.trim()?.takeIf { it.isNotEmpty() } ?: continue
                    out.putIfAbsent(rk, section)
                }
            }
        }
        return out
    }

    fun resolveEntityIdsByExternalGuids(
        conn: Connection,
        mediaType: String,
        providerGuids: Collection<String>,
    ): Map<String, Long> {
        val normalized = providerGuids.mapNotNullTo(LinkedHashSet()) { MediaProviderGuid.normalize(it) }
        if (normalized.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, Long>(normalized.size)
        for (chunk in normalized.chunked(QUERY_CHUNK_SIZE)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val sql =
                "SELECT provider_guid, entity_id FROM media_entity_guids " +
                    "WHERE media_type = ? AND provider_guid IN ($placeholders)"
            conn.prepareStatement(sql).use { stmt ->
                stmt.setString(1, mediaType)
                chunk.forEachIndexed { idx, guid -> stmt.setString(idx + 2, guid) }
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        result.putIfAbsent(rs.getString(1), rs.getLong(2))
                    }
                }
            }
        }
        val unresolved = normalized.filter { it !in result }
        if (unresolved.isNotEmpty()) {
            queryPrimaryEntityGuids(conn, mediaType, unresolved, result)
        }
        return result
    }

    private fun queryPrimaryEntityGuids(
        conn: Connection,
        mediaType: String,
        guids: List<String>,
        out: MutableMap<String, Long>,
    ) {
        for (chunk in guids.chunked(QUERY_CHUNK_SIZE)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val sql =
                "SELECT provider_guid, id FROM media_entities " +
                    "WHERE media_type = ? AND provider_guid IN ($placeholders) " +
                    "ORDER BY is_available DESC, id ASC"
            conn.prepareStatement(sql).use { stmt ->
                stmt.setString(1, mediaType)
                chunk.forEachIndexed { idx, guid -> stmt.setString(idx + 2, guid) }
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        val guid = rs.getString(1) ?: continue
                        out.putIfAbsent(guid, rs.getLong(2))
                    }
                }
            }
        }
    }

    fun resolveEntityIdsByRatingKeys(
        conn: Connection,
        mediaType: String,
        ratingKeys: Collection<String>,
    ): Map<String, Long> {
        val normalized = ratingKeys.mapNotNullTo(LinkedHashSet()) { it.trim().takeIf(String::isNotEmpty) }
        if (normalized.isEmpty()) return emptyMap()
        val result = LinkedHashMap<String, Long>(normalized.size)
        for (chunk in normalized.chunked(QUERY_CHUNK_SIZE)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val sql =
                "SELECT rating_key, entity_id FROM media_entity_keys " +
                    "WHERE media_type = ? AND rating_key IN ($placeholders) " +
                    "ORDER BY is_live DESC, entity_id ASC"
            conn.prepareStatement(sql).use { stmt ->
                stmt.setString(1, mediaType)
                chunk.forEachIndexed { idx, rk -> stmt.setString(idx + 2, rk) }
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        result.putIfAbsent(rs.getString(1), rs.getLong(2))
                    }
                }
            }
        }
        return result
    }

    private data class HistoryEntityLookupSpec(
        val index: Int,
        val rawMediaType: String,
        val targetMediaType: String,
        val allGuids: List<String>,
        val normTitle: String,
        val fallbackKey: String?,
    )

    private data class KeyEntityResolutionRow(
        val entityId: Long,
        val entityMediaType: String,
        val parentEntityId: Long?,
    )

    /**
     * Strictly read-only batch lookup of existing canonical `media_entities.id` values matching
     * `history_media_dim.media_entity_id` semantics (movie -> movie entity, episode -> show entity,
     * track -> track entity) using `(server_id, rating_key)` -> external provider GUIDs -> normalized
     * fallback tuple precedence. Never inserts or mutates any rows.
     */
    fun resolveExistingHistoryMediaEntityIds(
        conn: Connection,
        inputs: List<CanonicalMediaEntityLookupInput>,
    ): Map<Int, Long> {
        if (inputs.isEmpty()) return emptyMap()
        val resolved = LinkedHashMap<Int, Long>(inputs.size)

        // Step 1: exact (server_id, rating_key) hit in media_entity_keys JOIN media_entities
        resolveByServerRatingKeys(conn, inputs, resolved)

        val remainingSpecs =
            inputs.indices
                .filter { it !in resolved }
                .map { idx -> buildHistoryEntityLookupSpec(idx, inputs[idx]) }
        if (remainingSpecs.isEmpty()) return resolved

        // Step 2: external provider GUID match (grandparent show GUID for episodes)
        resolveSpecsByExternalGuids(conn, remainingSpecs, resolved)

        val fallbackSpecs = remainingSpecs.filter { it.index !in resolved && it.fallbackKey != null }
        if (fallbackSpecs.isEmpty()) return resolved

        // Step 3: normalized (media_type, norm_title, norm_parent_title, year) tuple lookup with GUID conflict check
        resolveSpecsByNormalizedTuple(conn, fallbackSpecs, resolved)
        return resolved
    }

    private fun resolveByServerRatingKeys(
        conn: Connection,
        inputs: List<CanonicalMediaEntityLookupInput>,
        resolved: MutableMap<Int, Long>,
    ) {
        val byServer = LinkedHashMap<String, MutableList<Pair<Int, String>>>()
        for ((idx, input) in inputs.withIndex()) {
            val serverId = input.serverId.trim()
            val ratingKey = input.ratingKey.trim()
            if (serverId.isNotEmpty() && ratingKey.isNotEmpty()) {
                byServer.getOrPut(serverId) { ArrayList() } += idx to ratingKey
            }
        }
        for ((serverId, entries) in byServer) {
            val uniqueKeys = entries.mapTo(LinkedHashSet()) { it.second }
            val byRatingKey = loadKeyEntityResolutionRows(conn, serverId, uniqueKeys)
            for ((idx, rk) in entries) {
                val row = byRatingKey[rk] ?: continue
                val expectedType = inputs[idx].mediaType.trim().lowercase(Locale.ROOT)
                val targetEntityId =
                    when {
                        expectedType != "episode" ->
                            if (row.entityMediaType == expectedType) row.entityId else null
                        row.entityMediaType == "show" -> row.entityId
                        row.entityMediaType == "episode" && row.parentEntityId != null -> row.parentEntityId
                        else -> null
                    }
                if (targetEntityId != null) {
                    resolved[idx] = targetEntityId
                }
            }
        }
    }

    private fun loadKeyEntityResolutionRows(
        conn: Connection,
        serverId: String,
        uniqueKeys: Set<String>,
    ): Map<String, KeyEntityResolutionRow> {
        val byRatingKey = HashMap<String, KeyEntityResolutionRow>(uniqueKeys.size)
        for (chunk in uniqueKeys.chunked(QUERY_CHUNK_SIZE)) {
            val placeholders = chunk.joinToString(",") { "?" }
            val sql =
                "SELECT k.rating_key, e.id, e.media_type, e.parent_entity_id " +
                    "FROM media_entity_keys k " +
                    "JOIN media_entities e ON e.id = k.entity_id " +
                    "WHERE k.server_id = ? AND k.rating_key IN ($placeholders)"
            conn.prepareStatement(sql).use { stmt ->
                stmt.setString(1, serverId)
                chunk.forEachIndexed { idx, rk -> stmt.setString(idx + 2, rk) }
                stmt.executeQuery().use { rs ->
                    while (rs.next()) {
                        val parentId = (rs.getObject(4) as? Number)?.toLong()
                        byRatingKey[rs.getString(1)] =
                            KeyEntityResolutionRow(
                                entityId = rs.getLong(2),
                                entityMediaType = rs.getString(3),
                                parentEntityId = parentId,
                            )
                    }
                }
            }
        }
        return byRatingKey
    }

    private fun buildHistoryEntityLookupSpec(
        index: Int,
        input: CanonicalMediaEntityLookupInput,
    ): HistoryEntityLookupSpec {
        val rawType = input.mediaType.trim().lowercase(Locale.ROOT)
        return when (rawType) {
            "episode" -> {
                val showTitle = normalizeShowTitle(input.grandparentTitle, input.title)
                val normTitle = foldTitleForGraph(showTitle)
                val showGuids =
                    MediaProviderGuid.normalizeAll(
                        buildList(input.grandparentExternalGuids.size + 1) {
                            input.grandparentProviderGuid?.let(::add)
                            addAll(input.grandparentExternalGuids)
                        },
                    )
                HistoryEntityLookupSpec(
                    index = index,
                    rawMediaType = rawType,
                    targetMediaType = "show",
                    allGuids = showGuids,
                    normTitle = normTitle,
                    fallbackKey = normTitle.takeIf { it.isNotEmpty() }?.let { buildFallbackCanonicalKey("show", it, null, null) },
                )
            }
            "movie" -> {
                val normTitle = foldTitleForGraph(input.title.trim())
                val year = input.year?.takeIf { it > 0 }
                val guids =
                    MediaProviderGuid.normalizeAll(
                        buildList(input.externalGuids.size + 1) {
                            input.providerGuid?.let(::add)
                            addAll(input.externalGuids)
                        },
                    )
                HistoryEntityLookupSpec(
                    index = index,
                    rawMediaType = rawType,
                    targetMediaType = "movie",
                    allGuids = guids,
                    normTitle = normTitle,
                    fallbackKey = normTitle.takeIf { it.isNotEmpty() }?.let { buildFallbackCanonicalKey("movie", it, null, year) },
                )
            }
            "track" -> {
                val normTitle = foldTitleForGraph(input.title.trim())
                val normArtist =
                    input.grandparentTitle?.trim()?.takeIf { it.isNotEmpty() }?.let(::foldTitleForGraph)?.takeIf { it.isNotEmpty() }
                val guids =
                    MediaProviderGuid.normalizeAll(
                        buildList(input.externalGuids.size + 1) {
                            input.providerGuid?.let(::add)
                            addAll(input.externalGuids)
                        },
                    )
                HistoryEntityLookupSpec(
                    index = index,
                    rawMediaType = rawType,
                    targetMediaType = "track",
                    allGuids = guids,
                    normTitle = normTitle,
                    fallbackKey =
                        normTitle.takeIf { it.isNotEmpty() }?.let { buildFallbackCanonicalKey("track", it, normArtist, null) },
                )
            }
            else -> {
                val normTitle = foldTitleForGraph(input.title.trim())
                val normParent =
                    input.grandparentTitle?.trim()?.takeIf { it.isNotEmpty() }?.let(::foldTitleForGraph)?.takeIf { it.isNotEmpty() }
                val year = input.year?.takeIf { it > 0 }
                val guids =
                    MediaProviderGuid.normalizeAll(
                        buildList(input.externalGuids.size + 1) {
                            input.providerGuid?.let(::add)
                            addAll(input.externalGuids)
                        },
                    )
                HistoryEntityLookupSpec(
                    index = index,
                    rawMediaType = rawType,
                    targetMediaType = rawType,
                    allGuids = guids,
                    normTitle = normTitle,
                    fallbackKey =
                        normTitle.takeIf { it.isNotEmpty() }?.let { buildFallbackCanonicalKey(rawType, it, normParent, year) },
                )
            }
        }
    }

    private fun resolveSpecsByExternalGuids(
        conn: Connection,
        specs: List<HistoryEntityLookupSpec>,
        resolved: MutableMap<Int, Long>,
    ) {
        val byTargetType = specs.filter { it.allGuids.isNotEmpty() }.groupBy { it.targetMediaType }
        for ((targetType, group) in byTargetType) {
            val allGuids = group.flatMapTo(LinkedHashSet()) { it.allGuids }
            val entityByGuid = resolveEntityIdsByExternalGuids(conn, targetType, allGuids)
            if (entityByGuid.isEmpty()) continue
            for (spec in group) {
                val primary = MediaProviderGuid.selectPrimary(spec.allGuids)
                val match =
                    (primary?.let { entityByGuid[it] })
                        ?: spec.allGuids.firstNotNullOfOrNull { entityByGuid[it] }
                if (match != null) {
                    resolved[spec.index] = match
                }
            }
        }
    }

    private fun resolveSpecsByNormalizedTuple(
        conn: Connection,
        specs: List<HistoryEntityLookupSpec>,
        resolved: MutableMap<Int, Long>,
    ) {
        val byFallbackKey = HashMap<String, MutableList<Long>>()
        val primaryGuidByEntity = HashMap<Long, String>()
        val candidateEntityIds = LinkedHashSet<Long>()
        val byTargetType = specs.groupBy { it.targetMediaType }
        for ((targetType, group) in byTargetType) {
            val normTitles = group.mapTo(LinkedHashSet()) { it.normTitle }
            for (chunk in normTitles.chunked(QUERY_CHUNK_SIZE)) {
                loadNormalizedTupleCandidatesChunk(
                    conn = conn,
                    targetType = targetType,
                    chunk = chunk,
                    byFallbackKey = byFallbackKey,
                    primaryGuidByEntity = primaryGuidByEntity,
                    candidateEntityIds = candidateEntityIds,
                )
            }
        }
        if (candidateEntityIds.isEmpty()) return

        val knownGuidsByEntity = loadAllGuidsByEntityIds(conn, candidateEntityIds)
        for (spec in specs) {
            val fbKey = spec.fallbackKey ?: continue
            val candidateIds = byFallbackKey[fbKey] ?: continue
            val nonConflicting =
                candidateIds.filter { cid ->
                    val known =
                        buildSet {
                            knownGuidsByEntity[cid]?.let(::addAll)
                            primaryGuidByEntity[cid]?.let(::add)
                        }
                    !guidsConflict(known, spec.allGuids)
                }
            if (nonConflicting.size == 1) {
                resolved[spec.index] = nonConflicting[0]
            }
        }
    }

    private fun loadNormalizedTupleCandidatesChunk(
        conn: Connection,
        targetType: String,
        chunk: List<String>,
        byFallbackKey: MutableMap<String, MutableList<Long>>,
        primaryGuidByEntity: MutableMap<Long, String>,
        candidateEntityIds: MutableSet<Long>,
    ) {
        val placeholders = chunk.joinToString(",") { "?" }
        val sql =
            "SELECT id, norm_title, norm_parent_title, year, provider_guid FROM media_entities " +
                "WHERE media_type = ? AND norm_title IN ($placeholders)"
        conn.prepareStatement(sql).use { stmt ->
            stmt.setString(1, targetType)
            chunk.forEachIndexed { idx, title -> stmt.setString(idx + 2, title) }
            stmt.executeQuery().use { rs ->
                while (rs.next()) {
                    val id = rs.getLong(1)
                    val nt = rs.getString(2)
                    val npt = rs.getString(3)
                    val yr = (rs.getObject(4) as? Number)?.toInt()
                    val primaryGuid = rs.getString(5)?.let(MediaProviderGuid::normalize)
                    val fbKey = buildFallbackCanonicalKey(targetType, nt, npt, yr)
                    byFallbackKey.getOrPut(fbKey) { ArrayList(2) } += id
                    if (primaryGuid != null) {
                        primaryGuidByEntity[id] = primaryGuid
                    }
                    candidateEntityIds += id
                }
            }
        }
    }
}
