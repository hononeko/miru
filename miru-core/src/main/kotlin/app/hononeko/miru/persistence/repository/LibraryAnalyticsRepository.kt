package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.BundleHygieneSummaryRecord
import app.hononeko.miru.persistence.model.BundleStorageRoiQueryResult
import app.hononeko.miru.persistence.model.BundledLibrarySummaryRecord
import app.hononeko.miru.persistence.model.BundledRecentMediaItemRecord
import app.hononeko.miru.persistence.model.BundledStaleMediaReportRecord
import app.hononeko.miru.persistence.model.CachedSectionStatsRecord
import app.hononeko.miru.persistence.model.LibraryBundleOverlapPairRecord
import app.hononeko.miru.persistence.model.LibraryGrowthDayRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.SectionStaleSummaryRecord
import app.hononeko.miru.persistence.model.StaleMediaReportRecord
import app.hononeko.miru.persistence.model.StaleMediaSort
import app.hononeko.miru.persistence.model.StorageRoiBucketRecord
import arrow.core.Either

/**
 * Narrow CQRS library analytics port for growth timelines, recently added feeds, stale-media hygiene,
 * Storage ROI breakdowns, and cross-server library bundle aggregations.
 */
interface LibraryAnalyticsRepository {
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
    ): Either<MiruError.PersistenceError, List<LibraryGrowthDayRecord>>

    suspend fun findRecentlyAdded(
        serverId: String,
        sectionKey: String? = null,
        limit: Int = 25,
    ): Either<MiruError.PersistenceError, List<MediaItemCacheRecord>>

    suspend fun findRecentlyAddedAcrossSections(
        sections: Set<Pair<String, String>>,
        limit: Int = 25,
    ): Either<MiruError.PersistenceError, List<MediaItemCacheRecord>>

    suspend fun findStaleMedia(
        serverId: String,
        sectionKey: String,
        unwatchedCutoffMs: Long?,
        neverPlayedOnly: Boolean = false,
        sort: StaleMediaSort = StaleMediaSort.SIZE_DESC,
        limit: Int = 100,
        offset: Int = 0,
    ): Either<MiruError.PersistenceError, StaleMediaReportRecord>

    /** Aggregate `(totalSizeBytes, totalDurationMs)` across cached items for ([serverId], [sectionKey]). */
    suspend fun summarizeCachedSectionMedia(
        serverId: String,
        sectionKey: String,
    ): Either<MiruError.PersistenceError, Pair<Long, Long>>

    /**
     * Aggregate hierarchy counts (`itemCount`, `childCount`, `leafCount`) and media totals
     * (`totalSizeBytes`, `totalDurationMs`) across cached items for ([serverId], [sectionKey]).
     */
    suspend fun summarizeCachedSectionStats(
        serverId: String,
        sectionKey: String,
        sectionType: String,
    ): Either<MiruError.PersistenceError, CachedSectionStatsRecord>

    suspend fun summarizeStaleMediaBySection(
        serverId: String? = null,
        unwatchedCutoffMs: Long?,
        neverPlayedOnly: Boolean = false,
    ): Either<MiruError.PersistenceError, List<SectionStaleSummaryRecord>>

    suspend fun summarizeStorageRoi(
        serverId: String? = null,
        sectionKey: String? = null,
        fromMs: Long? = null,
    ): Either<MiruError.PersistenceError, List<StorageRoiBucketRecord>>

    suspend fun summarizeBundledCatalog(
        bundleSpecs: List<Triple<String, String, Set<Pair<String, String>>>>,
    ): Either<MiruError.PersistenceError, Map<String, BundledLibrarySummaryRecord>>

    suspend fun summarizeBundleStorageRoi(
        members: Set<Pair<String, String>>,
        fromMs: Long?,
    ): Either<MiruError.PersistenceError, BundleStorageRoiQueryResult>

    suspend fun summarizeBundledStaleMedia(
        bundleMembers: Map<String, Set<Pair<String, String>>>,
        unwatchedCutoffMs: Long?,
        neverPlayedOnly: Boolean = false,
    ): Either<MiruError.PersistenceError, Map<String, BundleHygieneSummaryRecord>>

    suspend fun findBundledStaleMedia(
        members: Set<Pair<String, String>>,
        unwatchedCutoffMs: Long?,
        neverPlayedOnly: Boolean = false,
        sort: StaleMediaSort = StaleMediaSort.SIZE_DESC,
        limit: Int = 50,
        offset: Int = 0,
    ): Either<MiruError.PersistenceError, BundledStaleMediaReportRecord>

    suspend fun findBundledRecentlyAdded(
        standaloneSections: Set<Pair<String, String>>,
        bundleMembersByBundleId: Map<String, Set<Pair<String, String>>>,
        limit: Int,
        includeHoldingServers: Boolean = true,
    ): Either<MiruError.PersistenceError, List<BundledRecentMediaItemRecord>>

    suspend fun findBundleOverlapPairs(
        candidateSections: List<Triple<String, String, String>>,
    ): Either<MiruError.PersistenceError, List<LibraryBundleOverlapPairRecord>>
}
