package app.hononeko.miru.persistence.exposed

import app.hononeko.miru.domain.MediaProviderGuid
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.port.CoreWriteOperation
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.DatabaseTelemetryRegistry
import app.hononeko.miru.persistence.PreparedQuery
import app.hononeko.miru.persistence.SqlDialectOps
import app.hononeko.miru.persistence.buildSql
import app.hononeko.miru.persistence.exposedQuery
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.port.runAfterTransactionCommit
import app.hononeko.miru.persistence.model.BundleHygieneSummaryRecord
import app.hononeko.miru.persistence.model.BundleStorageRoiQueryResult
import app.hononeko.miru.persistence.model.BundledLibrarySummaryRecord
import app.hononeko.miru.persistence.model.BundledRecentMediaItemRecord
import app.hononeko.miru.persistence.model.BundledStaleMediaReportRecord
import app.hononeko.miru.persistence.model.CanonicalMediaGuidMatchRecord
import app.hononeko.miru.persistence.model.GrandparentItemRecord
import app.hononeko.miru.persistence.model.LibraryBundleOverlapPairRecord
import app.hononeko.miru.persistence.model.LibraryGrowthDayRecord
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.LibrarySnapshotRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaItemEnrichedMetadataRecord
import app.hononeko.miru.persistence.model.MediaItemHistoryHydrationRecord
import app.hononeko.miru.persistence.model.MediaItemTechRecord
import app.hononeko.miru.persistence.model.MovieTargetLookup
import app.hononeko.miru.persistence.model.ResolvedLibraryAccess
import app.hononeko.miru.persistence.model.ResolvedMediaTarget
import app.hononeko.miru.persistence.model.SectionStaleSummaryRecord
import app.hononeko.miru.persistence.model.ShowTargetLookup
import app.hononeko.miru.persistence.model.StaleMediaItemRecord
import app.hononeko.miru.persistence.model.StaleMediaReportRecord
import app.hononeko.miru.persistence.model.StaleMediaSort
import app.hononeko.miru.persistence.model.StorageRoiBucketRecord
import app.hononeko.miru.persistence.model.TrackTargetLookup
import app.hononeko.miru.persistence.model.UserLibraryAccessRecord
import app.hononeko.miru.persistence.table.ActiveSessionsTable
import app.hononeko.miru.persistence.table.HistoryMediaDimTable
import app.hononeko.miru.persistence.table.LibrarySectionsTable
import app.hononeko.miru.persistence.table.LibrarySnapshotsTable
import app.hononeko.miru.persistence.table.MediaItemsCacheTable
import app.hononeko.miru.persistence.table.PlaybackHistoryTable
import app.hononeko.miru.persistence.table.ServerExcludedLibrariesTable
import app.hononeko.miru.persistence.table.UserLibraryAccessTable
import app.hononeko.miru.persistence.table.UsersTable
import arrow.core.Either
import org.jetbrains.exposed.v1.core.IColumnType
import org.jetbrains.exposed.v1.core.IntegerColumnType
import org.jetbrains.exposed.v1.core.LongColumnType
import org.jetbrains.exposed.v1.core.Op
import org.jetbrains.exposed.v1.core.SortOrder
import org.jetbrains.exposed.v1.core.TextColumnType
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.greaterEq
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.isNotNull
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.lowerCase
import org.jetbrains.exposed.v1.core.notExists
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.batchUpsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.upsert
import java.sql.Connection
import java.sql.ResultSet
import app.hononeko.miru.persistence.repository.LibraryRepository

@Suppress("TooManyFunctions")
class ExposedLibraryRepository(
    private val database: Database,
    private val readDatabase: Database = database,
    private val isCacheActive: () -> Boolean = { false },
) : LibraryRepository {
    constructor(
        handle: DatabaseHandle,
        isCacheActive: () -> Boolean = { false },
    ) : this(
        database = handle.database,
        readDatabase = handle.readDatabase,
        isCacheActive = isCacheActive,
    )

    private data class DeepSyncSnapshot(
        val deepSyncedServers: Set<String>,
        val allKnownDeepSynced: Boolean,
    )

    private val deepSyncLock = Any()
    private val deepSyncGeneration = java.util.concurrent.atomic.AtomicLong(0L)

    @Volatile
    private var deepSyncSnapshot: DeepSyncSnapshot? = null

    fun invalidateDeepSyncCache() {
        synchronized(deepSyncLock) {
            deepSyncGeneration.incrementAndGet()
            deepSyncSnapshot = null
        }
    }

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
                runAfterTransactionCommit(::invalidateDeepSyncCache)
            }

    private fun sectionNotExcluded(): Op<Boolean> =
        notExists(
            ServerExcludedLibrariesTable
                .select(ServerExcludedLibrariesTable.sectionKey)
                .where {
                    (ServerExcludedLibrariesTable.serverId eq LibrarySectionsTable.serverId) and
                        (ServerExcludedLibrariesTable.sectionKey eq LibrarySectionsTable.sectionKey)
                },
        )

    private fun cachedItemNotExcluded(): Op<Boolean> =
        notExists(
            ServerExcludedLibrariesTable
                .select(ServerExcludedLibrariesTable.sectionKey)
                .where {
                    (ServerExcludedLibrariesTable.serverId eq MediaItemsCacheTable.serverId) and
                        (ServerExcludedLibrariesTable.sectionKey eq MediaItemsCacheTable.sectionKey)
                },
        )

    override suspend fun findAllSections(): Either<MiruError.PersistenceError, List<LibrarySectionRecord>> =
        readDatabase.exposedReadQuery("library_find_all_sections") {
            LibrarySectionsTable
                .selectAll()
                .where { sectionNotExcluded() }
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
                        sectionNotExcluded()
                }.singleOrNull()
                ?.toLibrarySectionRecord()
        }

    override suspend fun findSectionsByKey(sectionKey: String): Either<MiruError.PersistenceError, List<LibrarySectionRecord>> =
        readDatabase.exposedReadQuery("library_find_sections_by_key") {
            LibrarySectionsTable
                .selectAll()
                .where { (LibrarySectionsTable.sectionKey eq sectionKey) and sectionNotExcluded() }
                .orderBy(LibrarySectionsTable.serverId to SortOrder.ASC)
                .map { it.toLibrarySectionRecord() }
        }

    override suspend fun findSectionsByServer(serverId: String): Either<MiruError.PersistenceError, List<LibrarySectionRecord>> =
        readDatabase.exposedReadQuery("library_find_sections_by_server") {
            LibrarySectionsTable
                .selectAll()
                .where { (LibrarySectionsTable.serverId eq serverId) and sectionNotExcluded() }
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
                runAfterTransactionCommit(::invalidateDeepSyncCache)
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

            val query =
                buildSql(SqlDialectOps.forDatabase(readDatabase)) {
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
                                captured_at_ms / $MILLIS_PER_DAY AS epoch_day,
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

            exec(query.sql, args = query.toExposedArgs(), explicitStatementType = StatementType.SELECT) { rs ->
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
            }.orEmpty()
        }

    override suspend fun upsertMediaItems(items: List<MediaItemCacheRecord>): Either<MiruError.PersistenceError, Int> {
        if (items.isEmpty()) return Either.Right(0)
        return database.exposedQuery("library_upsert_media_items") {
            val (enriched, unenriched) = items.partition { it.metadataSyncedAtMs != null }
            upsertMediaItemBatch(enriched, preserveExistingMetadataOnConflict = false)
            upsertMediaItemBatch(unenriched, preserveExistingMetadataOnConflict = true)
            val jdbc = TransactionManager.current().connection.connection as Connection
            val graphStartNanos = System.nanoTime()
            MediaGraphStore.syncFromCacheItems(jdbc, items)
            DatabaseTelemetryRegistry.forDatabase(database)?.recordCoreWrite(
                operation = CoreWriteOperation.MEDIA_GRAPH_UPSERT,
                durationNanos = (System.nanoTime() - graphStartNanos).coerceAtLeast(0L),
            )
            items.size
        }.also {
            runAfterTransactionCommit(::invalidateDeepSyncCache)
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
                    MediaItemsCacheTable.metadataSyncedAtMs,
                    MediaItemsCacheTable.grandparentProviderGuid,
                    MediaItemsCacheTable.grandparentExternalGuidsJson,
                )
            } else {
                null
            }
        deduplicated.chunked(BATCH_SIZE).forEach { chunk ->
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
                this[MediaItemsCacheTable.genresJson] = encodeNullableStringList(item.genres)
                this[MediaItemsCacheTable.directorsJson] = encodeNullableStringList(item.directors)
                this[MediaItemsCacheTable.castJson] = encodeNullableStringList(item.cast)
                this[MediaItemsCacheTable.studio] = item.studio?.trim()?.takeIf { it.isNotEmpty() }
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

    override suspend fun findEnrichedMetadata(
        keys: Set<Pair<String, String>>,
    ): Either<MiruError.PersistenceError, Map<Pair<String, String>, MediaItemEnrichedMetadataRecord>> {
        if (keys.isEmpty()) return Either.Right(emptyMap())
        return readDatabase.exposedReadQuery("library_find_enriched_metadata") {
            val result = LinkedHashMap<Pair<String, String>, MediaItemEnrichedMetadataRecord>()
            val byServer = keys.groupBy({ it.first }, { it.second })
            for ((serverId, ratingKeys) in byServer) {
                ratingKeys.distinct().chunked(BATCH_SIZE).forEach { chunk ->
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
                grandparentKeys.distinct().chunked(BATCH_SIZE).forEach { chunk ->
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
            MediaItemsCacheTable.selectAll().where { base and cachedItemNotExcluded() }.count()
        }

    override suspend fun findServerIdsNeedingMetadataEnrichment(): Either<MiruError.PersistenceError, Set<String>> =
        readDatabase.exposedReadQuery("library_find_servers_needing_metadata_enrichment") {
            MediaItemsCacheTable
                .select(MediaItemsCacheTable.serverId)
                .withDistinct()
                .where { MediaItemsCacheTable.metadataSyncedAtMs.isNull() and cachedItemNotExcluded() }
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
                        cachedItemNotExcluded()
                }.mapTo(LinkedHashSet()) { it[MediaItemsCacheTable.sectionKey] }
        }
    }

    private fun MediaItemEnrichedMetadataRecord.hasAnyEnrichedFields(): Boolean =
        listOf(genres, directors, cast).any { it.isNotEmpty() } || !studio.isNullOrBlank()

    private fun encodeNullableStringList(values: List<String>): String? {
        val cleaned = values.map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        return if (cleaned.isEmpty()) null else MiruJson.encodeToString(cleaned)
    }

    override suspend fun findGrandparentKeys(
        serverId: String,
        ratingKeys: Set<String>,
    ): Either<MiruError.PersistenceError, Map<String, String>> {
        if (ratingKeys.isEmpty()) return Either.Right(emptyMap())
        return readDatabase.exposedReadQuery("library_find_grandparent_keys") {
            ratingKeys
                .chunked(BATCH_SIZE)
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
                    cachedItemNotExcluded()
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
                    cachedItemNotExcluded()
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
            val sectionList = sections.toList()
            val candidates = ArrayList<MediaItemCacheRecord>(sectionList.size * safeLimit)
            for (chunk in sectionList.chunked(RECENT_UNION_CHUNK_SIZE)) {
                val args = ArrayList<Pair<IColumnType<*>, Any?>>(chunk.size * 3)
                val branches =
                    chunk.mapIndexed { idx, (serverId, sectionKey) ->
                        args += TextColumnType() to serverId
                        args += TextColumnType() to sectionKey
                        args += IntegerColumnType() to safeLimit
                        """
                        SELECT * FROM (
                            SELECT
                                $FULL_MEDIA_ITEM_CACHE_COLUMNS
                            FROM media_items_cache m
                            WHERE m.server_id = ? AND m.section_key = ?
                            ORDER BY m.added_at_ms DESC, m.rating_key ASC
                            LIMIT ?
                        ) AS s$idx
                        """.trimIndent()
                    }
                val sql =
                    """
                    SELECT * FROM (
                        ${branches.joinToString("\nUNION ALL\n")}
                    ) AS merged
                    ORDER BY added_at_ms DESC, server_id ASC, rating_key ASC
                    LIMIT ?
                    """.trimIndent()
                args += IntegerColumnType() to safeLimit
                exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
                    while (rs.next()) {
                        candidates += rs.toFullMediaItemCacheRecord()
                    }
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

    override suspend fun summarizeStaleMediaBySection(
        serverId: String?,
        unwatchedCutoffMs: Long?,
        neverPlayedOnly: Boolean,
    ): Either<MiruError.PersistenceError, List<SectionStaleSummaryRecord>> =
        readDatabase.exposedReadQuery("library_summarize_stale_by_section") {
            val normalizedServerId = serverId?.trim()?.takeIf { it.isNotEmpty() }
            val query =
                buildSql(SqlDialectOps.forDatabase(readDatabase)) {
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
            exec(query.sql, args = query.toExposedArgs(), explicitStatementType = StatementType.SELECT) { rs ->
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
            }.orEmpty()
        }

    override suspend fun summarizeStorageRoi(
        serverId: String?,
        sectionKey: String?,
        fromMs: Long?,
    ): Either<MiruError.PersistenceError, List<StorageRoiBucketRecord>> =
        readDatabase.exposedReadQuery("library_summarize_storage_roi") {
            val query = buildStorageRoiQuery(serverId, sectionKey, fromMs)
            exec(query.sql, args = query.toExposedArgs(), explicitStatementType = StatementType.SELECT) { rs ->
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
            }.orEmpty()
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
            val safeLimit = limit.coerceAtLeast(0)
            val safeOffset = offset.coerceAtLeast(0)
            val (stalePredicate, filterArgs) = buildStalePredicate(serverId, sectionKey, unwatchedCutoffMs, neverPlayedOnly)
            val orderByClause = staleSortOrderByClause(sort)
            // The totals are window functions over every stale item, so the plays of the server are aggregated once for
            // both the totals and the page. COUNT(*) rather than COUNT(id) keeps that aggregation within its index.
            val sql =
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
                    WHERE server_id = ?
                    GROUP BY rating_key
                ) p ON p.rating_key = m.rating_key
                WHERE m.server_id = ? AND m.section_key = ? AND $stalePredicate
                $orderByClause
                LIMIT ? OFFSET ?
                """.trimIndent()

            // Every row carries the totals, so a summary without items still reads one row
            val args = filterArgs + (IntegerColumnType() to maxOf(safeLimit, 1)) + (IntegerColumnType() to safeOffset)
            val emptyReport =
                StaleMediaReportRecord(items = emptyList(), totalStaleCount = 0, totalReclaimableBytes = 0L, neverPlayedCount = 0)
            val pagedReport =
                exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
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
                } ?: emptyReport

            // If an out-of-range offset returned no rows, read the summary totals from offset 0
            if (safeOffset > 0 && pagedReport.items.isEmpty() && pagedReport.totalStaleCount == 0) {
                val summaryArgs = filterArgs + (IntegerColumnType() to 1) + (IntegerColumnType() to 0)
                exec(sql, args = summaryArgs, explicitStatementType = StatementType.SELECT) { rs ->
                    if (rs.next()) {
                        emptyReport.copy(
                            totalStaleCount = rs.getInt("total_stale_count"),
                            totalReclaimableBytes = rs.getLong("total_reclaimable_bytes"),
                            neverPlayedCount = rs.getInt("never_played_count"),
                        )
                    } else {
                        emptyReport
                    }
                } ?: emptyReport
            } else {
                pagedReport
            }
        }

    private fun buildStalePredicate(
        serverId: String,
        sectionKey: String,
        unwatchedCutoffMs: Long?,
        neverPlayedOnly: Boolean,
    ): Pair<String, List<Pair<IColumnType<*>, Any?>>> {
        val baseArgs =
            mutableListOf<Pair<IColumnType<*>, Any?>>(
                TextColumnType() to serverId,
                TextColumnType() to serverId,
                TextColumnType() to sectionKey,
            )
        val predicate =
            when {
                neverPlayedOnly -> "(p.play_count IS NULL OR p.play_count = 0 OR p.last_played_at_ms IS NULL)"
                unwatchedCutoffMs != null -> {
                    baseArgs += LongColumnType() to unwatchedCutoffMs
                    "(p.last_played_at_ms IS NULL OR p.last_played_at_ms <= ?)"
                }
                else -> "(p.last_played_at_ms IS NULL)"
            }
        return predicate to baseArgs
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
                    val jdbc = TransactionManager.current().connection.connection as Connection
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
            toDelete.chunked(BATCH_SIZE).forEach { chunk ->
                deletedCount +=
                    MediaItemsCacheTable.deleteWhere {
                        (MediaItemsCacheTable.serverId eq serverId) and
                            (MediaItemsCacheTable.sectionKey eq sectionKey) and
                            (MediaItemsCacheTable.ratingKey inList chunk)
                    }
            }
            val jdbc = TransactionManager.current().connection.connection as Connection
            MediaGraphStore.markPrunedKeysOffline(
                conn = jdbc,
                serverId = serverId,
                deletedRatingKeys = toDelete,
                deletedGrandparentKeys = toDeleteRows.mapNotNull { it.second },
            )
            deletedCount
        }.also { result ->
            if (result.fold(ifLeft = { true }, ifRight = { it > 0 })) {
                runAfterTransactionCommit(::invalidateDeepSyncCache)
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
            val jdbc = TransactionManager.current().connection.connection as Connection
            MediaGraphStore.markPrunedKeysOffline(
                conn = jdbc,
                serverId = serverId,
                deletedRatingKeys = staleRows.map { it.first },
                deletedGrandparentKeys = staleRows.mapNotNull { it.second },
            )
            deletedCount
        }.also { result ->
            if (result.fold(ifLeft = { true }, ifRight = { it > 0 })) {
                runAfterTransactionCommit(::invalidateDeepSyncCache)
            }
        }

    override suspend fun replaceUserLibraryAccess(
        serverId: String,
        records: List<UserLibraryAccessRecord>,
    ): Either<MiruError.PersistenceError, Unit> =
        database.exposedQuery("library_replace_user_access") {
            UserLibraryAccessTable.deleteWhere { UserLibraryAccessTable.serverId eq serverId }

            val deduplicated = linkedMapOf<String, UserLibraryAccessRecord>()
            for (record in records) {
                val externalId = record.externalUserId.trim()
                if (externalId.isEmpty()) continue
                val existing = deduplicated[externalId]
                deduplicated[externalId] =
                    if (existing == null) {
                        record.copy(
                            serverId = serverId,
                            externalUserId = externalId,
                            sectionKeys =
                                if (record.allLibraries) {
                                    emptySet()
                                } else {
                                    record.sectionKeys.map { it.trim() }.filter { it.isNotEmpty() }.toSet()
                                },
                        )
                    } else {
                        val combinedAll = existing.allLibraries || record.allLibraries
                        val combinedKeys =
                            if (combinedAll) {
                                emptySet()
                            } else {
                                existing.sectionKeys + record.sectionKeys.map { it.trim() }.filter { it.isNotEmpty() }
                            }
                        existing.copy(
                            allLibraries = combinedAll,
                            sectionKeys = combinedKeys,
                            updatedAtMs = maxOf(existing.updatedAtMs, record.updatedAtMs),
                        )
                    }
            }

            for (record in deduplicated.values) {
                val encodedKeys =
                    if (record.allLibraries) {
                        "[]"
                    } else {
                        MiruJson.encodeToString(record.sectionKeys.sorted())
                    }
                UserLibraryAccessTable.insert {
                    it[UserLibraryAccessTable.serverId] = serverId
                    it[externalUserId] = record.externalUserId
                    it[allLibraries] = record.allLibraries
                    it[sectionKeysJson] = encodedKeys
                    it[updatedAtMs] = record.updatedAtMs
                }
            }
        }

    override suspend fun findUserLibraryAccessByServer(
        serverId: String,
    ): Either<MiruError.PersistenceError, List<UserLibraryAccessRecord>> =
        readDatabase.exposedReadQuery("library_find_user_access_by_server") {
            UserLibraryAccessTable
                .selectAll()
                .where { UserLibraryAccessTable.serverId eq serverId }
                .orderBy(UserLibraryAccessTable.externalUserId to SortOrder.ASC)
                .map { it.toUserLibraryAccessRecord() }
        }

    override suspend fun findAccessibleLibrariesForMediaUsers(
        mediaUserIds: Set<String>,
    ): Either<MiruError.PersistenceError, ResolvedLibraryAccess> {
        if (mediaUserIds.isEmpty()) {
            return Either.Right(ResolvedLibraryAccess.EMPTY)
        }
        return readDatabase.exposedReadQuery("library_find_accessible_for_users") {
            val userRows =
                UsersTable
                    .select(
                        UsersTable.id,
                        UsersTable.serverId,
                        UsersTable.externalUserId,
                        UsersTable.isAdmin,
                    ).where { (UsersTable.id inList mediaUserIds) and UsersTable.deactivatedAtMs.isNull() }
                    .toList()

            if (userRows.isEmpty()) {
                return@exposedReadQuery ResolvedLibraryAccess.EMPTY
            }

            val allLibrariesServerIds = linkedSetOf<String>()
            val pendingUserPairs = linkedSetOf<Pair<String, String>>()
            for (row in userRows) {
                val serverId = row[UsersTable.serverId]
                if (row[UsersTable.isAdmin]) {
                    allLibrariesServerIds += serverId
                } else {
                    pendingUserPairs += serverId to row[UsersTable.externalUserId]
                }
            }

            val filteredPending = pendingUserPairs.filter { (serverId, _) -> serverId !in allLibrariesServerIds }
            if (filteredPending.isEmpty()) {
                return@exposedReadQuery ResolvedLibraryAccess(
                    allLibrariesServerIds = allLibrariesServerIds,
                    allowedSections = emptySet(),
                )
            }

            val pendingByServer = filteredPending.groupBy({ it.first }, { it.second })
            val allowedSections = linkedSetOf<Pair<String, String>>()

            val accessRows =
                UserLibraryAccessTable
                    .selectAll()
                    .where { UserLibraryAccessTable.serverId inList pendingByServer.keys }
                    .map { it.toUserLibraryAccessRecord() }

            for (record in accessRows) {
                val targetExternalIds = pendingByServer[record.serverId].orEmpty()
                if (record.externalUserId !in targetExternalIds) continue

                if (record.allLibraries) {
                    allLibrariesServerIds += record.serverId
                } else {
                    for (sectionKey in record.sectionKeys) {
                        allowedSections += record.serverId to sectionKey
                    }
                }
            }

            ResolvedLibraryAccess(
                allLibrariesServerIds = allLibrariesServerIds,
                allowedSections = allowedSections,
            )
        }
    }

    override suspend fun findSectionKeysByRatingKey(
        ratingKey: String,
    ): Either<MiruError.PersistenceError, Set<Pair<String, String>>> {
        val trimmedKey = ratingKey.trim()
        if (trimmedKey.isEmpty()) {
            return Either.Right(emptySet())
        }
        return readDatabase.exposedReadQuery("library_find_sections_by_rating_key") {
            val livePairs = linkedSetOf<Pair<String, String>>()
            val liveServerIds = linkedSetOf<String>()

            MediaItemsCacheTable
                .select(MediaItemsCacheTable.serverId, MediaItemsCacheTable.sectionKey)
                .where { MediaItemsCacheTable.ratingKey eq trimmedKey }
                .forEach { row ->
                    val serverId = row[MediaItemsCacheTable.serverId].trim()
                    val sectionKey = row[MediaItemsCacheTable.sectionKey].trim()
                    if (serverId.isNotEmpty() && sectionKey.isNotEmpty()) {
                        livePairs += serverId to sectionKey
                        liveServerIds += serverId
                    }
                }

            MediaItemsCacheTable
                .select(MediaItemsCacheTable.serverId, MediaItemsCacheTable.sectionKey)
                .where { MediaItemsCacheTable.grandparentRatingKey eq trimmedKey }
                .forEach { row ->
                    val serverId = row[MediaItemsCacheTable.serverId].trim()
                    val sectionKey = row[MediaItemsCacheTable.sectionKey].trim()
                    if (serverId.isNotEmpty() && sectionKey.isNotEmpty()) {
                        livePairs += serverId to sectionKey
                        liveServerIds += serverId
                    }
                }

            val result = linkedSetOf<Pair<String, String>>()
            result.addAll(livePairs)

            // Only consult active sessions and playback history for servers that have no authoritative
            // live media_items_cache row for this ratingKey, so moving/recycling keys into a restricted
            // library section cannot inherit stale shared-section authorization from history.
            ActiveSessionsTable
                .select(ActiveSessionsTable.serverId, ActiveSessionsTable.librarySectionKey)
                .where { ActiveSessionsTable.ratingKey eq trimmedKey }
                .forEach { row ->
                    val serverId = row[ActiveSessionsTable.serverId].trim()
                    val sectionKey = row[ActiveSessionsTable.librarySectionKey]?.trim().orEmpty()
                    if (serverId.isNotEmpty() && sectionKey.isNotEmpty() && serverId !in liveServerIds) {
                        result += serverId to sectionKey
                    }
                }

            (HistoryMediaDimTable innerJoin PlaybackHistoryTable)
                .select(HistoryMediaDimTable.serverId, HistoryMediaDimTable.librarySectionKey)
                .withDistinct()
                .where { HistoryMediaDimTable.ratingKey eq trimmedKey }
                .forEach { row ->
                    val serverId = row[HistoryMediaDimTable.serverId].trim()
                    val sectionKey = row[HistoryMediaDimTable.librarySectionKey]?.trim().orEmpty()
                    if (serverId.isNotEmpty() && sectionKey.isNotEmpty() && serverId !in liveServerIds) {
                        result += serverId to sectionKey
                    }
                }

            result
        }
    }

    override suspend fun findSectionKeyForRatingKey(
        serverId: String,
        ratingKey: String,
    ): Either<MiruError.PersistenceError, String?> {
        val trimmedServerId = serverId.trim()
        val trimmedKey = ratingKey.trim()
        if (trimmedServerId.isEmpty() || trimmedKey.isEmpty()) {
            return Either.Right(null)
        }
        return readDatabase.exposedReadQuery("library_find_section_key_for_rating_key") {
            val direct =
                MediaItemsCacheTable
                    .select(MediaItemsCacheTable.sectionKey)
                    .where {
                        (MediaItemsCacheTable.serverId eq trimmedServerId) and
                            (MediaItemsCacheTable.ratingKey eq trimmedKey)
                    }.limit(1)
                    .firstOrNull()
                    ?.get(MediaItemsCacheTable.sectionKey)
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
            if (direct != null) {
                direct
            } else {
                MediaItemsCacheTable
                    .select(MediaItemsCacheTable.sectionKey)
                    .where {
                        (MediaItemsCacheTable.serverId eq trimmedServerId) and
                            (MediaItemsCacheTable.grandparentRatingKey eq trimmedKey)
                    }.limit(1)
                    .firstOrNull()
                    ?.get(MediaItemsCacheTable.sectionKey)
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
            }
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
            ratingKeys.chunked(BATCH_SIZE).forEach { chunk ->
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

    override suspend fun summarizeCachedSectionMedia(
        serverId: String,
        sectionKey: String,
    ): Either<MiruError.PersistenceError, Pair<Long, Long>> =
        readDatabase.exposedReadQuery("library_summarize_cached_section_media") {
            val sql =
                """
                SELECT
                    COALESCE(SUM(CASE WHEN file_size_bytes > 0 THEN file_size_bytes ELSE 0 END), 0) AS total_size_bytes,
                    COALESCE(SUM(CASE WHEN duration_ms > 0 THEN duration_ms ELSE 0 END), 0) AS total_duration_ms
                FROM media_items_cache
                WHERE server_id = ? AND section_key = ?
                """.trimIndent()
            val args =
                listOf<Pair<IColumnType<*>, Any?>>(
                    TextColumnType() to serverId,
                    TextColumnType() to sectionKey,
                )
            exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
                if (rs.next()) {
                    rs.getLong("total_size_bytes") to rs.getLong("total_duration_ms")
                } else {
                    0L to 0L
                }
            } ?: (0L to 0L)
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

    override suspend fun compactSnapshots(olderThanMs: Long): Either<MiruError.PersistenceError, Int> {
        if (olderThanMs <= Long.MIN_VALUE + MILLIS_PER_DAY) return Either.Right(0)
        val alignedCutoffMs = Math.floorDiv(olderThanMs, MILLIS_PER_DAY) * MILLIS_PER_DAY
        return database.exposedQuery("library_compact_snapshots") {
            val utcDayExpr =
                "((captured_at_ms - (((captured_at_ms % $MILLIS_PER_DAY) + $MILLIS_PER_DAY) % $MILLIS_PER_DAY))" +
                    " / $MILLIS_PER_DAY)"
            val selectSql =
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
                    WHERE captured_at_ms < ?
                ) ranked
                WHERE row_num > 1
                """.trimIndent()
            val idsToDelete =
                exec(
                    selectSql,
                    args = listOf(LongColumnType() to alignedCutoffMs),
                    explicitStatementType = StatementType.SELECT,
                ) { rs ->
                    val ids = mutableListOf<String>()
                    while (rs.next()) {
                        ids += rs.getString("id")
                    }
                    ids
                }.orEmpty()
            if (idsToDelete.isEmpty()) return@exposedQuery 0

            var deleted = 0
            idsToDelete.chunked(BATCH_SIZE).forEach { chunk ->
                deleted += LibrarySnapshotsTable.deleteWhere { LibrarySnapshotsTable.id inList chunk }
            }
            deleted
        }.also { result ->
            if (result.fold(ifLeft = { true }, ifRight = { it > 0 })) {
                runAfterTransactionCommit(::invalidateDeepSyncCache)
            }
        }
    }

    private val bundleQueries = ExposedLibraryBundleQueries(readDatabase)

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

    override suspend fun findGrandparentKeysForItems(
        keys: Set<Pair<String, String>>,
    ): Either<MiruError.PersistenceError, Map<Pair<String, String>, String>> {
        if (keys.isEmpty()) return Either.Right(emptyMap())
        return readDatabase.exposedReadQuery("library_find_grandparent_keys_for_items") {
            val result = LinkedHashMap<Pair<String, String>, String>(keys.size)
            val byServer = keys.groupBy({ it.first }, { it.second })
            for ((serverId, ratingKeys) in byServer) {
                for (chunk in ratingKeys.distinct().chunked(BATCH_SIZE)) {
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
            for (chunk in normalizedKeys.chunked(BATCH_SIZE)) {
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
            for (chunk in normalizedKeys.chunked(BATCH_SIZE)) {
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
                        val rows = ArrayList<MediaItemHistoryHydrationRecord>(minOf(effectiveChunkSize, BATCH_SIZE))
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

    private companion object {
        const val BATCH_SIZE = 500
        const val RECENT_UNION_CHUNK_SIZE = 50
        const val MILLIS_PER_DAY = 86_400_000L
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
