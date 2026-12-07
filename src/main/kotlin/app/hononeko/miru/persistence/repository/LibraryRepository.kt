package app.hononeko.miru.persistence.repository

import app.hononeko.miru.MiruJson
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.exposedQuery
import app.hononeko.miru.persistence.exposedReadQuery
import app.hononeko.miru.persistence.runAfterTransactionCommit
import app.hononeko.miru.persistence.model.GrandparentItemRecord
import app.hononeko.miru.persistence.model.LibraryGrowthDayRecord
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.LibrarySnapshotRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaItemEnrichedMetadataRecord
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
import app.hononeko.miru.persistence.table.UserLibraryAccessTable
import app.hononeko.miru.persistence.table.UsersTable
import arrow.core.Either
import kotlinx.serialization.encodeToString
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
import org.jetbrains.exposed.v1.core.lessEq
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.core.statements.StatementType
import org.jetbrains.exposed.v1.jdbc.Database
import org.jetbrains.exposed.v1.jdbc.JdbcTransaction
import org.jetbrains.exposed.v1.jdbc.batchUpsert
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.select
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.upsert
import java.sql.ResultSet

@Suppress("TooManyFunctions")
interface LibraryRepository {
    suspend fun upsertSection(section: LibrarySectionRecord): Either<MiruError.PersistenceError, Unit>

    suspend fun findAllSections(): Either<MiruError.PersistenceError, List<LibrarySectionRecord>>

    suspend fun findSection(
        serverId: String,
        sectionKey: String,
    ): Either<MiruError.PersistenceError, LibrarySectionRecord?>

    suspend fun findSectionsByKey(sectionKey: String): Either<MiruError.PersistenceError, List<LibrarySectionRecord>>

    suspend fun findSectionsByServer(serverId: String): Either<MiruError.PersistenceError, List<LibrarySectionRecord>>

    suspend fun insertSnapshot(snapshot: LibrarySnapshotRecord): Either<MiruError.PersistenceError, Unit>

    suspend fun findSnapshots(
        serverId: String,
        sectionKey: String,
        limit: Int = 100,
        fromMs: Long? = null,
        toMs: Long? = null,
    ): Either<MiruError.PersistenceError, List<LibrarySnapshotRecord>>

    /**
     * The most recent [limit] UTC days on which items (movies, episodes or tracks) were added or removed, newest first.
     * Counts are the changes between consecutive snapshots, so the first snapshot is a baseline and days without a
     * change are left out.
     */
    suspend fun findDailyGrowth(
        serverId: String,
        sectionKey: String,
        limit: Int,
        fromMs: Long? = null,
        toMs: Long? = null,
    ): Either<MiruError.PersistenceError, List<LibraryGrowthDayRecord>> = Either.Right(emptyList())

    suspend fun upsertMediaItems(items: List<MediaItemCacheRecord>): Either<MiruError.PersistenceError, Int>

    /** The shows of episodes and artists of tracks with the [ratingKeys], by the rating key of the episode or track. */
    suspend fun findGrandparentKeys(
        serverId: String,
        ratingKeys: Set<String>,
    ): Either<MiruError.PersistenceError, Map<String, String>> = Either.Right(emptyMap())

    /** Every show and artist that has cached items. */
    suspend fun findGrandparents(
        serverId: String,
    ): Either<MiruError.PersistenceError, List<GrandparentItemRecord>> = Either.Right(emptyList())

    /**
     * The cached show/artist entries for [grandparentRatingKey], plus any sibling entries on [serverId] sharing the
     * same grandparent title (for ambiguity checks). Returns an empty list when [grandparentRatingKey] is not a
     * grandparent (e.g., a movie), avoiding a full scan of `media_items_cache`.
     */
    suspend fun findGrandparentsForRatingKey(
        serverId: String,
        grandparentRatingKey: String,
    ): Either<MiruError.PersistenceError, List<GrandparentItemRecord>> = Either.Right(emptyList())

    /** Whether episodes or tracks are cached, but none of them with its show or artist. */
    suspend fun lacksGrandparentKeys(serverId: String): Either<MiruError.PersistenceError, Boolean> = Either.Right(false)

    suspend fun findRecentlyAdded(
        serverId: String,
        sectionKey: String? = null,
        limit: Int = 25,
    ): Either<MiruError.PersistenceError, List<MediaItemCacheRecord>>

    suspend fun findRecentlyAddedAcrossSections(
        sections: Set<Pair<String, String>>,
        limit: Int = 25,
    ): Either<MiruError.PersistenceError, List<MediaItemCacheRecord>> = Either.Right(emptyList())

    suspend fun findStaleMedia(
        serverId: String,
        sectionKey: String,
        unwatchedCutoffMs: Long?,
        neverPlayedOnly: Boolean = false,
        sort: StaleMediaSort = StaleMediaSort.SIZE_DESC,
        limit: Int = 100,
        offset: Int = 0,
    ): Either<MiruError.PersistenceError, StaleMediaReportRecord> =
        Either.Right(
            StaleMediaReportRecord(
                items = emptyList(),
                totalStaleCount = 0,
                totalReclaimableBytes = 0L,
                neverPlayedCount = 0,
            ),
        )

    suspend fun summarizeStaleMediaBySection(
        serverId: String? = null,
        unwatchedCutoffMs: Long?,
        neverPlayedOnly: Boolean = false,
    ): Either<MiruError.PersistenceError, List<SectionStaleSummaryRecord>> = Either.Right(emptyList())

    suspend fun summarizeStorageRoi(
        serverId: String? = null,
        sectionKey: String? = null,
        fromMs: Long? = null,
    ): Either<MiruError.PersistenceError, List<StorageRoiBucketRecord>> = Either.Right(emptyList())

    suspend fun deleteItemsNotIn(
        serverId: String,
        sectionKey: String,
        activeRatingKeys: Set<String>,
    ): Either<MiruError.PersistenceError, Int>

    suspend fun replaceUserLibraryAccess(
        serverId: String,
        records: List<UserLibraryAccessRecord>,
    ): Either<MiruError.PersistenceError, Unit>

    suspend fun findUserLibraryAccessByServer(
        serverId: String,
    ): Either<MiruError.PersistenceError, List<UserLibraryAccessRecord>>

    suspend fun findAccessibleLibrariesForMediaUsers(
        mediaUserIds: Set<String>,
    ): Either<MiruError.PersistenceError, ResolvedLibraryAccess>

    suspend fun findSectionKeysByRatingKey(
        ratingKey: String,
    ): Either<MiruError.PersistenceError, Set<Pair<String, String>>> = Either.Right(emptySet())

    /** Cached rating keys already recorded for ([serverId], [sectionKey]), used to detect newly added items. */
    suspend fun findCachedRatingKeys(
        serverId: String,
        sectionKey: String,
    ): Either<MiruError.PersistenceError, Set<String>> = Either.Right(emptySet())

    /** Subset of [ratingKeys] already cached for ([serverId], [sectionKey]), avoiding full section key scans. */
    suspend fun findExistingRatingKeys(
        serverId: String,
        sectionKey: String,
        ratingKeys: Set<String>,
    ): Either<MiruError.PersistenceError, Set<String>> =
        if (ratingKeys.isEmpty()) {
            Either.Right(emptySet())
        } else {
            findCachedRatingKeys(serverId, sectionKey).map { cached -> cached.intersect(ratingKeys) }
        }

    /** Aggregate `(totalSizeBytes, totalDurationMs)` across cached items for ([serverId], [sectionKey]). */
    suspend fun summarizeCachedSectionMedia(
        serverId: String,
        sectionKey: String,
    ): Either<MiruError.PersistenceError, Pair<Long, Long>> = Either.Right(0L to 0L)

    /**
     * Batch availability check against `media_items_cache` for `(serverId, ratingKey)` pairs.
     *
     * Returns a map containing:
     * - `true` when `rating_key` or `grandparent_rating_key` exists in `media_items_cache` for the server (or any
     *   server when `serverId` is `null`),
     * - `false` when the relevant server(s) have completed a deep library sync and the key is absent,
     * - no entry (`null` on lookup) when sync completeness cannot be established, avoiding false positives.
     */
    suspend fun findMediaAvailability(
        keys: Set<Pair<String?, String>>,
    ): Either<MiruError.PersistenceError, Map<Pair<String?, String>, Boolean>> = Either.Right(emptyMap())

    suspend fun resolveLiveShowTargets(
        lookups: Collection<ShowTargetLookup>,
        scopeServerId: String? = null,
    ): Either<MiruError.PersistenceError, Map<ShowTargetLookup, ResolvedMediaTarget>> = Either.Right(emptyMap())

    suspend fun resolveLiveMovieTargets(
        lookups: Collection<MovieTargetLookup>,
        scopeServerId: String? = null,
    ): Either<MiruError.PersistenceError, Map<MovieTargetLookup, ResolvedMediaTarget>> = Either.Right(emptyMap())

    suspend fun resolveLiveTrackTargets(
        lookups: Collection<TrackTargetLookup>,
        scopeServerId: String? = null,
    ): Either<MiruError.PersistenceError, Map<TrackTargetLookup, ResolvedMediaTarget>> = Either.Right(emptyMap())

    /**
     * Compacts snapshots older than the UTC day containing [olderThanMs] down to the latest snapshot per
     * `(server_id, section_key, utc_day)`, returning the number of deleted rows.
     */
    suspend fun compactSnapshots(olderThanMs: Long): Either<MiruError.PersistenceError, Int> = Either.Right(0)

    /**
     * Loads enriched metadata (`genres`, `directors`, `cast`, `studio`) from `media_items_cache`
     * for the requested `(serverId, ratingKey)` pairs.
     */
    suspend fun findEnrichedMetadata(
        keys: Set<Pair<String, String>>,
    ): Either<MiruError.PersistenceError, Map<Pair<String, String>, MediaItemEnrichedMetadataRecord>> = Either.Right(emptyMap())

    /**
     * Counts cached media items whose enriched metadata has not yet been synced (`metadata_synced_at_ms IS NULL`),
     * optionally scoped to a single [serverId].
     */
    suspend fun countItemsNeedingMetadataEnrichment(serverId: String? = null): Either<MiruError.PersistenceError, Long> =
        Either.Right(0L)

    /**
     * Returns distinct `server_id` values that have at least one cached media item with `metadata_synced_at_ms IS NULL`.
     */
    suspend fun findServerIdsNeedingMetadataEnrichment(): Either<MiruError.PersistenceError, Set<String>> = Either.Right(emptySet())
}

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

    override suspend fun findAllSections(): Either<MiruError.PersistenceError, List<LibrarySectionRecord>> =
        readDatabase.exposedReadQuery("library_find_all_sections") {
            LibrarySectionsTable
                .selectAll()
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
                    (LibrarySectionsTable.serverId eq serverId) and (LibrarySectionsTable.sectionKey eq sectionKey)
                }.singleOrNull()
                ?.toLibrarySectionRecord()
        }

    override suspend fun findSectionsByKey(sectionKey: String): Either<MiruError.PersistenceError, List<LibrarySectionRecord>> =
        readDatabase.exposedReadQuery("library_find_sections_by_key") {
            LibrarySectionsTable
                .selectAll()
                .where { LibrarySectionsTable.sectionKey eq sectionKey }
                .orderBy(LibrarySectionsTable.serverId to SortOrder.ASC)
                .map { it.toLibrarySectionRecord() }
        }

    override suspend fun findSectionsByServer(serverId: String): Either<MiruError.PersistenceError, List<LibrarySectionRecord>> =
        readDatabase.exposedReadQuery("library_find_sections_by_server") {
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

            val args =
                mutableListOf<Pair<IColumnType<*>, Any?>>(
                    TextColumnType() to serverId,
                    TextColumnType() to sectionKey,
                )
            // A window still reads the snapshot before it, which its first delta is relative to
            val scanPredicates =
                buildString {
                    toMs?.let {
                        append(" AND captured_at_ms <= ?")
                        args += LongColumnType() to it
                    }
                    fromMs?.let {
                        append(
                            " AND captured_at_ms >= COALESCE((SELECT MAX(captured_at_ms) FROM library_snapshots" +
                                " WHERE server_id = ? AND section_key = ? AND captured_at_ms < ?), ?)",
                        )
                        args += TextColumnType() to serverId
                        args += TextColumnType() to sectionKey
                        args += LongColumnType() to it
                        args += LongColumnType() to it
                    }
                }
            val windowPredicate =
                fromMs
                    ?.let {
                        args += LongColumnType() to it
                        " AND captured_at_ms >= ?"
                    }.orEmpty()
            args += IntegerColumnType() to safeLimit

            val sql =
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
                    WHERE server_id = ? AND section_key = ?$scanPredicates
                ) deltas
                WHERE leaf_delta IS NOT NULL$windowPredicate
                GROUP BY epoch_day
                HAVING SUM(ABS(leaf_delta)) > 0
                ORDER BY epoch_day DESC
                LIMIT ?
                """.trimIndent()

            exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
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

    override suspend fun countItemsNeedingMetadataEnrichment(
        serverId: String?,
    ): Either<MiruError.PersistenceError, Long> =
        readDatabase.exposedReadQuery("library_count_items_needing_metadata_enrichment") {
            val normalizedServerId = serverId?.trim()?.takeIf { it.isNotEmpty() }
            val condition =
                if (normalizedServerId != null) {
                    (MediaItemsCacheTable.serverId eq normalizedServerId) and MediaItemsCacheTable.metadataSyncedAtMs.isNull()
                } else {
                    MediaItemsCacheTable.metadataSyncedAtMs.isNull()
                }
            MediaItemsCacheTable.selectAll().where { condition }.count()
        }

    override suspend fun findServerIdsNeedingMetadataEnrichment(): Either<MiruError.PersistenceError, Set<String>> =
        readDatabase.exposedReadQuery("library_find_servers_needing_metadata_enrichment") {
            MediaItemsCacheTable
                .select(MediaItemsCacheTable.serverId)
                .withDistinct()
                .where { MediaItemsCacheTable.metadataSyncedAtMs.isNull() }
                .mapTo(LinkedHashSet()) { it[MediaItemsCacheTable.serverId] }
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
            val byServer = sections.groupBy({ it.first }, { it.second })
            val condition =
                byServer.entries
                    .map { (sid, keys) ->
                        (MediaItemsCacheTable.serverId eq sid) and (MediaItemsCacheTable.sectionKey inList keys)
                    }.reduce { acc, next -> acc or next }

            MediaItemsCacheTable
                .selectAll()
                .where { condition }
                .orderBy(
                    MediaItemsCacheTable.addedAtMs to SortOrder.DESC,
                    MediaItemsCacheTable.serverId to SortOrder.ASC,
                    MediaItemsCacheTable.ratingKey to SortOrder.ASC,
                ).limit(safeLimit)
                .map { it.toMediaItemCacheRecord() }
        }
    }

    override suspend fun summarizeStaleMediaBySection(
        serverId: String?,
        unwatchedCutoffMs: Long?,
        neverPlayedOnly: Boolean,
    ): Either<MiruError.PersistenceError, List<SectionStaleSummaryRecord>> =
        readDatabase.exposedReadQuery("library_summarize_stale_by_section") {
            val args = mutableListOf<Pair<IColumnType<*>, Any?>>()
            val normalizedServerId = serverId?.trim()?.takeIf { it.isNotEmpty() }
            val historyWhere =
                if (normalizedServerId != null) {
                    args += TextColumnType() to normalizedServerId
                    "WHERE server_id = ?"
                } else {
                    ""
                }
            val mediaServerPredicate =
                if (normalizedServerId != null) {
                    args += TextColumnType() to normalizedServerId
                    "m.server_id = ? AND "
                } else {
                    ""
                }
            val stalePredicate =
                when {
                    neverPlayedOnly -> "(p.play_count IS NULL OR p.play_count = 0 OR p.last_played_at_ms IS NULL)"
                    unwatchedCutoffMs != null -> {
                        args += LongColumnType() to unwatchedCutoffMs
                        "(p.last_played_at_ms IS NULL OR p.last_played_at_ms <= ?)"
                    }
                    else -> "(p.last_played_at_ms IS NULL)"
                }
            val sql =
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
                GROUP BY m.server_id, m.section_key
                ORDER BY reclaimable_bytes DESC, stale_count DESC, m.server_id ASC, m.section_key ASC
                """.trimIndent()
            exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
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
            val (sql, args) = buildStorageRoiQuery(serverId, sectionKey, fromMs)
            exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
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

    private fun buildStorageRoiQuery(
        serverId: String?,
        sectionKey: String?,
        fromMs: Long?,
    ): Pair<String, List<Pair<IColumnType<*>, Any?>>> {
        val args = mutableListOf<Pair<IColumnType<*>, Any?>>()
        val normalizedServerId = serverId?.trim()?.takeIf { it.isNotEmpty() }
        val normalizedSectionKey = sectionKey?.trim()?.takeIf { it.isNotEmpty() }

        val videoTranscodeExpr = "LOWER(COALESCE(NULLIF(TRIM(sp.video_decision), ''), sp.stream_decision, '')) = 'transcode'"
        val downscaledExpr =
            "$videoTranscodeExpr AND (${resolutionRankSql("sp.video_resolution")}) > (${resolutionRankSql("sp.transcode_video_resolution")})"

        val windowFilter = if (fromMs != null) "ph.stopped_at_ms >= ? AND " else ""
        val windowPlayExpr =
            if (fromMs != null) {
                args += LongColumnType() to fromMs
                args += LongColumnType() to fromMs
                args += LongColumnType() to fromMs
                args += LongColumnType() to fromMs
                "SUM(CASE WHEN ph.stopped_at_ms >= ? THEN 1 ELSE 0 END)"
            } else {
                "COUNT(*)"
            }
        val watchDurationExpr =
            "COALESCE(SUM(CASE WHEN ${windowFilter}ph.watched_duration_sec > 0 THEN ph.watched_duration_sec ELSE 0 END), 0)"
        val transcodePlayExpr = "SUM(CASE WHEN ${windowFilter}$videoTranscodeExpr THEN 1 ELSE 0 END)"
        val downscaledPlayExpr = "SUM(CASE WHEN ${windowFilter}$downscaledExpr THEN 1 ELSE 0 END)"

        val historyWhere =
            if (normalizedServerId != null) {
                args += TextColumnType() to normalizedServerId
                "WHERE ph.server_id = ?"
            } else {
                ""
            }
        val mediaPredicates = mutableListOf<String>()
        if (normalizedServerId != null) {
            args += TextColumnType() to normalizedServerId
            mediaPredicates += "m.server_id = ?"
        }
        if (normalizedSectionKey != null) {
            args += TextColumnType() to normalizedSectionKey
            mediaPredicates += "m.section_key = ?"
        }
        val mediaWhere = if (mediaPredicates.isEmpty()) "" else "WHERE ${mediaPredicates.joinToString(" AND ")}"

        val sql =
            """
            SELECT
                m.server_id,
                m.section_key,
                m.video_resolution,
                COUNT(*) AS item_count,
                COALESCE(SUM(CASE WHEN m.file_size_bytes > 0 THEN m.file_size_bytes ELSE 0 END), 0) AS total_size_bytes,
                COALESCE(
                    SUM(CASE WHEN COALESCE(p.window_play_count, 0) > 0 AND m.file_size_bytes > 0 THEN m.file_size_bytes ELSE 0 END),
                    0
                ) AS active_size_bytes,
                COALESCE(
                    SUM(
                        CASE
                            WHEN COALESCE(p.window_play_count, 0) = 0
                                AND COALESCE(p.all_time_play_count, 0) > 0
                                AND m.file_size_bytes > 0
                            THEN m.file_size_bytes
                            ELSE 0
                        END
                    ),
                    0
                ) AS archive_size_bytes,
                COALESCE(
                    SUM(CASE WHEN COALESCE(p.all_time_play_count, 0) = 0 AND m.file_size_bytes > 0 THEN m.file_size_bytes ELSE 0 END),
                    0
                ) AS never_played_size_bytes,
                COALESCE(SUM(COALESCE(p.window_play_count, 0)), 0) AS play_count,
                COALESCE(SUM(COALESCE(p.watch_duration_sec, 0)), 0) AS watch_duration_sec,
                COALESCE(SUM(COALESCE(p.video_transcode_play_count, 0)), 0) AS video_transcode_play_count,
                COALESCE(SUM(COALESCE(p.downscaled_play_count, 0)), 0) AS downscaled_play_count
            FROM media_items_cache m
            LEFT JOIN (
                SELECT
                    ph.server_id,
                    ph.rating_key,
                    COUNT(*) AS all_time_play_count,
                    $windowPlayExpr AS window_play_count,
                    $watchDurationExpr AS watch_duration_sec,
                    $transcodePlayExpr AS video_transcode_play_count,
                    $downscaledPlayExpr AS downscaled_play_count
                FROM playback_history ph
                JOIN history_stream_profile_dim sp ON sp.id = ph.stream_profile_dim_id
                $historyWhere
                GROUP BY ph.server_id, ph.rating_key
            ) p ON p.server_id = m.server_id AND p.rating_key = m.rating_key
            $mediaWhere
            GROUP BY m.server_id, m.section_key, m.video_resolution
            ORDER BY m.server_id ASC, m.section_key ASC, COALESCE(m.video_resolution, '') ASC
            """.trimIndent()
        return sql to args
    }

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
                return@exposedQuery MediaItemsCacheTable.deleteWhere {
                    (MediaItemsCacheTable.serverId eq serverId) and (MediaItemsCacheTable.sectionKey eq sectionKey)
                }
            }

            val existingKeys =
                MediaItemsCacheTable
                    .select(MediaItemsCacheTable.ratingKey)
                    .where {
                        (MediaItemsCacheTable.serverId eq serverId) and (MediaItemsCacheTable.sectionKey eq sectionKey)
                    }.map { it[MediaItemsCacheTable.ratingKey] }

            val toDelete = existingKeys.filter { it !in activeRatingKeys }
            if (toDelete.isEmpty()) return@exposedQuery 0

            var deletedCount = 0
            toDelete.chunked(BATCH_SIZE).forEach { chunk ->
                deletedCount +=
                    MediaItemsCacheTable.deleteWhere {
                        (MediaItemsCacheTable.serverId eq serverId) and
                            (MediaItemsCacheTable.sectionKey eq sectionKey) and
                            (MediaItemsCacheTable.ratingKey inList chunk)
                    }
            }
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
                val found = findPresentKeysInServerCache(serverId, ratingKeys)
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
                    val found = findPresentKeysInAnyServerCache(unscopedRatingKeys)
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
            val result = LinkedHashMap<ShowTargetLookup, ResolvedMediaTarget>(distinctLookups.size)
            val allKeys = distinctLookups.mapNotNullTo(LinkedHashSet()) { it.ratingKey.trim().takeIf(String::isNotEmpty) }

            val liveShowsByKey = HashMap<String, MutableMap<String, Boolean>>()
            val episodeGrandparentsByKey = HashMap<String, MutableMap<Pair<String, String>, Boolean>>()
            if (allKeys.isNotEmpty()) {
                loadDirectShowAndEpisodeTargets(allKeys, normalizedScope, liveShowsByKey, episodeGrandparentsByKey)
            }

            val unresolved = ArrayList<ShowTargetLookup>()
            for (lookup in distinctLookups) {
                val key = lookup.ratingKey.trim()
                val pref = lookup.preferredServerId?.trim()?.takeIf(String::isNotEmpty)
                val directMatch = pickDirectShowCandidate(key, liveShowsByKey[key], pref)
                if (directMatch != null) {
                    result[lookup] = directMatch
                    continue
                }
                val episodeMatch =
                    pickBestTarget(
                        candidates = episodeGrandparentsByKey[key],
                        preferredServerId = pref,
                        scopeServerId = normalizedScope,
                        requirePreferredServer = true,
                    )
                if (episodeMatch != null) {
                    result[lookup] = episodeMatch
                    continue
                }
                unresolved += lookup
            }

            if (unresolved.isNotEmpty()) {
                val requestedTitles =
                    unresolved.mapNotNullTo(LinkedHashSet()) { it.title.trim().lowercase().takeIf(String::isNotEmpty) }
                if (requestedTitles.isNotEmpty()) {
                    val candidatesByTitle = loadLiveShowCandidatesByTitle(requestedTitles, normalizedScope)
                    for (lookup in unresolved) {
                        val normTitle = lookup.title.trim().lowercase()
                        val pref = lookup.preferredServerId?.trim()?.takeIf(String::isNotEmpty)
                        pickBestTarget(candidatesByTitle[normTitle], pref, normalizedScope)?.let { result[lookup] = it }
                    }
                }
            }

            result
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
            val allKeys = distinctLookups.mapNotNullTo(LinkedHashSet()) { it.ratingKey.trim().takeIf(String::isNotEmpty) }
            val existingByKey = HashMap<String, MutableSet<String>>()
            if (allKeys.isNotEmpty()) {
                allKeys.chunked(BATCH_SIZE).forEach { chunk ->
                    val condition =
                        if (normalizedScope != null) {
                            (MediaItemsCacheTable.serverId eq normalizedScope) and (MediaItemsCacheTable.ratingKey inList chunk)
                        } else {
                            MediaItemsCacheTable.ratingKey inList chunk
                        }
                    MediaItemsCacheTable
                        .select(MediaItemsCacheTable.serverId, MediaItemsCacheTable.ratingKey)
                        .where { condition }
                        .forEach { row ->
                            existingByKey.getOrPut(row[MediaItemsCacheTable.ratingKey]) { HashSet() } +=
                                row[MediaItemsCacheTable.serverId]
                        }
                }
            }

            val missingLookups =
                distinctLookups.filter { lookup ->
                    val key = lookup.ratingKey.trim()
                    val existingServers = existingByKey[key].orEmpty()
                    val checkServer = lookup.preferredServerId?.trim()?.takeIf(String::isNotEmpty) ?: normalizedScope
                    if (checkServer != null) checkServer !in existingServers else existingServers.isEmpty()
                }
            if (missingLookups.isEmpty()) return@exposedReadQuery emptyMap()

            val requestedTitles =
                missingLookups.mapNotNullTo(LinkedHashSet()) { it.title.trim().lowercase().takeIf(String::isNotEmpty) }
            if (requestedTitles.isEmpty()) return@exposedReadQuery emptyMap()

            val candidatesByTitle = loadLiveMovieCandidatesByTitle(requestedTitles, normalizedScope)
            val result = LinkedHashMap<MovieTargetLookup, ResolvedMediaTarget>(missingLookups.size)
            for (lookup in missingLookups) {
                val normTitle = lookup.title.trim().lowercase()
                val candidates = candidatesByTitle[normTitle].orEmpty()
                if (candidates.isEmpty()) continue
                val pref = lookup.preferredServerId?.trim()?.takeIf(String::isNotEmpty)
                pickMovieCandidate(candidates, lookup.year, pref, normalizedScope)?.let { result[lookup] = it }
            }
            result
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
            val allKeys = distinctLookups.mapNotNullTo(LinkedHashSet()) { it.ratingKey.trim().takeIf(String::isNotEmpty) }
            val existingByKey = HashMap<String, MutableSet<String>>()
            if (allKeys.isNotEmpty()) {
                allKeys.chunked(BATCH_SIZE).forEach { chunk ->
                    val condition =
                        if (normalizedScope != null) {
                            (MediaItemsCacheTable.serverId eq normalizedScope) and (MediaItemsCacheTable.ratingKey inList chunk)
                        } else {
                            MediaItemsCacheTable.ratingKey inList chunk
                        }
                    MediaItemsCacheTable
                        .select(MediaItemsCacheTable.serverId, MediaItemsCacheTable.ratingKey)
                        .where { condition }
                        .forEach { row ->
                            existingByKey.getOrPut(row[MediaItemsCacheTable.ratingKey]) { HashSet() } +=
                                row[MediaItemsCacheTable.serverId]
                        }
                }
            }

            val missingLookups =
                distinctLookups.filter { lookup ->
                    val key = lookup.ratingKey.trim()
                    val existingServers = existingByKey[key].orEmpty()
                    val checkServer = lookup.preferredServerId?.trim()?.takeIf(String::isNotEmpty) ?: normalizedScope
                    if (checkServer != null) checkServer !in existingServers else existingServers.isEmpty()
                }
            if (missingLookups.isEmpty()) return@exposedReadQuery emptyMap()

            val requestedTitles =
                missingLookups.mapNotNullTo(LinkedHashSet()) { it.title.trim().lowercase().takeIf(String::isNotEmpty) }
            if (requestedTitles.isEmpty()) return@exposedReadQuery emptyMap()

            val candidatesByTitle = loadLiveTrackCandidatesByTitle(requestedTitles, normalizedScope)
            val result = LinkedHashMap<TrackTargetLookup, ResolvedMediaTarget>(missingLookups.size)
            for (lookup in missingLookups) {
                val normTitle = lookup.title.trim().lowercase()
                val candidates = candidatesByTitle[normTitle].orEmpty()
                if (candidates.isEmpty()) continue
                val pref = lookup.preferredServerId?.trim()?.takeIf(String::isNotEmpty)
                val normArtist = lookup.artist?.trim()?.lowercase()?.takeIf(String::isNotEmpty)
                pickTrackCandidate(candidates, normArtist, pref, normalizedScope)?.let { result[lookup] = it }
            }
            result
        }
    }

    private fun loadDirectShowAndEpisodeTargets(
        keys: Set<String>,
        scopeServerId: String?,
        liveShowsByKey: MutableMap<String, MutableMap<String, Boolean>>,
        episodeGrandparentsByKey: MutableMap<String, MutableMap<Pair<String, String>, Boolean>>,
    ) {
        keys.chunked(BATCH_SIZE).forEach { chunk ->
            val gpCondition =
                if (scopeServerId != null) {
                    (MediaItemsCacheTable.serverId eq scopeServerId) and (MediaItemsCacheTable.grandparentRatingKey inList chunk)
                } else {
                    MediaItemsCacheTable.grandparentRatingKey.isNotNull() and (MediaItemsCacheTable.grandparentRatingKey inList chunk)
                }
            MediaItemsCacheTable
                .select(
                    MediaItemsCacheTable.serverId,
                    MediaItemsCacheTable.grandparentRatingKey,
                    MediaItemsCacheTable.thumbPath,
                ).where { gpCondition }
                .forEach { row ->
                    val gpKey = row[MediaItemsCacheTable.grandparentRatingKey]?.trim()?.takeIf(String::isNotEmpty) ?: return@forEach
                    val sid = row[MediaItemsCacheTable.serverId]
                    val hasThumb = !row[MediaItemsCacheTable.thumbPath].isNullOrBlank()
                    val servers = liveShowsByKey.getOrPut(gpKey) { LinkedHashMap() }
                    servers[sid] = (servers[sid] == true) || hasThumb
                }

            val rkCondition =
                if (scopeServerId != null) {
                    (MediaItemsCacheTable.serverId eq scopeServerId) and (MediaItemsCacheTable.ratingKey inList chunk)
                } else {
                    MediaItemsCacheTable.ratingKey inList chunk
                }
            MediaItemsCacheTable
                .select(
                    MediaItemsCacheTable.serverId,
                    MediaItemsCacheTable.ratingKey,
                    MediaItemsCacheTable.mediaType,
                    MediaItemsCacheTable.grandparentRatingKey,
                    MediaItemsCacheTable.thumbPath,
                ).where { rkCondition }
                .forEach { row ->
                    val sid = row[MediaItemsCacheTable.serverId]
                    val rk = row[MediaItemsCacheTable.ratingKey]
                    val hasThumb = !row[MediaItemsCacheTable.thumbPath].isNullOrBlank()
                    if (row[MediaItemsCacheTable.mediaType].equals("show", ignoreCase = true)) {
                        val servers = liveShowsByKey.getOrPut(rk) { LinkedHashMap() }
                        servers[sid] = (servers[sid] == true) || hasThumb
                    }
                    val gpKey = row[MediaItemsCacheTable.grandparentRatingKey]?.trim()?.takeIf(String::isNotEmpty)
                    if (gpKey != null) {
                        val targets = episodeGrandparentsByKey.getOrPut(rk) { LinkedHashMap() }
                        val pair = sid to gpKey
                        targets[pair] = (targets[pair] == true) || hasThumb
                    }
                }
        }
    }

    private fun pickDirectShowCandidate(
        ratingKey: String,
        servers: Map<String, Boolean>?,
        preferredServerId: String?,
    ): ResolvedMediaTarget? {
        if (servers.isNullOrEmpty()) return null
        if (preferredServerId != null) {
            if (preferredServerId !in servers) return null
            return ResolvedMediaTarget(
                serverId = preferredServerId,
                ratingKey = ratingKey,
                hasThumb = servers[preferredServerId] == true,
            )
        }
        val bestServer = servers.keys.minOrNull() ?: return null
        return ResolvedMediaTarget(
            serverId = bestServer,
            ratingKey = ratingKey,
            hasThumb = servers[bestServer] == true,
        )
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

    private fun JdbcTransaction.loadLiveShowCandidatesByTitle(
        requestedTitles: Set<String>,
        scopeServerId: String?,
    ): Map<String, MutableMap<Pair<String, String>, Boolean>> {
        val result = HashMap<String, MutableMap<Pair<String, String>, Boolean>>()
        val hasNonAscii = requestedTitles.any { title -> title.any { it.code > MAX_ASCII_CODE } }
        val serverClause = if (scopeServerId != null) " AND server_id = ?" else ""

        if (hasNonAscii) {
            val args =
                if (scopeServerId != null) {
                    listOf<Pair<IColumnType<*>, Any?>>(TextColumnType() to scopeServerId)
                } else {
                    emptyList()
                }
            val epSql =
                """
                SELECT server_id, grandparent_rating_key AS show_key, grandparent_title AS raw_title,
                       MAX(CASE WHEN thumb_path IS NOT NULL AND TRIM(thumb_path) <> '' THEN 1 ELSE 0 END) AS has_thumb
                FROM media_items_cache
                WHERE LOWER(media_type) = 'episode'
                  AND grandparent_rating_key IS NOT NULL AND TRIM(grandparent_rating_key) <> ''
                  AND grandparent_title IS NOT NULL$serverClause
                GROUP BY server_id, grandparent_rating_key, grandparent_title
                """.trimIndent()
            exec(epSql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
                while (rs.next()) {
                    val normTitle = rs.getString("raw_title")?.trim()?.lowercase().orEmpty()
                    if (normTitle in requestedTitles) {
                        val sid = rs.getString("server_id")
                        val showKey = rs.getString("show_key").trim()
                        val hasThumb = rs.getInt("has_thumb") != 0
                        val map = result.getOrPut(normTitle) { LinkedHashMap() }
                        map[sid to showKey] = (map[sid to showKey] == true) || hasThumb
                    }
                }
            }
            val showSql =
                """
                SELECT server_id, rating_key AS show_key, title AS raw_title,
                       MAX(CASE WHEN thumb_path IS NOT NULL AND TRIM(thumb_path) <> '' THEN 1 ELSE 0 END) AS has_thumb
                FROM media_items_cache
                WHERE LOWER(media_type) = 'show'$serverClause
                GROUP BY server_id, rating_key, title
                """.trimIndent()
            exec(showSql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
                while (rs.next()) {
                    val normTitle = rs.getString("raw_title")?.trim()?.lowercase().orEmpty()
                    if (normTitle in requestedTitles) {
                        val sid = rs.getString("server_id")
                        val showKey = rs.getString("show_key").trim()
                        val hasThumb = rs.getInt("has_thumb") != 0
                        val map = result.getOrPut(normTitle) { LinkedHashMap() }
                        map[sid to showKey] = (map[sid to showKey] == true) || hasThumb
                    }
                }
            }
            return result
        }

        requestedTitles.chunked(BATCH_SIZE).forEach { chunk ->
            val placeholders = chunk.joinToString(", ") { "?" }
            val args = ArrayList<Pair<IColumnType<*>, Any?>>(chunk.size + 1)
            chunk.forEach { args += TextColumnType() to it }
            if (scopeServerId != null) {
                args += TextColumnType() to scopeServerId
            }
            val epSql =
                """
                SELECT server_id, grandparent_rating_key AS show_key, LOWER(TRIM(grandparent_title)) AS norm_title,
                       MAX(CASE WHEN thumb_path IS NOT NULL AND TRIM(thumb_path) <> '' THEN 1 ELSE 0 END) AS has_thumb
                FROM media_items_cache
                WHERE LOWER(media_type) = 'episode'
                  AND grandparent_rating_key IS NOT NULL AND TRIM(grandparent_rating_key) <> ''
                  AND grandparent_title IS NOT NULL
                  AND LOWER(TRIM(grandparent_title)) IN ($placeholders)$serverClause
                GROUP BY server_id, grandparent_rating_key, LOWER(TRIM(grandparent_title))
                """.trimIndent()
            exec(epSql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
                while (rs.next()) {
                    val normTitle = rs.getString("norm_title") ?: continue
                    val sid = rs.getString("server_id")
                    val showKey = rs.getString("show_key").trim()
                    val hasThumb = rs.getInt("has_thumb") != 0
                    val map = result.getOrPut(normTitle) { LinkedHashMap() }
                    map[sid to showKey] = (map[sid to showKey] == true) || hasThumb
                }
            }
            val showSql =
                """
                SELECT server_id, rating_key AS show_key, LOWER(TRIM(title)) AS norm_title,
                       MAX(CASE WHEN thumb_path IS NOT NULL AND TRIM(thumb_path) <> '' THEN 1 ELSE 0 END) AS has_thumb
                FROM media_items_cache
                WHERE LOWER(media_type) = 'show'
                  AND LOWER(TRIM(title)) IN ($placeholders)$serverClause
                GROUP BY server_id, rating_key, LOWER(TRIM(title))
                """.trimIndent()
            exec(showSql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
                while (rs.next()) {
                    val normTitle = rs.getString("norm_title") ?: continue
                    val sid = rs.getString("server_id")
                    val showKey = rs.getString("show_key").trim()
                    val hasThumb = rs.getInt("has_thumb") != 0
                    val map = result.getOrPut(normTitle) { LinkedHashMap() }
                    map[sid to showKey] = (map[sid to showKey] == true) || hasThumb
                }
            }
        }
        return result
    }

    private data class CachedMovieCandidate(
        val serverId: String,
        val ratingKey: String,
        val year: Int?,
        val hasThumb: Boolean,
    )

    private fun JdbcTransaction.loadLiveMovieCandidatesByTitle(
        requestedTitles: Set<String>,
        scopeServerId: String?,
    ): Map<String, List<CachedMovieCandidate>> {
        val grouped = HashMap<String, MutableList<CachedMovieCandidate>>()
        val hasNonAscii = requestedTitles.any { title -> title.any { it.code > MAX_ASCII_CODE } }
        val serverClause = if (scopeServerId != null) " AND server_id = ?" else ""

        if (hasNonAscii) {
            val args =
                if (scopeServerId != null) {
                    listOf<Pair<IColumnType<*>, Any?>>(TextColumnType() to scopeServerId)
                } else {
                    emptyList()
                }
            val sql =
                """
                SELECT server_id, rating_key, title, year, thumb_path
                FROM media_items_cache
                WHERE LOWER(media_type) = 'movie'$serverClause
                """.trimIndent()
            exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
                while (rs.next()) {
                    val normTitle = rs.getString("title")?.trim()?.lowercase().orEmpty()
                    if (normTitle in requestedTitles) {
                        grouped.getOrPut(normTitle) { ArrayList() } +=
                            CachedMovieCandidate(
                                serverId = rs.getString("server_id"),
                                ratingKey = rs.getString("rating_key"),
                                year = (rs.getObject("year") as? Number)?.toInt(),
                                hasThumb = !rs.getString("thumb_path").isNullOrBlank(),
                            )
                    }
                }
            }
        } else {
            requestedTitles.chunked(BATCH_SIZE).forEach { chunk ->
                val placeholders = chunk.joinToString(", ") { "?" }
                val args = ArrayList<Pair<IColumnType<*>, Any?>>(chunk.size + 1)
                chunk.forEach { args += TextColumnType() to it }
                if (scopeServerId != null) {
                    args += TextColumnType() to scopeServerId
                }
                val sql =
                    """
                    SELECT server_id, rating_key, LOWER(TRIM(title)) AS norm_title, year, thumb_path
                    FROM media_items_cache
                    WHERE LOWER(media_type) = 'movie'
                      AND LOWER(TRIM(title)) IN ($placeholders)$serverClause
                    """.trimIndent()
                exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
                    while (rs.next()) {
                        val normTitle = rs.getString("norm_title") ?: continue
                        grouped.getOrPut(normTitle) { ArrayList() } +=
                            CachedMovieCandidate(
                                serverId = rs.getString("server_id"),
                                ratingKey = rs.getString("rating_key"),
                                year = (rs.getObject("year") as? Number)?.toInt(),
                                hasThumb = !rs.getString("thumb_path").isNullOrBlank(),
                            )
                    }
                }
            }
        }

        val comparator = compareBy<CachedMovieCandidate> { it.serverId }.thenBy { it.ratingKey }
        return grouped.mapValues { (_, list) -> list.sortedWith(comparator) }
    }

    private fun pickMovieCandidate(
        candidates: List<CachedMovieCandidate>,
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

    private data class CachedTrackCandidate(
        val serverId: String,
        val ratingKey: String,
        val artistNorm: String?,
        val hasThumb: Boolean,
    )

    private fun JdbcTransaction.loadLiveTrackCandidatesByTitle(
        requestedTitles: Set<String>,
        scopeServerId: String?,
    ): Map<String, List<CachedTrackCandidate>> {
        val grouped = HashMap<String, MutableList<CachedTrackCandidate>>()
        val serverClause = if (scopeServerId != null) " AND server_id = ?" else ""
        val args =
            if (scopeServerId != null) {
                listOf<Pair<IColumnType<*>, Any?>>(TextColumnType() to scopeServerId)
            } else {
                emptyList()
            }
        val sql =
            """
            SELECT server_id, rating_key, title, grandparent_title, thumb_path
            FROM media_items_cache
            WHERE LOWER(media_type) = 'track'$serverClause
            """.trimIndent()
        exec(sql, args = args, explicitStatementType = StatementType.SELECT) { rs ->
            while (rs.next()) {
                val normTitle = rs.getString("title")?.trim()?.lowercase().orEmpty()
                if (normTitle in requestedTitles) {
                    grouped.getOrPut(normTitle) { ArrayList() } +=
                        CachedTrackCandidate(
                            serverId = rs.getString("server_id"),
                            ratingKey = rs.getString("rating_key"),
                            artistNorm = rs.getString("grandparent_title")?.trim()?.lowercase()?.takeIf(String::isNotEmpty),
                            hasThumb = !rs.getString("thumb_path").isNullOrBlank(),
                        )
                }
            }
        }
        val comparator = compareBy<CachedTrackCandidate> { it.serverId }.thenBy { it.ratingKey }
        return grouped.mapValues { (_, list) -> list.sortedWith(comparator) }
    }

    private fun pickTrackCandidate(
        candidates: List<CachedTrackCandidate>,
        artistNorm: String?,
        preferredServerId: String?,
        scopeServerId: String?,
    ): ResolvedMediaTarget? {
        val matching = if (artistNorm != null) candidates.filter { it.artistNorm == artistNorm } else candidates
        if (matching.isEmpty()) return null
        val chosen =
            if (preferredServerId != null) {
                val onPreferred = matching.filter { it.serverId == preferredServerId }
                when {
                    artistNorm != null && onPreferred.isNotEmpty() -> onPreferred.first()
                    artistNorm == null && onPreferred.size == 1 -> onPreferred.single()
                    artistNorm == null && onPreferred.size > 1 -> null
                    scopeServerId == null -> if (artistNorm != null) matching.firstOrNull() else matching.singleOrNull()
                    else -> null
                }
            } else {
                if (artistNorm != null) matching.firstOrNull() else matching.singleOrNull()
            }
        return chosen?.let { ResolvedMediaTarget(serverId = it.serverId, ratingKey = it.ratingKey, hasThumb = it.hasThumb) }
    }

    private fun findPresentKeysInServerCache(
        serverId: String,
        ratingKeys: Set<String>,
    ): Set<String> {
        val found = HashSet<String>(ratingKeys.size)
        ratingKeys.chunked(BATCH_SIZE).forEach { chunk ->
            MediaItemsCacheTable
                .select(MediaItemsCacheTable.ratingKey)
                .where {
                    (MediaItemsCacheTable.serverId eq serverId) and (MediaItemsCacheTable.ratingKey inList chunk)
                }.forEach { row -> found += row[MediaItemsCacheTable.ratingKey] }
        }
        val remaining = ratingKeys - found
        if (remaining.isNotEmpty()) {
            remaining.chunked(BATCH_SIZE).forEach { chunk ->
                MediaItemsCacheTable
                    .select(MediaItemsCacheTable.grandparentRatingKey)
                    .where {
                        (MediaItemsCacheTable.serverId eq serverId) and (MediaItemsCacheTable.grandparentRatingKey inList chunk)
                    }.forEach { row ->
                        row[MediaItemsCacheTable.grandparentRatingKey]?.let { found += it }
                    }
            }
        }
        return found
    }

    private fun findPresentKeysInAnyServerCache(ratingKeys: Set<String>): Set<String> {
        val found = HashSet<String>(ratingKeys.size)
        ratingKeys.chunked(BATCH_SIZE).forEach { chunk ->
            MediaItemsCacheTable
                .select(MediaItemsCacheTable.ratingKey)
                .where { MediaItemsCacheTable.ratingKey inList chunk }
                .forEach { row -> found += row[MediaItemsCacheTable.ratingKey] }
        }
        val remaining = ratingKeys - found
        if (remaining.isNotEmpty()) {
            remaining.chunked(BATCH_SIZE).forEach { chunk ->
                MediaItemsCacheTable
                    .select(MediaItemsCacheTable.grandparentRatingKey)
                    .where {
                        MediaItemsCacheTable.grandparentRatingKey.isNotNull() and (MediaItemsCacheTable.grandparentRatingKey inList chunk)
                    }.forEach { row ->
                        row[MediaItemsCacheTable.grandparentRatingKey]?.let { found += it }
                    }
            }
        }
        return found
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

    private companion object {
        const val BATCH_SIZE = 500
        const val MILLIS_PER_DAY = 86_400_000L
        const val MAX_ASCII_CODE = 127
    }
}
