package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.LibrarySnapshotRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import arrow.core.Either

/** Read-only CQRS port for library section metadata, growth snapshots, cached item keys, and enrichment tracking. */
interface LibraryCatalogReadRepository {
    suspend fun findAllSections(): Either<MiruError.PersistenceError, List<LibrarySectionRecord>>

    suspend fun findSection(
        serverId: String,
        sectionKey: String,
    ): Either<MiruError.PersistenceError, LibrarySectionRecord?>

    suspend fun findSectionsByKey(sectionKey: String): Either<MiruError.PersistenceError, List<LibrarySectionRecord>>

    suspend fun findSectionsByServer(serverId: String): Either<MiruError.PersistenceError, List<LibrarySectionRecord>>

    /** Returns every synced section for [serverId], including sections marked excluded in `server_excluded_libraries`. */
    suspend fun findSectionsByServerIncludingExcluded(
        serverId: String,
    ): Either<MiruError.PersistenceError, List<LibrarySectionRecord>>

    suspend fun findSnapshots(
        serverId: String,
        sectionKey: String,
        limit: Int = 100,
        fromMs: Long? = null,
        toMs: Long? = null,
    ): Either<MiruError.PersistenceError, List<LibrarySnapshotRecord>>

    /** Cached rating keys already recorded for ([serverId], [sectionKey]), used to detect newly added items. */
    suspend fun findCachedRatingKeys(
        serverId: String,
        sectionKey: String,
    ): Either<MiruError.PersistenceError, Set<String>>

    /** Subset of [ratingKeys] already cached for ([serverId], [sectionKey]), avoiding full section key scans. */
    suspend fun findExistingRatingKeys(
        serverId: String,
        sectionKey: String,
        ratingKeys: Set<String>,
    ): Either<MiruError.PersistenceError, Set<String>>

    /** Whether episodes or tracks are cached, but none of them with its show or artist. */
    suspend fun lacksGrandparentKeys(serverId: String): Either<MiruError.PersistenceError, Boolean>

    /** Whether non-excluded episodes are cached for [serverId], but none carry season or episode numbers yet. */
    suspend fun lacksEpisodeIndices(serverId: String): Either<MiruError.PersistenceError, Boolean>

    /**
     * Returns non-excluded `section_key` values for [serverId] that have at least one item
     * (`item_count > 0`, `child_count > 0`, or `leaf_count > 0`) and have never had a `library_snapshots` row yet.
     */
    suspend fun findUnsnapshottedNonEmptySectionKeys(
        serverId: String,
    ): Either<MiruError.PersistenceError, Set<String>>

    /**
     * Counts cached media items whose enriched metadata has not yet been synced (`metadata_synced_at_ms IS NULL`),
     * optionally scoped to a single [serverId].
     */
    suspend fun countItemsNeedingMetadataEnrichment(serverId: String? = null): Either<MiruError.PersistenceError, Long>

    /**
     * Returns distinct `server_id` values that have at least one cached media item with `metadata_synced_at_ms IS NULL`.
     */
    suspend fun findServerIdsNeedingMetadataEnrichment(): Either<MiruError.PersistenceError, Set<String>>

    /**
     * Returns distinct non-excluded `section_key` values for [serverId] that have at least one
     * cached media item with `metadata_synced_at_ms IS NULL`.
     */
    suspend fun findSectionKeysNeedingMetadataEnrichment(
        serverId: String,
    ): Either<MiruError.PersistenceError, Set<String>>

    /** Counts cached media items in `media_items_cache` for [serverId]. */
    suspend fun countCachedItemsByServer(serverId: String): Either<MiruError.PersistenceError, Long>
}

/** Write-only CQRS port for library section metadata, growth snapshots, and cached media item mutations/pruning. */
interface LibraryCatalogWriteRepository {
    suspend fun upsertSection(section: LibrarySectionRecord): Either<MiruError.PersistenceError, Unit>

    suspend fun insertSnapshot(snapshot: LibrarySnapshotRecord): Either<MiruError.PersistenceError, Unit>

    /**
     * Compacts snapshots older than the UTC day containing [olderThanMs] down to the latest snapshot per
     * `(server_id, section_key, utc_day)`, returning the number of deleted rows.
     */
    suspend fun compactSnapshots(olderThanMs: Long): Either<MiruError.PersistenceError, Int>

    suspend fun upsertMediaItems(items: List<MediaItemCacheRecord>): Either<MiruError.PersistenceError, Int>

    suspend fun deleteItemsNotIn(
        serverId: String,
        sectionKey: String,
        activeRatingKeys: Set<String>,
    ): Either<MiruError.PersistenceError, Int>

    /**
     * Deletes cached media items for ([serverId], [sectionKey]) whose `updated_at_ms` is strictly
     * less than [updatedBeforeMs] (generation-based pruning after a full deep scan), marking
     * pruned keys offline in the Canonical Media Graph without materializing an O(N) heap key set.
     */
    suspend fun deleteItemsUpdatedBefore(
        serverId: String,
        sectionKey: String,
        updatedBeforeMs: Long,
    ): Either<MiruError.PersistenceError, Int>
}

/**
 * Narrow CQRS catalog port for library section metadata, growth snapshots, cached media item writes/pruning,
 * and metadata-enrichment backfill tracking.
 */
interface LibraryCatalogRepository :
    LibraryCatalogReadRepository,
    LibraryCatalogWriteRepository
