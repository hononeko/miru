package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.domain.MediaProviderGuid
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.SqlDialectOps
import app.hononeko.miru.persistence.buildSql
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.model.CanonicalMediaGuidMatchRecord
import app.hononeko.miru.persistence.model.GrandparentItemRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaItemEnrichedMetadataRecord
import app.hononeko.miru.persistence.model.MediaItemHistoryHydrationRecord
import app.hononeko.miru.persistence.model.MovieTargetLookup
import app.hononeko.miru.persistence.model.ResolvedMediaTarget
import app.hononeko.miru.persistence.model.ShowTargetLookup
import app.hononeko.miru.persistence.model.TrackTargetLookup
import app.hononeko.miru.persistence.repository.MediaGraphReadRepository
import app.hononeko.miru.persistence.table.LibrarySectionsTable
import app.hononeko.miru.persistence.table.LibrarySnapshotsTable
import app.hononeko.miru.persistence.table.MediaItemsCacheTable
import arrow.core.Either
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.lowerCase
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import java.sql.Connection
import java.sql.ResultSet
import java.util.concurrent.atomic.AtomicLong

class ExposedMediaGraphReadRepository(
    private val readDatabase: Database,
    private val isCacheActive: () -> Boolean = { false },
) : MediaGraphReadRepository {
    constructor(
        handle: DatabaseHandle,
        isCacheActive: () -> Boolean = { false },
    ) : this(
        readDatabase = handle.readDatabase,
        isCacheActive = isCacheActive,
    )

    private data class DeepSyncSnapshot(
        val deepSyncedServers: Set<String>,
        val allKnownDeepSynced: Boolean,
    )

    private val deepSyncLock = Any()
    private val deepSyncGeneration = AtomicLong(0L)

    @Volatile
    private var deepSyncSnapshot: DeepSyncSnapshot? = null

    fun invalidateDeepSyncCache() {
        synchronized(deepSyncLock) {
            deepSyncGeneration.incrementAndGet()
            deepSyncSnapshot = null
        }
    }

    override suspend fun findGrandparentKeys(
        serverId: String,
        ratingKeys: Set<String>,
    ): Either<MiruError.PersistenceError, Map<String, String>> {
        if (ratingKeys.isEmpty()) return Either.Right(emptyMap())
        return readDatabase.exposedReadQuery("library_find_grandparent_keys") {
            ratingKeys
                .chunked(LIBRARY_QUERY_BATCH_SIZE)
                .flatMap { chunk ->
                    MediaItemsCacheTable
                        .select(MediaItemsCacheTable.ratingKey, MediaItemsCacheTable.grandparentRatingKey)
                        .where {
                            (MediaItemsCacheTable.serverId eq serverId) and
                                (MediaItemsCacheTable.ratingKey inList chunk) and
                                MediaItemsCacheTable.grandparentRatingKey.isNotNull()
                        }.mapNotNull { row ->
                            row[MediaItemsCacheTable.grandparentRatingKey]?.let { row[MediaItemsCacheTable.ratingKey] to it }
                        }
                }.toMap()
        }
    }

    override suspend fun findGrandparentKeysForItems(
        keys: Set<Pair<String, String>>,
    ): Either<MiruError.PersistenceError, Map<Pair<String, String>, String>> {
        if (keys.isEmpty()) return Either.Right(emptyMap())
        return readDatabase.exposedReadQuery("library_find_grandparent_keys_for_items") {
            val result = LinkedHashMap<Pair<String, String>, String>(keys.size)
            val byServer = keys.groupBy({ it.first }, { it.second })
            for ((serverId, ratingKeys) in byServer) {
                for (chunk in ratingKeys.distinct().chunked(LIBRARY_QUERY_BATCH_SIZE)) {
                    MediaItemsCacheTable
                        .select(MediaItemsCacheTable.ratingKey, MediaItemsCacheTable.grandparentRatingKey)
                        .where {
                            (MediaItemsCacheTable.serverId eq serverId) and
                                (MediaItemsCacheTable.ratingKey inList chunk) and
                                MediaItemsCacheTable.grandparentRatingKey.isNotNull()
                        }.forEach { row ->
                            val gp = row[MediaItemsCacheTable.grandparentRatingKey]?.trim()?.takeIf { it.isNotEmpty() }
                            if (gp != null) {
                                result[serverId to row[MediaItemsCacheTable.ratingKey]] = gp
                            }
                        }
                }
            }
            result
        }
    }

    override suspend fun findLeafRatingKeysByGrandparentKeys(
        serverId: String?,
        grandparentRatingKeys: Set<String>,
    ): Either<MiruError.PersistenceError, Set<String>> {
        val normalizedKeys = grandparentRatingKeys.mapNotNull { it.trim().takeIf(String::isNotEmpty) }.toSet()
        if (normalizedKeys.isEmpty()) return Either.Right(emptySet())
        val normalizedServerId = serverId?.trim()?.takeIf { it.isNotEmpty() }
        return readDatabase.exposedReadQuery("library_find_leaf_rating_keys_by_grandparent") {
            val found = LinkedHashSet<String>()
            for (chunk in normalizedKeys.chunked(LIBRARY_QUERY_BATCH_SIZE)) {
                val baseCondition = MediaItemsCacheTable.grandparentRatingKey inList chunk
                val fullCondition =
                    if (normalizedServerId != null) {
                        (MediaItemsCacheTable.serverId eq normalizedServerId) and baseCondition
                    } else {
                        baseCondition
                    }
                MediaItemsCacheTable
                    .select(MediaItemsCacheTable.ratingKey)
                    .where { fullCondition }
                    .forEach { row -> found += row[MediaItemsCacheTable.ratingKey] }
            }
            found
        }
    }

    override suspend fun findCachedGrandparentKeys(
        serverId: String,
        grandparentRatingKeys: Set<String>,
    ): Either<MiruError.PersistenceError, Set<String>> {
        val normalizedServerId = serverId.trim()
        val normalizedKeys = grandparentRatingKeys.mapNotNull { it.trim().takeIf(String::isNotEmpty) }.toSet()
        if (normalizedServerId.isEmpty() || normalizedKeys.isEmpty()) return Either.Right(emptySet())
        return readDatabase.exposedReadQuery("library_find_cached_grandparent_keys") {
            val found = LinkedHashSet<String>()
            for (chunk in normalizedKeys.chunked(LIBRARY_QUERY_BATCH_SIZE)) {
                MediaItemsCacheTable
                    .select(MediaItemsCacheTable.grandparentRatingKey)
                    .withDistinct()
                    .where {
                        (MediaItemsCacheTable.serverId eq normalizedServerId) and
                            (MediaItemsCacheTable.grandparentRatingKey inList chunk)
                    }.forEach { row ->
                        row[MediaItemsCacheTable.grandparentRatingKey]?.let { found += it }
                    }
            }
            found
        }
    }

    override suspend fun findGrandparents(
        serverId: String,
    ): Either<MiruError.PersistenceError, List<GrandparentItemRecord>> =
        readDatabase.exposedReadQuery("library_find_grandparents") {
            MediaItemsCacheTable
                .select(
                    MediaItemsCacheTable.sectionKey,
                    MediaItemsCacheTable.grandparentTitle,
                    MediaItemsCacheTable.grandparentRatingKey,
                ).withDistinct()
                .where {
                    (MediaItemsCacheTable.serverId eq serverId) and
                        MediaItemsCacheTable.grandparentTitle.isNotNull() and
                        MediaItemsCacheTable.grandparentRatingKey.isNotNull()
                }.mapNotNull { row ->
                    val title = row[MediaItemsCacheTable.grandparentTitle] ?: return@mapNotNull null
                    val ratingKey = row[MediaItemsCacheTable.grandparentRatingKey] ?: return@mapNotNull null
                    GrandparentItemRecord(
                        sectionKey = row[MediaItemsCacheTable.sectionKey],
                        title = title,
                        ratingKey = ratingKey,
                    )
                }
        }

    override suspend fun findGrandparentsForRatingKey(
        serverId: String,
        grandparentRatingKey: String,
    ): Either<MiruError.PersistenceError, List<GrandparentItemRecord>> =
        readDatabase.exposedReadQuery("library_find_grandparents_for_rating_key") {
            val direct =
                MediaItemsCacheTable
                    .select(
                        MediaItemsCacheTable.sectionKey,
                        MediaItemsCacheTable.grandparentTitle,
                        MediaItemsCacheTable.grandparentRatingKey,
                    ).withDistinct()
                    .where {
                        (MediaItemsCacheTable.serverId eq serverId) and
                            (MediaItemsCacheTable.grandparentRatingKey eq grandparentRatingKey) and
                            MediaItemsCacheTable.grandparentTitle.isNotNull()
                    }.mapNotNull { row ->
                        val title = row[MediaItemsCacheTable.grandparentTitle] ?: return@mapNotNull null
                        val ratingKey = row[MediaItemsCacheTable.grandparentRatingKey] ?: return@mapNotNull null
                        GrandparentItemRecord(
                            sectionKey = row[MediaItemsCacheTable.sectionKey],
                            title = title,
                            ratingKey = ratingKey,
                        )
                    }
            if (direct.isEmpty()) return@exposedReadQuery emptyList()
            val titles = direct.mapTo(LinkedHashSet()) { it.title }
            MediaItemsCacheTable
                .select(
                    MediaItemsCacheTable.sectionKey,
                    MediaItemsCacheTable.grandparentTitle,
                    MediaItemsCacheTable.grandparentRatingKey,
                ).withDistinct()
                .where {
                    (MediaItemsCacheTable.serverId eq serverId) and
                        (MediaItemsCacheTable.grandparentTitle inList titles) and
                        MediaItemsCacheTable.grandparentRatingKey.isNotNull()
                }.mapNotNull { row ->
                    val title = row[MediaItemsCacheTable.grandparentTitle] ?: return@mapNotNull null
                    val ratingKey = row[MediaItemsCacheTable.grandparentRatingKey] ?: return@mapNotNull null
                    GrandparentItemRecord(
                        sectionKey = row[MediaItemsCacheTable.sectionKey],
                        title = title,
                        ratingKey = ratingKey,
                    )
                }
        }

    override suspend fun findCachedChildrenByGrandparent(
        serverId: String,
        grandparentRatingKey: String,
        mediaType: String,
        allowedSectionKeys: Set<String>?,
        limit: Int,
    ): Either<MiruError.PersistenceError, List<MediaItemCacheRecord>> {
        val normalizedServerId = serverId.trim()
        val normalizedGrandparentKey = grandparentRatingKey.trim()
        val normalizedMediaType = mediaType.trim().lowercase()
        val safeLimit = limit.coerceAtLeast(0)
        val hasRequiredInputs =
            normalizedServerId.isNotEmpty() &&
                normalizedGrandparentKey.isNotEmpty() &&
                normalizedMediaType.isNotEmpty()
        if (!hasRequiredInputs || safeLimit == 0 || allowedSectionKeys?.isEmpty() == true) {
            return Either.Right(emptyList())
        }
        return readDatabase.exposedReadQuery("library_find_cached_children_by_grandparent") {
            var condition: Op<Boolean> =
                (MediaItemsCacheTable.serverId eq normalizedServerId) and
                    (MediaItemsCacheTable.grandparentRatingKey eq normalizedGrandparentKey) and
                    (MediaItemsCacheTable.mediaType.lowerCase() eq normalizedMediaType) and
                    cachedMediaItemNotExcluded()
            if (allowedSectionKeys != null) {
                condition = condition and (MediaItemsCacheTable.sectionKey inList allowedSectionKeys.toList())
            }
            MediaItemsCacheTable
                .selectAll()
                .where { condition }
                .orderBy(
                    MediaItemsCacheTable.parentIndex to SortOrder.ASC_NULLS_LAST,
                    MediaItemsCacheTable.mediaIndex to SortOrder.ASC_NULLS_LAST,
                    MediaItemsCacheTable.title to SortOrder.ASC,
                    MediaItemsCacheTable.ratingKey to SortOrder.ASC,
                ).limit(safeLimit)
                .map { it.toMediaItemCacheRecord() }
        }
    }

    override suspend fun findMediaAvailability(
        keys: Set<Pair<String?, String>>,
    ): Either<MiruError.PersistenceError, Map<Pair<String?, String>, Boolean>> {
        val validKeys = keys.filter { (_, ratingKey) -> ratingKey.isNotBlank() }
        if (validKeys.isEmpty()) return Either.Right(emptyMap())

        return readDatabase.exposedReadQuery("library_find_media_availability") {
            val jdbc = TransactionManager.current().connection.connection as Connection
            val result = HashMap<Pair<String?, String>, Boolean>(validKeys.size)
            val scopedByServer = linkedMapOf<String, LinkedHashSet<String>>()
            val unscopedRatingKeys = linkedSetOf<String>()

            for ((serverId, ratingKey) in validKeys) {
                val normalizedServer = serverId?.trim()?.takeIf { it.isNotEmpty() }
                if (normalizedServer != null) {
                    scopedByServer.getOrPut(normalizedServer) { linkedSetOf() } += ratingKey
                } else {
                    unscopedRatingKeys += ratingKey
                }
            }

            val missingScopedByServer = linkedMapOf<String, Set<String>>()
            for ((serverId, ratingKeys) in scopedByServer) {
                val found = MediaGraphQueries.findLiveKeysInServer(jdbc, serverId, ratingKeys)
                for (rk in found) {
                    result[serverId to rk] = true
                }
                val missing = ratingKeys - found
                if (missing.isNotEmpty()) {
                    missingScopedByServer[serverId] = missing
                }
            }

            val missingUnscoped =
                if (unscopedRatingKeys.isNotEmpty()) {
                    val found = MediaGraphQueries.findLiveKeysInAnyServer(jdbc, unscopedRatingKeys)
                    for (rk in found) {
                        result[null to rk] = true
                    }
                    unscopedRatingKeys - found
                } else {
                    emptySet()
                }

            if (missingScopedByServer.isNotEmpty() || missingUnscoped.isNotEmpty()) {
                val cachedDeepSync = getOrComputeDeepSyncSnapshot()
                if (missingScopedByServer.isNotEmpty()) {
                    val syncedServers =
                        cachedDeepSync?.deepSyncedServers ?: resolveDeepSyncedServers(missingScopedByServer.keys)
                    for ((serverId, missingKeys) in missingScopedByServer) {
                        if (serverId in syncedServers) {
                            for (rk in missingKeys) {
                                result[serverId to rk] = false
                            }
                        }
                    }
                }
                if (missingUnscoped.isNotEmpty() && (cachedDeepSync?.allKnownDeepSynced ?: areAllKnownServersDeepSynced())) {
                    for (rk in missingUnscoped) {
                        result[null to rk] = false
                    }
                }
            }

            result
        }
    }

    override suspend fun resolveLiveShowTargets(
        lookups: Collection<ShowTargetLookup>,
        scopeServerId: String?,
    ): Either<MiruError.PersistenceError, Map<ShowTargetLookup, ResolvedMediaTarget>> {
        val distinctLookups = lookups.distinct()
        if (distinctLookups.isEmpty()) return Either.Right(emptyMap())
        val normalizedScope = scopeServerId?.trim()?.takeIf { it.isNotEmpty() }

        return readDatabase.exposedReadQuery("library_resolve_live_show_targets") {
            val jdbc = TransactionManager.current().connection.connection as Connection
            MediaGraphQueries.resolveLiveShowTargets(jdbc, distinctLookups, normalizedScope)
        }
    }

    override suspend fun resolveLiveMovieTargets(
        lookups: Collection<MovieTargetLookup>,
        scopeServerId: String?,
    ): Either<MiruError.PersistenceError, Map<MovieTargetLookup, ResolvedMediaTarget>> {
        val distinctLookups = lookups.distinct()
        if (distinctLookups.isEmpty()) return Either.Right(emptyMap())
        val normalizedScope = scopeServerId?.trim()?.takeIf { it.isNotEmpty() }

        return readDatabase.exposedReadQuery("library_resolve_live_movie_targets") {
            val jdbc = TransactionManager.current().connection.connection as Connection
            MediaGraphQueries.resolveLiveMovieTargets(jdbc, distinctLookups, normalizedScope)
        }
    }

    override suspend fun resolveLiveTrackTargets(
        lookups: Collection<TrackTargetLookup>,
        scopeServerId: String?,
    ): Either<MiruError.PersistenceError, Map<TrackTargetLookup, ResolvedMediaTarget>> {
        val distinctLookups = lookups.distinct()
        if (distinctLookups.isEmpty()) return Either.Right(emptyMap())
        val normalizedScope = scopeServerId?.trim()?.takeIf { it.isNotEmpty() }

        return readDatabase.exposedReadQuery("library_resolve_live_track_targets") {
            val jdbc = TransactionManager.current().connection.connection as Connection
            MediaGraphQueries.resolveLiveTrackTargets(jdbc, distinctLookups, normalizedScope)
        }
    }

    override suspend fun findEnrichedMetadata(
        keys: Set<Pair<String, String>>,
    ): Either<MiruError.PersistenceError, Map<Pair<String, String>, MediaItemEnrichedMetadataRecord>> {
        if (keys.isEmpty()) return Either.Right(emptyMap())
        return readDatabase.exposedReadQuery("library_find_enriched_metadata") {
            val result = LinkedHashMap<Pair<String, String>, MediaItemEnrichedMetadataRecord>()
            val byServer = keys.groupBy({ it.first }, { it.second })
            for ((serverId, ratingKeys) in byServer) {
                ratingKeys.distinct().chunked(LIBRARY_QUERY_BATCH_SIZE).forEach { chunk ->
                    MediaItemsCacheTable
                        .select(
                            MediaItemsCacheTable.ratingKey,
                            MediaItemsCacheTable.genresJson,
                            MediaItemsCacheTable.directorsJson,
                            MediaItemsCacheTable.castJson,
                            MediaItemsCacheTable.studio,
                            MediaItemsCacheTable.metadataSyncedAtMs,
                        ).where {
                            (MediaItemsCacheTable.serverId eq serverId) and
                                (MediaItemsCacheTable.ratingKey inList chunk) and
                                (
                                    MediaItemsCacheTable.metadataSyncedAtMs.isNotNull() or
                                        MediaItemsCacheTable.genresJson.isNotNull() or
                                        MediaItemsCacheTable.directorsJson.isNotNull() or
                                        MediaItemsCacheTable.castJson.isNotNull() or
                                        MediaItemsCacheTable.studio.isNotNull()
                                )
                        }.forEach { row ->
                            val ratingKey = row[MediaItemsCacheTable.ratingKey]
                            val record = row.toMediaItemEnrichedMetadataRecord()
                            if (record.hasAnyEnrichedFields()) {
                                result[serverId to ratingKey] = record
                            }
                        }
                }
            }
            result
        }
    }

    override suspend fun findShowEnrichedMetadata(
        keys: Set<Pair<String, String>>,
    ): Either<MiruError.PersistenceError, Map<Pair<String, String>, MediaItemEnrichedMetadataRecord>> {
        if (keys.isEmpty()) return Either.Right(emptyMap())
        return readDatabase.exposedReadQuery("library_find_show_enriched_metadata") {
            val result = LinkedHashMap<Pair<String, String>, MediaItemEnrichedMetadataRecord>()
            val byServer = keys.groupBy({ it.first }, { it.second })
            for ((serverId, grandparentKeys) in byServer) {
                grandparentKeys.distinct().chunked(LIBRARY_QUERY_BATCH_SIZE).forEach { chunk ->
                    MediaItemsCacheTable
                        .select(
                            MediaItemsCacheTable.grandparentRatingKey,
                            MediaItemsCacheTable.genresJson,
                            MediaItemsCacheTable.directorsJson,
                            MediaItemsCacheTable.castJson,
                            MediaItemsCacheTable.studio,
                            MediaItemsCacheTable.metadataSyncedAtMs,
                            MediaItemsCacheTable.grandparentProviderGuid,
                            MediaItemsCacheTable.grandparentExternalGuidsJson,
                        ).where {
                            (MediaItemsCacheTable.serverId eq serverId) and
                                (MediaItemsCacheTable.grandparentRatingKey inList chunk) and
                                (
                                    MediaItemsCacheTable.genresJson.isNotNull() or
                                        MediaItemsCacheTable.studio.isNotNull() or
                                        MediaItemsCacheTable.castJson.isNotNull() or
                                        MediaItemsCacheTable.directorsJson.isNotNull() or
                                        MediaItemsCacheTable.grandparentProviderGuid.isNotNull() or
                                        MediaItemsCacheTable.grandparentExternalGuidsJson.isNotNull()
                                )
                        }.forEach { row ->
                            val gpKey =
                                row[MediaItemsCacheTable.grandparentRatingKey]?.trim()?.takeIf { it.isNotEmpty() }
                                    ?: return@forEach
                            val gpGuid = row[MediaItemsCacheTable.grandparentProviderGuid]?.trim()?.takeIf { it.isNotEmpty() }
                            val gpExternalGuids =
                                MediaProviderGuid.normalizeAll(
                                    decodeStringListJson(row[MediaItemsCacheTable.grandparentExternalGuidsJson]) +
                                        listOfNotNull(gpGuid),
                                )
                            val record =
                                row.toMediaItemEnrichedMetadataRecord().copy(
                                    providerGuid = MediaProviderGuid.selectPrimary(gpExternalGuids) ?: gpGuid,
                                    externalGuids = gpExternalGuids,
                                )
                            if (!record.hasAnyEnrichedFields() && record.providerGuid == null && record.externalGuids.isEmpty()) {
                                return@forEach
                            }
                            val mapKey = serverId to gpKey
                            val existing = result[mapKey]
                            result[mapKey] =
                                if (existing == null) {
                                    record
                                } else {
                                    val mergedGuids =
                                        MediaProviderGuid.normalizeAll(
                                            existing.externalGuids +
                                                record.externalGuids +
                                                listOfNotNull(existing.providerGuid, record.providerGuid),
                                        )
                                    existing.copy(
                                        genres = existing.genres.ifEmpty { record.genres },
                                        studio = existing.studio?.takeIf { it.isNotBlank() } ?: record.studio,
                                        cast = existing.cast.ifEmpty { record.cast },
                                        directors = existing.directors.ifEmpty { record.directors },
                                        providerGuid =
                                            MediaProviderGuid.selectPrimary(mergedGuids)
                                                ?: existing.providerGuid
                                                ?: record.providerGuid,
                                        externalGuids = mergedGuids,
                                    )
                                }
                        }
                }
            }
            result
        }
    }

    override suspend fun findMediaByExternalGuid(
        providerGuid: String,
        mediaType: String?,
        serverId: String?,
    ): Either<MiruError.PersistenceError, List<CanonicalMediaGuidMatchRecord>> {
        val trimmedGuid = providerGuid.trim()
        if (trimmedGuid.isEmpty()) return Either.Right(emptyList())
        return readDatabase.exposedReadQuery("library_find_media_by_external_guid") {
            val jdbc = TransactionManager.current().connection.connection as Connection
            MediaGraphQueries.findMediaByExternalGuid(
                conn = jdbc,
                providerGuid = trimmedGuid,
                mediaType = mediaType,
                serverId = serverId,
            )
        }
    }

    override suspend fun resolveMediaEntityIdsByExternalGuids(
        mediaType: String,
        providerGuids: Collection<String>,
    ): Either<MiruError.PersistenceError, Map<String, Long>> {
        if (providerGuids.isEmpty()) return Either.Right(emptyMap())
        return readDatabase.exposedReadQuery("library_resolve_entity_ids_by_external_guids") {
            val jdbc = TransactionManager.current().connection.connection as Connection
            MediaGraphQueries.resolveEntityIdsByExternalGuids(
                conn = jdbc,
                mediaType = mediaType,
                providerGuids = providerGuids,
            )
        }
    }

    override suspend fun resolveMediaEntityIdsByRatingKeys(
        mediaType: String,
        ratingKeys: Collection<String>,
    ): Either<MiruError.PersistenceError, Map<String, Long>> {
        if (ratingKeys.isEmpty()) return Either.Right(emptyMap())
        return readDatabase.exposedReadQuery("library_resolve_entity_ids_by_rating_keys") {
            val jdbc = TransactionManager.current().connection.connection as Connection
            MediaGraphQueries.resolveEntityIdsByRatingKeys(
                conn = jdbc,
                mediaType = mediaType,
                ratingKeys = ratingKeys,
            )
        }
    }

    override suspend fun forEachHistoryHydrationByServer(
        serverId: String,
        chunkSize: Int,
        onChunk: (List<MediaItemHistoryHydrationRecord>) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> {
        val normalizedServerId = serverId.trim()
        if (normalizedServerId.isEmpty()) return Either.Right(Unit)
        val effectiveChunkSize = chunkSize.coerceAtLeast(1)
        var afterRatingKey: String? = null
        while (true) {
            val chunkResult =
                readDatabase.exposedReadQuery("library_find_history_hydration_by_server_chunk") {
                    val query =
                        buildSql(SqlDialectOps.forDatabase(readDatabase)) {
                            bind("serverId", normalizedServerId)
                            bind("limit", effectiveChunkSize)
                            val cursorPredicate =
                                afterRatingKey?.let { cursor ->
                                    bind("afterRatingKey", cursor)
                                    " AND rating_key > :afterRatingKey"
                                }.orEmpty()
                            append(
                                """
                                SELECT
                                    rating_key,
                                    section_key,
                                    duration_ms,
                                    year,
                                    thumb_path,
                                    provider_guid,
                                    external_guids_json,
                                    grandparent_provider_guid,
                                    grandparent_external_guids_json,
                                    parent_index,
                                    media_index
                                FROM media_items_cache
                                WHERE server_id = :serverId$cursorPredicate
                                ORDER BY rating_key ASC
                                LIMIT :limit
                                """.trimIndent(),
                            )
                        }
                    exec(query.sql, args = query.toExposedArgs(), explicitStatementType = StatementType.SELECT) { rs ->
                        val rows = ArrayList<MediaItemHistoryHydrationRecord>(minOf(effectiveChunkSize, LIBRARY_QUERY_BATCH_SIZE))
                        while (rs.next()) {
                            rows += rs.toHistoryHydrationRecord()
                        }
                        rows
                    }.orEmpty()
                }
            val chunk =
                when (chunkResult) {
                    is Either.Left -> return chunkResult
                    is Either.Right -> chunkResult.value
                }
            if (chunk.isEmpty()) break
            onChunk(chunk)
            if (chunk.size < effectiveChunkSize) break
            afterRatingKey = chunk.last().ratingKey
        }
        return Either.Right(Unit)
    }

    override suspend fun findHistoryHydrationByServer(
        serverId: String,
        chunkSize: Int,
    ): Either<MiruError.PersistenceError, Map<String, MediaItemHistoryHydrationRecord>> {
        val normalizedServerId = serverId.trim()
        if (normalizedServerId.isEmpty()) return Either.Right(emptyMap())
        val result = LinkedHashMap<String, MediaItemHistoryHydrationRecord>()
        return forEachHistoryHydrationByServer(normalizedServerId, chunkSize) { chunk ->
            for (record in chunk) {
                result[record.ratingKey] = record
            }
        }.map { result }
    }

    override suspend fun findHistoryHydrationByRatingKeys(
        serverId: String,
        ratingKeys: Collection<String>,
    ): Either<MiruError.PersistenceError, Map<String, MediaItemHistoryHydrationRecord>> {
        val normalizedServerId = serverId.trim()
        val uniqueKeys = ratingKeys.mapNotNullTo(LinkedHashSet()) { it.trim().takeIf(String::isNotEmpty) }
        if (normalizedServerId.isEmpty() || uniqueKeys.isEmpty()) return Either.Right(emptyMap())
        return readDatabase.exposedReadQuery("library_find_history_hydration_by_rating_keys") {
            val dialect = SqlDialectOps.forDatabase(readDatabase)
            val result = LinkedHashMap<String, MediaItemHistoryHydrationRecord>(uniqueKeys.size)
            for (chunk in uniqueKeys.chunked(LIBRARY_QUERY_BATCH_SIZE)) {
                val query =
                    buildSql(dialect) {
                        append(
                            """
                            SELECT
                                rating_key,
                                section_key,
                                duration_ms,
                                year,
                                thumb_path,
                                provider_guid,
                                external_guids_json,
                                grandparent_provider_guid,
                                grandparent_external_guids_json,
                                parent_index,
                                media_index
                            FROM media_items_cache
                            WHERE server_id = 
                            """.trimIndent(),
                        )
                        param(normalizedServerId)
                        append(" AND ")
                        inStrings("rating_key", chunk)
                    }
                exec(query.sql, args = query.toExposedArgs(), explicitStatementType = StatementType.SELECT) { rs ->
                    while (rs.next()) {
                        val record = rs.toHistoryHydrationRecord()
                        result[record.ratingKey] = record
                    }
                }
            }
            result
        }
    }

    private fun getOrComputeDeepSyncSnapshot(): DeepSyncSnapshot? {
        if (!isCacheActive()) return null
        deepSyncSnapshot?.let { return it }
        val gen = deepSyncGeneration.get()
        val sectionsByServer = HashMap<String, HashSet<String>>()
        LibrarySectionsTable
            .select(LibrarySectionsTable.serverId, LibrarySectionsTable.sectionKey)
            .forEach { row ->
                sectionsByServer
                    .getOrPut(row[LibrarySectionsTable.serverId]) { HashSet() }
                    .add(row[LibrarySectionsTable.sectionKey])
            }
        val syncedSections = loadSyncedSectionPairs(serverIds = null)
        val serversWithSyncedData = syncedSections.mapTo(HashSet()) { it.first }
        val allServerIds = sectionsByServer.keys + serversWithSyncedData
        val deepSynced = HashSet<String>()
        for (serverId in allServerIds) {
            val sections = sectionsByServer[serverId]
            val isSynced =
                if (sections.isNullOrEmpty()) {
                    serverId in serversWithSyncedData
                } else {
                    sections.all { sectionKey -> (serverId to sectionKey) in syncedSections }
                }
            if (isSynced) {
                deepSynced += serverId
            }
        }
        val allKnown =
            syncedSections.isNotEmpty() &&
                (
                    sectionsByServer.isEmpty() ||
                        sectionsByServer.all { (serverId, sections) ->
                            sections.all { sectionKey -> (serverId to sectionKey) in syncedSections }
                        }
                )
        val computed = DeepSyncSnapshot(deepSyncedServers = deepSynced, allKnownDeepSynced = allKnown)
        if (isCacheActive()) {
            synchronized(deepSyncLock) {
                if (isCacheActive() && deepSyncGeneration.get() == gen) {
                    deepSyncSnapshot = computed
                }
            }
        }
        return computed
    }

    /**
     * A server has an authoritative `media_items_cache` when:
     * - it has known `library_sections` and every section has at least one row in `library_snapshots` or
     *   `media_items_cache` (fast-count syncs write only `library_sections`, never snapshots or cache rows), OR
     * - it has no `library_sections` rows yet (e.g. minimal fixtures) but does have cached items or snapshots.
     */
    private fun resolveDeepSyncedServers(serverIds: Set<String>): Set<String> {
        if (serverIds.isEmpty()) return emptySet()
        val sectionsByServer = HashMap<String, HashSet<String>>()
        LibrarySectionsTable
            .select(LibrarySectionsTable.serverId, LibrarySectionsTable.sectionKey)
            .where { LibrarySectionsTable.serverId inList serverIds }
            .forEach { row ->
                sectionsByServer
                    .getOrPut(row[LibrarySectionsTable.serverId]) { HashSet() }
                    .add(row[LibrarySectionsTable.sectionKey])
            }

        val syncedSections = loadSyncedSectionPairs(serverIds)
        val serversWithSyncedData = syncedSections.mapTo(HashSet()) { it.first }
        val result = HashSet<String>()
        for (serverId in serverIds) {
            val sections = sectionsByServer[serverId]
            val isSynced =
                if (sections.isNullOrEmpty()) {
                    serverId in serversWithSyncedData
                } else {
                    sections.all { sectionKey -> (serverId to sectionKey) in syncedSections }
                }
            if (isSynced) {
                result += serverId
            }
        }
        return result
    }

    private fun areAllKnownServersDeepSynced(): Boolean {
        val sectionsByServer = HashMap<String, HashSet<String>>()
        LibrarySectionsTable
            .select(LibrarySectionsTable.serverId, LibrarySectionsTable.sectionKey)
            .forEach { row ->
                sectionsByServer
                    .getOrPut(row[LibrarySectionsTable.serverId]) { HashSet() }
                    .add(row[LibrarySectionsTable.sectionKey])
            }

        val syncedSections = loadSyncedSectionPairs(serverIds = null)
        if (syncedSections.isEmpty()) return false
        if (sectionsByServer.isEmpty()) return true
        return sectionsByServer.all { (serverId, sections) ->
            sections.all { sectionKey -> (serverId to sectionKey) in syncedSections }
        }
    }

    private fun loadSyncedSectionPairs(serverIds: Set<String>?): Set<Pair<String, String>> {
        val pairs = HashSet<Pair<String, String>>()
        LibrarySnapshotsTable
            .select(LibrarySnapshotsTable.serverId, LibrarySnapshotsTable.sectionKey)
            .withDistinct()
            .let { query -> if (serverIds != null) query.where { LibrarySnapshotsTable.serverId inList serverIds } else query }
            .forEach { row ->
                pairs += row[LibrarySnapshotsTable.serverId] to row[LibrarySnapshotsTable.sectionKey]
            }
        MediaItemsCacheTable
            .select(MediaItemsCacheTable.serverId, MediaItemsCacheTable.sectionKey)
            .withDistinct()
            .let { query -> if (serverIds != null) query.where { MediaItemsCacheTable.serverId inList serverIds } else query }
            .forEach { row ->
                pairs += row[MediaItemsCacheTable.serverId] to row[MediaItemsCacheTable.sectionKey]
            }
        return pairs
    }

    private fun MediaItemEnrichedMetadataRecord.hasAnyEnrichedFields(): Boolean =
        listOf(genres, directors, cast).any { it.isNotEmpty() } || !studio.isNullOrBlank()

    private fun ResultSet.toHistoryHydrationRecord(): MediaItemHistoryHydrationRecord {
        val durationVal = getLong("duration_ms").takeUnless { wasNull() }
        val yearVal = getInt("year").takeUnless { wasNull() }
        val parentIdx = getInt("parent_index").takeUnless { wasNull() }
        val mediaIdx = getInt("media_index").takeUnless { wasNull() }
        return MediaItemHistoryHydrationRecord(
            ratingKey = getString("rating_key"),
            sectionKey = getString("section_key"),
            durationMs = durationVal,
            year = yearVal,
            thumbPath = getString("thumb_path"),
            providerGuid = getString("provider_guid"),
            externalGuids = decodeStringListJson(getString("external_guids_json")),
            grandparentProviderGuid = getString("grandparent_provider_guid"),
            grandparentExternalGuids = decodeStringListJson(getString("grandparent_external_guids_json")),
            parentIndex = parentIdx,
            mediaIndex = mediaIdx,
        )
    }
}
