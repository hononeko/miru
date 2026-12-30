@file:Suppress("TooManyFunctions")

package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.BundleHygieneSummaryRecord
import app.hononeko.miru.persistence.model.BundleStorageRoiQueryResult
import app.hononeko.miru.persistence.model.BundledLibrarySummaryRecord
import app.hononeko.miru.persistence.model.BundledRecentMediaItemRecord
import app.hononeko.miru.persistence.model.BundledStaleMediaReportRecord
import app.hononeko.miru.persistence.model.CachedSectionStatsRecord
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

/**
 * Test-only default stub implementation of [LibraryRepository] so test doubles override only the
 * narrow methods under test while production repository ports keep all methods strictly abstract.
 */
open class StubLibraryRepository : LibraryRepository {
    override suspend fun upsertSection(section: LibrarySectionRecord): Either<MiruError.PersistenceError, Unit> =
        Either.Right(Unit)

    override suspend fun findAllSections(): Either<MiruError.PersistenceError, List<LibrarySectionRecord>> =
        Either.Right(emptyList())

    override suspend fun findSection(
        serverId: String,
        sectionKey: String,
    ): Either<MiruError.PersistenceError, LibrarySectionRecord?> = Either.Right(null)

    override suspend fun findSectionsByKey(sectionKey: String): Either<MiruError.PersistenceError, List<LibrarySectionRecord>> =
        Either.Right(emptyList())

    override suspend fun findSectionsByServer(serverId: String): Either<MiruError.PersistenceError, List<LibrarySectionRecord>> =
        Either.Right(emptyList())

    override suspend fun findSectionsByServerIncludingExcluded(
        serverId: String,
    ): Either<MiruError.PersistenceError, List<LibrarySectionRecord>> = findSectionsByServer(serverId)

    override suspend fun insertSnapshot(snapshot: LibrarySnapshotRecord): Either<MiruError.PersistenceError, Unit> =
        Either.Right(Unit)

    override suspend fun findSnapshots(
        serverId: String,
        sectionKey: String,
        limit: Int,
        fromMs: Long?,
        toMs: Long?,
    ): Either<MiruError.PersistenceError, List<LibrarySnapshotRecord>> = Either.Right(emptyList())

    override suspend fun compactSnapshots(olderThanMs: Long): Either<MiruError.PersistenceError, Int> = Either.Right(0)

    override suspend fun upsertMediaItems(items: List<MediaItemCacheRecord>): Either<MiruError.PersistenceError, Int> =
        Either.Right(0)

    override suspend fun deleteItemsNotIn(
        serverId: String,
        sectionKey: String,
        activeRatingKeys: Set<String>,
    ): Either<MiruError.PersistenceError, Int> = Either.Right(0)

    override suspend fun deleteItemsUpdatedBefore(
        serverId: String,
        sectionKey: String,
        updatedBeforeMs: Long,
    ): Either<MiruError.PersistenceError, Int> = Either.Right(0)

    override suspend fun findCachedRatingKeys(
        serverId: String,
        sectionKey: String,
    ): Either<MiruError.PersistenceError, Set<String>> = Either.Right(emptySet())

    override suspend fun findExistingRatingKeys(
        serverId: String,
        sectionKey: String,
        ratingKeys: Set<String>,
    ): Either<MiruError.PersistenceError, Set<String>> =
        if (ratingKeys.isEmpty()) {
            Either.Right(emptySet())
        } else {
            findCachedRatingKeys(serverId, sectionKey).map { cached -> cached.intersect(ratingKeys) }
        }

    override suspend fun summarizeCachedSectionMedia(
        serverId: String,
        sectionKey: String,
    ): Either<MiruError.PersistenceError, Pair<Long, Long>> = Either.Right(0L to 0L)

    override suspend fun summarizeCachedSectionStats(
        serverId: String,
        sectionKey: String,
        sectionType: String,
    ): Either<MiruError.PersistenceError, CachedSectionStatsRecord> =
        summarizeCachedSectionMedia(serverId, sectionKey).map { (size, duration) ->
            CachedSectionStatsRecord(
                itemCount = 0,
                childCount = 0,
                leafCount = 0,
                totalSizeBytes = size,
                totalDurationMs = duration,
            )
        }

    override suspend fun lacksGrandparentKeys(serverId: String): Either<MiruError.PersistenceError, Boolean> =
        Either.Right(false)

    override suspend fun lacksEpisodeIndices(serverId: String): Either<MiruError.PersistenceError, Boolean> =
        Either.Right(false)

    override suspend fun findUnsnapshottedNonEmptySectionKeys(
        serverId: String,
    ): Either<MiruError.PersistenceError, Set<String>> = Either.Right(emptySet())

    override suspend fun countItemsNeedingMetadataEnrichment(serverId: String?): Either<MiruError.PersistenceError, Long> =
        Either.Right(0L)

    override suspend fun findServerIdsNeedingMetadataEnrichment(): Either<MiruError.PersistenceError, Set<String>> =
        Either.Right(emptySet())

    override suspend fun findSectionKeysNeedingMetadataEnrichment(
        serverId: String,
    ): Either<MiruError.PersistenceError, Set<String>> = Either.Right(emptySet())

    override suspend fun countCachedItemsByServer(serverId: String): Either<MiruError.PersistenceError, Long> =
        Either.Right(0L)

    override suspend fun replaceUserLibraryAccess(
        serverId: String,
        records: List<UserLibraryAccessRecord>,
    ): Either<MiruError.PersistenceError, Unit> = Either.Right(Unit)

    override suspend fun findUserLibraryAccessByServer(
        serverId: String,
    ): Either<MiruError.PersistenceError, List<UserLibraryAccessRecord>> = Either.Right(emptyList())

    override suspend fun findAccessibleLibrariesForMediaUsers(
        mediaUserIds: Set<String>,
    ): Either<MiruError.PersistenceError, ResolvedLibraryAccess> = Either.Right(ResolvedLibraryAccess.EMPTY)

    override suspend fun findSectionKeysByRatingKey(
        ratingKey: String,
    ): Either<MiruError.PersistenceError, Set<Pair<String, String>>> = Either.Right(emptySet())

    override suspend fun findSectionKeyForRatingKey(
        serverId: String,
        ratingKey: String,
    ): Either<MiruError.PersistenceError, String?> =
        findSectionKeysByRatingKey(ratingKey).map { pairs -> pairs.firstOrNull { it.first == serverId }?.second }

    override suspend fun findDailyGrowth(
        serverId: String,
        sectionKey: String,
        limit: Int,
        fromMs: Long?,
        toMs: Long?,
    ): Either<MiruError.PersistenceError, List<LibraryGrowthDayRecord>> = Either.Right(emptyList())

    override suspend fun findRecentlyAdded(
        serverId: String,
        sectionKey: String?,
        limit: Int,
    ): Either<MiruError.PersistenceError, List<MediaItemCacheRecord>> = Either.Right(emptyList())

    override suspend fun findRecentlyAddedAcrossSections(
        sections: Set<Pair<String, String>>,
        limit: Int,
    ): Either<MiruError.PersistenceError, List<MediaItemCacheRecord>> = Either.Right(emptyList())

    override suspend fun findStaleMedia(
        serverId: String,
        sectionKey: String,
        unwatchedCutoffMs: Long?,
        neverPlayedOnly: Boolean,
        sort: StaleMediaSort,
        limit: Int,
        offset: Int,
    ): Either<MiruError.PersistenceError, StaleMediaReportRecord> =
        Either.Right(StaleMediaReportRecord(emptyList(), 0, 0L, 0))

    override suspend fun summarizeStaleMediaBySection(
        serverId: String?,
        unwatchedCutoffMs: Long?,
        neverPlayedOnly: Boolean,
    ): Either<MiruError.PersistenceError, List<SectionStaleSummaryRecord>> = Either.Right(emptyList())

    override suspend fun summarizeStorageRoi(
        serverId: String?,
        sectionKey: String?,
        fromMs: Long?,
    ): Either<MiruError.PersistenceError, List<StorageRoiBucketRecord>> = Either.Right(emptyList())

    override suspend fun summarizeBundledCatalog(
        bundleSpecs: List<Triple<String, String, Set<Pair<String, String>>>>,
    ): Either<MiruError.PersistenceError, Map<String, BundledLibrarySummaryRecord>> = Either.Right(emptyMap())

    override suspend fun summarizeBundleStorageRoi(
        members: Set<Pair<String, String>>,
        fromMs: Long?,
    ): Either<MiruError.PersistenceError, BundleStorageRoiQueryResult> =
        Either.Right(BundleStorageRoiQueryResult(emptyList(), emptyList()))

    override suspend fun summarizeBundledStaleMedia(
        bundleMembers: Map<String, Set<Pair<String, String>>>,
        unwatchedCutoffMs: Long?,
        neverPlayedOnly: Boolean,
    ): Either<MiruError.PersistenceError, Map<String, BundleHygieneSummaryRecord>> = Either.Right(emptyMap())

    override suspend fun findBundledStaleMedia(
        members: Set<Pair<String, String>>,
        unwatchedCutoffMs: Long?,
        neverPlayedOnly: Boolean,
        sort: StaleMediaSort,
        limit: Int,
        offset: Int,
    ): Either<MiruError.PersistenceError, BundledStaleMediaReportRecord> =
        Either.Right(BundledStaleMediaReportRecord(emptyList(), 0, 0L, 0))

    override suspend fun findBundledRecentlyAdded(
        standaloneSections: Set<Pair<String, String>>,
        bundleMembersByBundleId: Map<String, Set<Pair<String, String>>>,
        limit: Int,
        includeHoldingServers: Boolean,
    ): Either<MiruError.PersistenceError, List<BundledRecentMediaItemRecord>> = Either.Right(emptyList())

    override suspend fun findBundleOverlapPairs(
        candidateSections: List<Triple<String, String, String>>,
    ): Either<MiruError.PersistenceError, List<LibraryBundleOverlapPairRecord>> = Either.Right(emptyList())

    override suspend fun findGrandparentKeys(
        serverId: String,
        ratingKeys: Set<String>,
    ): Either<MiruError.PersistenceError, Map<String, String>> = Either.Right(emptyMap())

    override suspend fun findGrandparentKeysForItems(
        keys: Set<Pair<String, String>>,
    ): Either<MiruError.PersistenceError, Map<Pair<String, String>, String>> = Either.Right(emptyMap())

    override suspend fun findLeafRatingKeysByGrandparentKeys(
        serverId: String?,
        grandparentRatingKeys: Set<String>,
    ): Either<MiruError.PersistenceError, Set<String>> = Either.Right(emptySet())

    override suspend fun findCachedGrandparentKeys(
        serverId: String,
        grandparentRatingKeys: Set<String>,
    ): Either<MiruError.PersistenceError, Set<String>> = Either.Right(emptySet())

    override suspend fun findGrandparents(
        serverId: String,
    ): Either<MiruError.PersistenceError, List<GrandparentItemRecord>> = Either.Right(emptyList())

    override suspend fun findGrandparentsForRatingKey(
        serverId: String,
        grandparentRatingKey: String,
    ): Either<MiruError.PersistenceError, List<GrandparentItemRecord>> = Either.Right(emptyList())

    override suspend fun findCachedChildrenByGrandparent(
        serverId: String,
        grandparentRatingKey: String,
        mediaType: String,
        allowedSectionKeys: Set<String>?,
        limit: Int,
    ): Either<MiruError.PersistenceError, List<MediaItemCacheRecord>> = Either.Right(emptyList())

    override suspend fun findMediaAvailability(
        keys: Set<Pair<String?, String>>,
    ): Either<MiruError.PersistenceError, Map<Pair<String?, String>, Boolean>> = Either.Right(emptyMap())

    override suspend fun resolveLiveShowTargets(
        lookups: Collection<ShowTargetLookup>,
        scopeServerId: String?,
    ): Either<MiruError.PersistenceError, Map<ShowTargetLookup, ResolvedMediaTarget>> = Either.Right(emptyMap())

    override suspend fun resolveLiveMovieTargets(
        lookups: Collection<MovieTargetLookup>,
        scopeServerId: String?,
    ): Either<MiruError.PersistenceError, Map<MovieTargetLookup, ResolvedMediaTarget>> = Either.Right(emptyMap())

    override suspend fun resolveLiveTrackTargets(
        lookups: Collection<TrackTargetLookup>,
        scopeServerId: String?,
    ): Either<MiruError.PersistenceError, Map<TrackTargetLookup, ResolvedMediaTarget>> = Either.Right(emptyMap())

    override suspend fun findEnrichedMetadata(
        keys: Set<Pair<String, String>>,
    ): Either<MiruError.PersistenceError, Map<Pair<String, String>, MediaItemEnrichedMetadataRecord>> =
        Either.Right(emptyMap())

    override suspend fun findShowEnrichedMetadata(
        keys: Set<Pair<String, String>>,
    ): Either<MiruError.PersistenceError, Map<Pair<String, String>, MediaItemEnrichedMetadataRecord>> =
        Either.Right(emptyMap())

    override suspend fun findMediaByExternalGuid(
        providerGuid: String,
        mediaType: String?,
        serverId: String?,
    ): Either<MiruError.PersistenceError, List<CanonicalMediaGuidMatchRecord>> = Either.Right(emptyList())

    override suspend fun resolveMediaEntityIdsByExternalGuids(
        mediaType: String,
        providerGuids: Collection<String>,
    ): Either<MiruError.PersistenceError, Map<String, Long>> = Either.Right(emptyMap())

    override suspend fun resolveMediaEntityIdsByRatingKeys(
        mediaType: String,
        ratingKeys: Collection<String>,
    ): Either<MiruError.PersistenceError, Map<String, Long>> = Either.Right(emptyMap())

    override suspend fun forEachHistoryHydrationByServer(
        serverId: String,
        chunkSize: Int,
        onChunk: (List<MediaItemHistoryHydrationRecord>) -> Unit,
    ): Either<MiruError.PersistenceError, Unit> = Either.Right(Unit)

    override suspend fun findHistoryHydrationByServer(
        serverId: String,
        chunkSize: Int,
    ): Either<MiruError.PersistenceError, Map<String, MediaItemHistoryHydrationRecord>> = Either.Right(emptyMap())

    override suspend fun findHistoryHydrationByRatingKeys(
        serverId: String,
        ratingKeys: Collection<String>,
    ): Either<MiruError.PersistenceError, Map<String, MediaItemHistoryHydrationRecord>> = Either.Right(emptyMap())
}
