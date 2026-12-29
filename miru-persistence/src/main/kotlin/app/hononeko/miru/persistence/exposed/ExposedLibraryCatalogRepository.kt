package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.DatabaseTelemetryRegistry
import app.hononeko.miru.persistence.SqlDialectOps
import app.hononeko.miru.persistence.buildSql
import app.hononeko.miru.persistence.exposedQuery
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.jdbcConnection
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.LibrarySnapshotRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.port.CoreWriteOperation
import app.hononeko.miru.persistence.port.runAfterTransactionCommit
import app.hononeko.miru.persistence.repository.LibraryCatalogRepository
import app.hononeko.miru.persistence.table.LibrarySectionsTable
import app.hononeko.miru.persistence.table.LibrarySnapshotsTable
import app.hononeko.miru.persistence.table.MediaItemsCacheTable
import app.hononeko.miru.persistence.table.ServerExcludedLibrariesTable
import arrow.core.Either
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.lowerCase
import org.jetbrains.exposed.v1.core.notExists
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.batchUpsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.upsert

internal const val LIBRARY_QUERY_BATCH_SIZE = 500
internal const val LIBRARY_MILLIS_PER_DAY = 86_400_000L

internal fun librarySectionNotExcluded(): Op<Boolean> =
    notExists(
        ServerExcludedLibrariesTable
            .select(ServerExcludedLibrariesTable.sectionKey)
            .where {
                (ServerExcludedLibrariesTable.serverId eq LibrarySectionsTable.serverId) and
                    (ServerExcludedLibrariesTable.sectionKey eq LibrarySectionsTable.sectionKey)
            },
    )

internal fun cachedMediaItemNotExcluded(): Op<Boolean> =
    notExists(
        ServerExcludedLibrariesTable
            .select(ServerExcludedLibrariesTable.sectionKey)
            .where {
                (ServerExcludedLibrariesTable.serverId eq MediaItemsCacheTable.serverId) and
                    (ServerExcludedLibrariesTable.sectionKey eq MediaItemsCacheTable.sectionKey)
            },
    )

class ExposedLibraryCatalogRepository(
    private val database: Database,
    private val readDatabase: Database = database,
    private val onDeepSyncStateChanged: () -> Unit = {},
) : LibraryCatalogRepository {
    constructor(
        handle: DatabaseHandle,
        onDeepSyncStateChanged: () -> Unit = {},
    ) : this(
        database = handle.database,
        readDatabase = handle.readDatabase,
        onDeepSyncStateChanged = onDeepSyncStateChanged,
    )

    override suspend fun upsertSection(section: LibrarySectionRecord): Either<MiruError.PersistenceError, Unit> =
        database
            .exposedQuery("library_upsert_section") {
                LibrarySectionsTable.upsert(
                    LibrarySectionsTable.serverId,
                    LibrarySectionsTable.sectionKey,
                ) {
                    it[serverId] = section.serverId
                    it[sectionKey] = section.sectionKey
                    it[title] = section.title
                    it[sectionType] = section.sectionType
                    it[itemCount] = section.itemCount
                    it[childCount] = section.childCount
                    it[leafCount] = section.leafCount
                    it[totalSizeBytes] = section.totalSizeBytes
                    it[totalDurationMs] = section.totalDurationMs
                    it[lastSyncedAtMs] = section.lastSyncedAtMs
                    it[updatedAtMs] = section.updatedAtMs
                }
            }.map { }.also {
                runAfterTransactionCommit(onDeepSyncStateChanged)
            }

    override suspend fun findAllSections(): Either<MiruError.PersistenceError, List<LibrarySectionRecord>> =
        readDatabase.exposedReadQuery("library_find_all_sections") {
            LibrarySectionsTable
                .selectAll()
                .where { librarySectionNotExcluded() }
                .orderBy(
                    LibrarySectionsTable.serverId to SortOrder.ASC,
                    LibrarySectionsTable.title to SortOrder.ASC,
                    LibrarySectionsTable.sectionKey to SortOrder.ASC,
                ).map { it.toLibrarySectionRecord() }
        }

    override suspend fun findSection(
        serverId: String,
        sectionKey: String,
    ): Either<MiruError.PersistenceError, LibrarySectionRecord?> =
        readDatabase.exposedReadQuery("library_find_section") {
            LibrarySectionsTable
                .selectAll()
                .where {
                    (LibrarySectionsTable.serverId eq serverId) and
                        (LibrarySectionsTable.sectionKey eq sectionKey) and
                        librarySectionNotExcluded()
                }.singleOrNull()
                ?.toLibrarySectionRecord()
        }

    override suspend fun findSectionsByKey(sectionKey: String): Either<MiruError.PersistenceError, List<LibrarySectionRecord>> =
        readDatabase.exposedReadQuery("library_find_sections_by_key") {
            LibrarySectionsTable
                .selectAll()
                .where { (LibrarySectionsTable.sectionKey eq sectionKey) and librarySectionNotExcluded() }
                .orderBy(LibrarySectionsTable.serverId to SortOrder.ASC)
                .map { it.toLibrarySectionRecord() }
        }

    override suspend fun findSectionsByServer(serverId: String): Either<MiruError.PersistenceError, List<LibrarySectionRecord>> =
        readDatabase.exposedReadQuery("library_find_sections_by_server") {
            LibrarySectionsTable
                .selectAll()
                .where { (LibrarySectionsTable.serverId eq serverId) and librarySectionNotExcluded() }
                .orderBy(LibrarySectionsTable.title to SortOrder.ASC, LibrarySectionsTable.sectionKey to SortOrder.ASC)
                .map { it.toLibrarySectionRecord() }
        }

    override suspend fun findSectionsByServerIncludingExcluded(
        serverId: String,
    ): Either<MiruError.PersistenceError, List<LibrarySectionRecord>> =
        readDatabase.exposedReadQuery("library_find_sections_by_server_including_excluded") {
            LibrarySectionsTable
                .selectAll()
                .where { LibrarySectionsTable.serverId eq serverId }
                .orderBy(LibrarySectionsTable.title to SortOrder.ASC, LibrarySectionsTable.sectionKey to SortOrder.ASC)
                .map { it.toLibrarySectionRecord() }
        }

    override suspend fun insertSnapshot(snapshot: LibrarySnapshotRecord): Either<MiruError.PersistenceError, Unit> =
        database
            .exposedQuery("library_insert_snapshot") {
                LibrarySnapshotsTable.insert {
                    it[id] = snapshot.id
                    it[serverId] = snapshot.serverId
                    it[sectionKey] = snapshot.sectionKey
                    it[capturedAtMs] = snapshot.capturedAtMs
                    it[itemCount] = snapshot.itemCount
                    it[childCount] = snapshot.childCount
                    it[leafCount] = snapshot.leafCount
                    it[totalSizeBytes] = snapshot.totalSizeBytes
                    it[totalDurationMs] = snapshot.totalDurationMs
                    it[aggregatesJson] = snapshot.aggregatesJson
                }
            }.map { }.also {
                runAfterTransactionCommit(onDeepSyncStateChanged)
            }

    override suspend fun findSnapshots(
        serverId: String,
        sectionKey: String,
        limit: Int,
        fromMs: Long?,
        toMs: Long?,
    ): Either<MiruError.PersistenceError, List<LibrarySnapshotRecord>> =
        readDatabase.exposedReadQuery("library_find_snapshots") {
            val safeLimit = limit.coerceAtLeast(0)
            if (safeLimit == 0) return@exposedReadQuery emptyList()

            var condition: Op<Boolean> =
                (LibrarySnapshotsTable.serverId eq serverId) and (LibrarySnapshotsTable.sectionKey eq sectionKey)
            fromMs?.let { condition = condition and (LibrarySnapshotsTable.capturedAtMs greaterEq it) }
            toMs?.let { condition = condition and (LibrarySnapshotsTable.capturedAtMs lessEq it) }

            LibrarySnapshotsTable
                .selectAll()
                .where { condition }
                .orderBy(LibrarySnapshotsTable.capturedAtMs to SortOrder.DESC, LibrarySnapshotsTable.id to SortOrder.ASC)
                .limit(safeLimit)
                .map { it.toLibrarySnapshotRecord() }
        }

    override suspend fun compactSnapshots(olderThanMs: Long): Either<MiruError.PersistenceError, Int> {
        if (olderThanMs <= Long.MIN_VALUE + LIBRARY_MILLIS_PER_DAY) return Either.Right(0)
        val alignedCutoffMs = Math.floorDiv(olderThanMs, LIBRARY_MILLIS_PER_DAY) * LIBRARY_MILLIS_PER_DAY
        return database.exposedQuery("library_compact_snapshots") {
            val dialect = SqlDialectOps.forDatabase(database)
            val utcDayExpr = dialect.utcDayBucket("captured_at_ms")
            val idsToDelete =
                buildSql(dialect) {
                    append(
                        """
                        SELECT id
                        FROM (
                            SELECT
                                id,
                                ROW_NUMBER() OVER (
                                    PARTITION BY server_id, section_key, $utcDayExpr
                                    ORDER BY captured_at_ms DESC, id DESC
                                ) AS row_num
                            FROM library_snapshots
                            WHERE captured_at_ms < :cutoffMs
                        ) ranked
                        WHERE row_num > 1
                        """.trimIndent(),
                    )
                    bind("cutoffMs", alignedCutoffMs)
                }.query(this, dialect) { rs ->
                    val ids = mutableListOf<String>()
                    while (rs.next()) {
                        ids += rs.getString("id")
                    }
                    ids
                }
            if (idsToDelete.isEmpty()) return@exposedQuery 0

            var deleted = 0
            idsToDelete.chunked(LIBRARY_QUERY_BATCH_SIZE).forEach { chunk ->
                deleted += LibrarySnapshotsTable.deleteWhere { LibrarySnapshotsTable.id inList chunk }
            }
            deleted
        }.also { result ->
            if (result.fold(ifLeft = { true }, ifRight = { it > 0 })) {
                runAfterTransactionCommit(onDeepSyncStateChanged)
            }
        }
    }

    override suspend fun upsertMediaItems(items: List<MediaItemCacheRecord>): Either<MiruError.PersistenceError, Int> {
        if (items.isEmpty()) return Either.Right(0)
        return database.exposedQuery("library_upsert_media_items") {
            val (enriched, unenriched) = items.partition { it.metadataSyncedAtMs != null }
            upsertMediaItemBatch(enriched, preserveExistingMetadataOnConflict = false)
            upsertMediaItemBatch(unenriched, preserveExistingMetadataOnConflict = true)
            val jdbc = jdbcConnection()
            val graphStartNanos = System.nanoTime()
            MediaGraphStore.syncFromCacheItems(jdbc, items)
            DatabaseTelemetryRegistry.forDatabase(database)?.recordCoreWrite(
                operation = CoreWriteOperation.MEDIA_GRAPH_UPSERT,
                durationNanos = (System.nanoTime() - graphStartNanos).coerceAtLeast(0L),
            )
            items.size
        }.also {
            runAfterTransactionCommit(onDeepSyncStateChanged)
        }
    }

    private fun upsertMediaItemBatch(
        items: List<MediaItemCacheRecord>,
        preserveExistingMetadataOnConflict: Boolean,
    ) {
        if (items.isEmpty()) return
        // Deduplicate by PK (last-write-wins) so PostgreSQL reWriteBatchedInserts multi-row ON CONFLICT
        // statements never touch the same key twice in a single command (SQLSTATE 21000).
        val deduplicated =
            if (items.size <= 1) {
                items
            } else {
                LinkedHashMap<Pair<String, String>, MediaItemCacheRecord>(items.size)
                    .apply { items.forEach { put(it.serverId to it.ratingKey, it) } }
                    .values
                    .toList()
            }
        val excludedColumns =
            if (preserveExistingMetadataOnConflict) {
                listOf(
                    MediaItemsCacheTable.genresJson,
                    MediaItemsCacheTable.directorsJson,
                    MediaItemsCacheTable.castJson,
                    MediaItemsCacheTable.studio,
                    MediaItemsCacheTable.hasEnrichedMetadata,
                    MediaItemsCacheTable.metadataSyncedAtMs,
                    MediaItemsCacheTable.grandparentProviderGuid,
                    MediaItemsCacheTable.grandparentExternalGuidsJson,
                )
            } else {
                null
            }
        deduplicated.chunked(LIBRARY_QUERY_BATCH_SIZE).forEach { chunk ->
            MediaItemsCacheTable.batchUpsert(
                data = chunk,
                MediaItemsCacheTable.serverId,
                MediaItemsCacheTable.ratingKey,
                onUpdateExclude = excludedColumns,
                shouldReturnGeneratedValues = false,
            ) { item ->
                this[MediaItemsCacheTable.serverId] = item.serverId
                this[MediaItemsCacheTable.ratingKey] = item.ratingKey
                this[MediaItemsCacheTable.sectionKey] = item.sectionKey
                this[MediaItemsCacheTable.mediaType] = item.mediaType
                this[MediaItemsCacheTable.title] = item.title
                this[MediaItemsCacheTable.parentTitle] = item.parentTitle
                this[MediaItemsCacheTable.grandparentTitle] = item.grandparentTitle
                this[MediaItemsCacheTable.year] = item.year
                this[MediaItemsCacheTable.thumbPath] = item.thumbPath
                this[MediaItemsCacheTable.durationMs] = item.durationMs
                this[MediaItemsCacheTable.fileSizeBytes] = item.tech.fileSizeBytes
                this[MediaItemsCacheTable.videoResolution] = item.tech.videoResolution
                this[MediaItemsCacheTable.videoCodec] = item.tech.videoCodec
                this[MediaItemsCacheTable.audioCodec] = item.tech.audioCodec
                this[MediaItemsCacheTable.addedAtMs] = item.addedAtMs
                this[MediaItemsCacheTable.updatedAtMs] = item.updatedAtMs
                this[MediaItemsCacheTable.grandparentRatingKey] = item.grandparentRatingKey
                val genresJson = encodeNullableStringList(item.genres)
                val directorsJson = encodeNullableStringList(item.directors)
                val castJson = encodeNullableStringList(item.cast)
                val studio = item.studio?.trim()?.takeIf { it.isNotEmpty() }
                this[MediaItemsCacheTable.genresJson] = genresJson
                this[MediaItemsCacheTable.directorsJson] = directorsJson
                this[MediaItemsCacheTable.castJson] = castJson
                this[MediaItemsCacheTable.studio] = studio
                this[MediaItemsCacheTable.hasEnrichedMetadata] =
                    genresJson != null || directorsJson != null || castJson != null || studio != null
                this[MediaItemsCacheTable.metadataSyncedAtMs] = item.metadataSyncedAtMs
                this[MediaItemsCacheTable.providerGuid] = item.providerGuid?.trim()?.takeIf { it.isNotEmpty() }
                this[MediaItemsCacheTable.externalGuidsJson] = encodeNullableStringList(item.externalGuids)
                this[MediaItemsCacheTable.grandparentProviderGuid] = item.grandparentProviderGuid?.trim()?.takeIf { it.isNotEmpty() }
                this[MediaItemsCacheTable.grandparentExternalGuidsJson] = encodeNullableStringList(item.grandparentExternalGuids)
                this[MediaItemsCacheTable.parentIndex] = item.parentIndex
                this[MediaItemsCacheTable.mediaIndex] = item.mediaIndex
            }
        }
    }

    override suspend fun deleteItemsNotIn(
        serverId: String,
        sectionKey: String,
        activeRatingKeys: Set<String>,
    ): Either<MiruError.PersistenceError, Int> =
        database.exposedQuery("library_delete_items_not_in") {
            if (activeRatingKeys.isEmpty()) {
                val existingRows =
                    MediaItemsCacheTable
                        .select(MediaItemsCacheTable.ratingKey, MediaItemsCacheTable.grandparentRatingKey)
                        .where {
                            (MediaItemsCacheTable.serverId eq serverId) and (MediaItemsCacheTable.sectionKey eq sectionKey)
                        }.map { it[MediaItemsCacheTable.ratingKey] to it[MediaItemsCacheTable.grandparentRatingKey] }
                val deletedCount =
                    MediaItemsCacheTable.deleteWhere {
                        (MediaItemsCacheTable.serverId eq serverId) and (MediaItemsCacheTable.sectionKey eq sectionKey)
                    }
                if (existingRows.isNotEmpty()) {
                    val jdbc = jdbcConnection()
                    MediaGraphStore.markPrunedKeysOffline(
                        conn = jdbc,
                        serverId = serverId,
                        deletedRatingKeys = existingRows.map { it.first },
                        deletedGrandparentKeys = existingRows.mapNotNull { it.second },
                    )
                }
                return@exposedQuery deletedCount
            }

            val existingRows =
                MediaItemsCacheTable
                    .select(MediaItemsCacheTable.ratingKey, MediaItemsCacheTable.grandparentRatingKey)
                    .where {
                        (MediaItemsCacheTable.serverId eq serverId) and (MediaItemsCacheTable.sectionKey eq sectionKey)
                    }.map { it[MediaItemsCacheTable.ratingKey] to it[MediaItemsCacheTable.grandparentRatingKey] }

            val toDeleteRows = existingRows.filter { it.first !in activeRatingKeys }
            if (toDeleteRows.isEmpty()) return@exposedQuery 0

            val toDelete = toDeleteRows.map { it.first }
            var deletedCount = 0
            toDelete.chunked(LIBRARY_QUERY_BATCH_SIZE).forEach { chunk ->
                deletedCount +=
                    MediaItemsCacheTable.deleteWhere {
                        (MediaItemsCacheTable.serverId eq serverId) and
                            (MediaItemsCacheTable.sectionKey eq sectionKey) and
                            (MediaItemsCacheTable.ratingKey inList chunk)
                    }
            }
            val jdbc = jdbcConnection()
            MediaGraphStore.markPrunedKeysOffline(
                conn = jdbc,
                serverId = serverId,
                deletedRatingKeys = toDelete,
                deletedGrandparentKeys = toDeleteRows.mapNotNull { it.second },
            )
            deletedCount
        }.also { result ->
            if (result.fold(ifLeft = { true }, ifRight = { it > 0 })) {
                runAfterTransactionCommit(onDeepSyncStateChanged)
            }
        }

    override suspend fun deleteItemsUpdatedBefore(
        serverId: String,
        sectionKey: String,
        updatedBeforeMs: Long,
    ): Either<MiruError.PersistenceError, Int> =
        database.exposedQuery("library_delete_items_updated_before") {
            val stalePredicate =
                (MediaItemsCacheTable.serverId eq serverId) and
                    (MediaItemsCacheTable.sectionKey eq sectionKey) and
                    (MediaItemsCacheTable.updatedAtMs less updatedBeforeMs)
            val staleRows =
                MediaItemsCacheTable
                    .select(MediaItemsCacheTable.ratingKey, MediaItemsCacheTable.grandparentRatingKey)
                    .where { stalePredicate }
                    .map { it[MediaItemsCacheTable.ratingKey] to it[MediaItemsCacheTable.grandparentRatingKey] }
            if (staleRows.isEmpty()) return@exposedQuery 0

            val deletedCount = MediaItemsCacheTable.deleteWhere { stalePredicate }
            val jdbc = jdbcConnection()
            MediaGraphStore.markPrunedKeysOffline(
                conn = jdbc,
                serverId = serverId,
                deletedRatingKeys = staleRows.map { it.first },
                deletedGrandparentKeys = staleRows.mapNotNull { it.second },
            )
            deletedCount
        }.also { result ->
            if (result.fold(ifLeft = { true }, ifRight = { it > 0 })) {
                runAfterTransactionCommit(onDeepSyncStateChanged)
            }
        }

    override suspend fun findCachedRatingKeys(
        serverId: String,
        sectionKey: String,
    ): Either<MiruError.PersistenceError, Set<String>> =
        readDatabase.exposedReadQuery("library_find_cached_rating_keys") {
            MediaItemsCacheTable
                .select(MediaItemsCacheTable.ratingKey)
                .where {
                    (MediaItemsCacheTable.serverId eq serverId) and (MediaItemsCacheTable.sectionKey eq sectionKey)
                }.mapTo(linkedSetOf()) { it[MediaItemsCacheTable.ratingKey] }
        }

    override suspend fun findExistingRatingKeys(
        serverId: String,
        sectionKey: String,
        ratingKeys: Set<String>,
    ): Either<MiruError.PersistenceError, Set<String>> {
        if (ratingKeys.isEmpty()) return Either.Right(emptySet())
        return readDatabase.exposedReadQuery("library_find_existing_rating_keys") {
            val existing = linkedSetOf<String>()
            ratingKeys.chunked(LIBRARY_QUERY_BATCH_SIZE).forEach { chunk ->
                MediaItemsCacheTable
                    .select(MediaItemsCacheTable.ratingKey)
                    .where {
                        (MediaItemsCacheTable.serverId eq serverId) and
                            (MediaItemsCacheTable.sectionKey eq sectionKey) and
                            (MediaItemsCacheTable.ratingKey inList chunk)
                    }.forEach { row ->
                        existing += row[MediaItemsCacheTable.ratingKey]
                    }
            }
            existing
        }
    }

    override suspend fun lacksGrandparentKeys(serverId: String): Either<MiruError.PersistenceError, Boolean> =
        readDatabase.exposedReadQuery("library_lacks_grandparent_keys") {
            val cachedItems =
                (MediaItemsCacheTable.serverId eq serverId) and
                    (MediaItemsCacheTable.mediaType inList listOf("episode", "track"))
            val anyItem = MediaItemsCacheTable.selectAll().where { cachedItems }.limit(1).any()
            anyItem &&
                MediaItemsCacheTable
                    .selectAll()
                    .where { cachedItems and MediaItemsCacheTable.grandparentRatingKey.isNotNull() }
                    .limit(1)
                    .none()
        }

    override suspend fun lacksEpisodeIndices(serverId: String): Either<MiruError.PersistenceError, Boolean> =
        readDatabase.exposedReadQuery("library_lacks_episode_indices") {
            val cachedEpisodes =
                (MediaItemsCacheTable.serverId eq serverId) and
                    (MediaItemsCacheTable.mediaType.lowerCase() eq "episode") and
                    cachedMediaItemNotExcluded()
            val anyEpisode = MediaItemsCacheTable.selectAll().where { cachedEpisodes }.limit(1).any()
            anyEpisode &&
                MediaItemsCacheTable
                    .selectAll()
                    .where {
                        cachedEpisodes and
                            (MediaItemsCacheTable.parentIndex.isNotNull() or MediaItemsCacheTable.mediaIndex.isNotNull())
                    }.limit(1)
                    .none()
        }

    override suspend fun findUnsnapshottedNonEmptySectionKeys(
        serverId: String,
    ): Either<MiruError.PersistenceError, Set<String>> {
        val normalizedServerId = serverId.trim().takeIf { it.isNotEmpty() } ?: return Either.Right(emptySet())
        return readDatabase.exposedReadQuery("library_find_unsnapshotted_non_empty_sections") {
            val hasItems =
                (LibrarySectionsTable.itemCount greater 0) or
                    (LibrarySectionsTable.childCount greater 0) or
                    (LibrarySectionsTable.leafCount greater 0)
            val noSnapshot =
                notExists(
                    LibrarySnapshotsTable
                        .select(LibrarySnapshotsTable.id)
                        .where {
                            (LibrarySnapshotsTable.serverId eq LibrarySectionsTable.serverId) and
                                (LibrarySnapshotsTable.sectionKey eq LibrarySectionsTable.sectionKey)
                        },
                )
            LibrarySectionsTable
                .select(LibrarySectionsTable.sectionKey)
                .where {
                    (LibrarySectionsTable.serverId eq normalizedServerId) and
                        hasItems and
                        librarySectionNotExcluded() and
                        noSnapshot
                }.mapTo(LinkedHashSet()) { it[LibrarySectionsTable.sectionKey] }
        }
    }

    override suspend fun countItemsNeedingMetadataEnrichment(
        serverId: String?,
    ): Either<MiruError.PersistenceError, Long> =
        readDatabase.exposedReadQuery("library_count_items_needing_metadata_enrichment") {
            val normalizedServerId = serverId?.trim()?.takeIf { it.isNotEmpty() }
            val base =
                if (normalizedServerId != null) {
                    (MediaItemsCacheTable.serverId eq normalizedServerId) and MediaItemsCacheTable.metadataSyncedAtMs.isNull()
                } else {
                    MediaItemsCacheTable.metadataSyncedAtMs.isNull()
                }
            MediaItemsCacheTable.selectAll().where { base and cachedMediaItemNotExcluded() }.count()
        }

    override suspend fun findServerIdsNeedingMetadataEnrichment(): Either<MiruError.PersistenceError, Set<String>> =
        readDatabase.exposedReadQuery("library_find_servers_needing_metadata_enrichment") {
            MediaItemsCacheTable
                .select(MediaItemsCacheTable.serverId)
                .withDistinct()
                .where { MediaItemsCacheTable.metadataSyncedAtMs.isNull() and cachedMediaItemNotExcluded() }
                .mapTo(LinkedHashSet()) { it[MediaItemsCacheTable.serverId] }
        }

    override suspend fun findSectionKeysNeedingMetadataEnrichment(
        serverId: String,
    ): Either<MiruError.PersistenceError, Set<String>> {
        val normalizedServerId = serverId.trim().takeIf { it.isNotEmpty() } ?: return Either.Right(emptySet())
        return readDatabase.exposedReadQuery("library_find_sections_needing_metadata_enrichment") {
            MediaItemsCacheTable
                .select(MediaItemsCacheTable.sectionKey)
                .withDistinct()
                .where {
                    (MediaItemsCacheTable.serverId eq normalizedServerId) and
                        MediaItemsCacheTable.metadataSyncedAtMs.isNull() and
                        cachedMediaItemNotExcluded()
                }.mapTo(LinkedHashSet()) { it[MediaItemsCacheTable.sectionKey] }
        }
    }

    override suspend fun countCachedItemsByServer(serverId: String): Either<MiruError.PersistenceError, Long> {
        val normalizedServerId = serverId.trim()
        if (normalizedServerId.isEmpty()) return Either.Right(0L)
        return readDatabase.exposedReadQuery("library_count_cached_items_by_server") {
            MediaItemsCacheTable
                .select(MediaItemsCacheTable.ratingKey)
                .where { MediaItemsCacheTable.serverId eq normalizedServerId }
                .count()
        }
    }

    private fun encodeNullableStringList(values: List<String>): String? {
        val cleaned = values.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        return if (cleaned.isEmpty()) null else MiruJson.encodeToString(cleaned)
    }
}
