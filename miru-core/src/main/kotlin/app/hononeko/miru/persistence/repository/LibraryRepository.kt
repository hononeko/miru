package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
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
import app.hononeko.miru.persistence.model.MovieTargetLookup
import app.hononeko.miru.persistence.model.ResolvedLibraryAccess
import app.hononeko.miru.persistence.model.ResolvedMediaTarget
import app.hononeko.miru.persistence.model.SectionStaleSummaryRecord
import app.hononeko.miru.persistence.model.ShowTargetLookup
import app.hononeko.miru.persistence.model.StaleMediaReportRecord
import app.hononeko.miru.persistence.model.StaleMediaSort
import app.hononeko.miru.persistence.model.StorageRoiBucketRecord
import app.hononeko.miru.persistence.model.TrackTargetLookup
import app.hononeko.miru.persistence.model.UserLibraryAccessRecord
import arrow.core.Either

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

    /** Returns every synced section for [serverId], including sections marked excluded in `server_excluded_libraries`. */
    suspend fun findSectionsByServerIncludingExcluded(
        serverId: String,
    ): Either<MiruError.PersistenceError, List<LibrarySectionRecord>> = findSectionsByServer(serverId)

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

    /** Batch lookup of `grandparent_rating_key` across servers for `(serverId, ratingKey)` pairs. */
    suspend fun findGrandparentKeysForItems(
        keys: Set<Pair<String, String>>,
    ): Either<MiruError.PersistenceError, Map<Pair<String, String>, String>> = Either.Right(emptyMap())

    /** Cached leaf `rating_key` values whose `grandparent_rating_key` is in [grandparentRatingKeys], optionally scoped by [serverId]. */
    suspend fun findLeafRatingKeysByGrandparentKeys(
        serverId: String? = null,
        grandparentRatingKeys: Set<String>,
    ): Either<MiruError.PersistenceError, Set<String>> = Either.Right(emptySet())

    /** Subset of [grandparentRatingKeys] that have at least one cached child item in `media_items_cache` for [serverId]. */
    suspend fun findCachedGrandparentKeys(
        serverId: String,
        grandparentRatingKeys: Set<String>,
    ): Either<MiruError.PersistenceError, Set<String>> = Either.Right(emptySet())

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

    /** Whether non-excluded episodes are cached for [serverId], but none carry season or episode numbers yet. */
    suspend fun lacksEpisodeIndices(serverId: String): Either<MiruError.PersistenceError, Boolean> = Either.Right(false)

    /**
     * Cached leaf items (e.g. episodes of a show or tracks of an artist) belonging to [grandparentRatingKey] on
     * [serverId], excluding sections in `server_excluded_libraries`, optionally scoped to [allowedSectionKeys], and
     * ordered by `(parent_index ASC NULLS LAST, media_index ASC NULLS LAST, title ASC, rating_key ASC)`.
     */
    suspend fun findCachedChildrenByGrandparent(
        serverId: String,
        grandparentRatingKey: String,
        mediaType: String,
        allowedSectionKeys: Set<String>? = null,
        limit: Int = 5_001,
    ): Either<MiruError.PersistenceError, List<MediaItemCacheRecord>> = Either.Right(emptyList())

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

    /**
     * Fast single-server lookup resolving a cached `section_key` for `(serverId, ratingKey)` from
     * `media_items_cache` (matching `rating_key` or `grandparent_rating_key`). Returns `null` when uncached.
     */
    suspend fun findSectionKeyForRatingKey(
        serverId: String,
        ratingKey: String,
    ): Either<MiruError.PersistenceError, String?> =
        findSectionKeysByRatingKey(ratingKey).map { pairs -> pairs.firstOrNull { it.first == serverId }?.second }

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
     * Loads show-level enriched metadata (`genres`, `directors`, `cast`, `studio`) from cached episodes
     * in `media_items_cache` for the requested `(serverId, grandparentRatingKey)` pairs.
     */
    suspend fun findShowEnrichedMetadata(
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

    /**
     * Returns distinct non-excluded `section_key` values for [serverId] that have at least one
     * cached media item with `metadata_synced_at_ms IS NULL`.
     */
    suspend fun findSectionKeysNeedingMetadataEnrichment(
        serverId: String,
    ): Either<MiruError.PersistenceError, Set<String>> = Either.Right(emptySet())

    suspend fun summarizeBundledCatalog(
        bundleSpecs: List<Triple<String, String, Set<Pair<String, String>>>>,
    ): Either<MiruError.PersistenceError, Map<String, BundledLibrarySummaryRecord>> = Either.Right(emptyMap())

    suspend fun summarizeBundleStorageRoi(
        members: Set<Pair<String, String>>,
        fromMs: Long?,
    ): Either<MiruError.PersistenceError, BundleStorageRoiQueryResult> =
        Either.Right(BundleStorageRoiQueryResult(emptyList(), emptyList()))

    suspend fun summarizeBundledStaleMedia(
        bundleMembers: Map<String, Set<Pair<String, String>>>,
        unwatchedCutoffMs: Long?,
        neverPlayedOnly: Boolean = false,
    ): Either<MiruError.PersistenceError, Map<String, BundleHygieneSummaryRecord>> = Either.Right(emptyMap())

    suspend fun findBundledStaleMedia(
        members: Set<Pair<String, String>>,
        unwatchedCutoffMs: Long?,
        neverPlayedOnly: Boolean = false,
        sort: StaleMediaSort = StaleMediaSort.SIZE_DESC,
        limit: Int = 50,
        offset: Int = 0,
    ): Either<MiruError.PersistenceError, BundledStaleMediaReportRecord> =
        Either.Right(BundledStaleMediaReportRecord(emptyList(), 0, 0L, 0))

    suspend fun findBundledRecentlyAdded(
        standaloneSections: Set<Pair<String, String>>,
        bundleMembersByBundleId: Map<String, Set<Pair<String, String>>>,
        limit: Int,
        includeHoldingServers: Boolean = true,
    ): Either<MiruError.PersistenceError, List<BundledRecentMediaItemRecord>> = Either.Right(emptyList())

    suspend fun findBundleOverlapPairs(
        candidateSections: List<Triple<String, String, String>>,
    ): Either<MiruError.PersistenceError, List<LibraryBundleOverlapPairRecord>> = Either.Right(emptyList())

    /**
     * Resolves a canonical external provider GUID (`tmdb://`, `tvdb://`, `imdb://`, `mbid://`) via the
     * Canonical Media Graph (`media_entity_guids` + `media_entities` + `media_entity_keys`), optionally
     * filtered to a single [mediaType] and/or [serverId].
     */
    suspend fun findMediaByExternalGuid(
        providerGuid: String,
        mediaType: String? = null,
        serverId: String? = null,
    ): Either<MiruError.PersistenceError, List<CanonicalMediaGuidMatchRecord>> = Either.Right(emptyList())

    /**
     * Batch-resolves canonical external provider GUIDs (`tmdb://`, `tvdb://`, etc.) for a given
     * [mediaType] (`movie` or `show`) into their Canonical Media Graph `entity_id`.
     */
    suspend fun resolveMediaEntityIdsByExternalGuids(
        mediaType: String,
        providerGuids: Collection<String>,
    ): Either<MiruError.PersistenceError, Map<String, Long>> = Either.Right(emptyMap())

    /**
     * Batch-resolves media server `rating_key` values for a given [mediaType] (`movie` or `show`)
     * into their Canonical Media Graph `entity_id`, preferring live entries deterministically.
     */
    suspend fun resolveMediaEntityIdsByRatingKeys(
        mediaType: String,
        ratingKeys: Collection<String>,
    ): Either<MiruError.PersistenceError, Map<String, Long>> = Either.Right(emptyMap())

    /**
     * Loads a lightweight `ratingKey -> hydration metadata` map across all cached items in
     * `media_items_cache` for [serverId] in a single read-only query (ADR-004).
     */
    suspend fun findHistoryHydrationByServer(
        serverId: String,
    ): Either<MiruError.PersistenceError, Map<String, MediaItemHistoryHydrationRecord>> = Either.Right(emptyMap())

    /** Counts cached media items in `media_items_cache` for [serverId]. */
    suspend fun countCachedItemsByServer(serverId: String): Either<MiruError.PersistenceError, Long> = Either.Right(0L)
}
