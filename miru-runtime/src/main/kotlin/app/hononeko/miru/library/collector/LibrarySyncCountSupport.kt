package app.hononeko.miru.library.collector

import app.hononeko.miru.adapter.LibraryItemInfo
import app.hononeko.miru.adapter.LibrarySectionCounts
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.LibrarySectionType
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.CachedSectionStatsRecord
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import java.util.Locale

internal const val MAX_CONSECUTIVE_EMPTY_CURSOR_PAGES = 16

internal data class ParentMetadataResult(
    val metadataByKey: Map<String, ShowEnrichedMetadata>,
    val distinctParentCount: Int,
    val fetchSucceeded: Boolean,
    /** Bounded set of parent keys when [fetchSucceeded] and count fits within [EmptyParentTracker.DEFAULT_MAX_KEYS_PER_SECTION]. */
    val parentKeys: Set<String>? = null,
) {
    companion object {
        val EMPTY =
            ParentMetadataResult(metadataByKey = emptyMap(), distinctParentCount = 0, fetchSucceeded = true, parentKeys = emptySet())
    }
}

/**
 * Bounded per-section memory of empty parent IDs (shows/artists with zero cached leaf items) so
 * incremental syncs on `!hasFastSectionCounts` servers distinguish newly added shows from empty ones.
 */
internal class EmptyParentTracker(
    maxSections: Int = DEFAULT_MAX_SECTIONS,
    val maxKeysPerSection: Int = DEFAULT_MAX_KEYS_PER_SECTION,
) {
    private val lock = Any()
    private val emptyKeysBySection =
        object : LinkedHashMap<Pair<String, String>, MutableSet<String>>(INITIAL_MAP_CAPACITY, LOAD_FACTOR, true) {
            override fun removeEldestEntry(
                eldest: MutableMap.MutableEntry<Pair<String, String>, MutableSet<String>>?,
            ): Boolean = size > maxSections
        }

    fun hasSection(
        serverId: String,
        sectionKey: String,
    ): Boolean = synchronized(lock) { (serverId to sectionKey) in emptyKeysBySection }

    fun copyKeys(
        serverId: String,
        sectionKey: String,
    ): MutableSet<String>? = synchronized(lock) { emptyKeysBySection[serverId to sectionKey]?.toMutableSet() }

    fun replace(
        serverId: String,
        sectionKey: String,
        emptyKeys: Set<String>?,
    ) {
        synchronized(lock) {
            val sectionId = serverId to sectionKey
            if (emptyKeys == null || emptyKeys.size > maxKeysPerSection) {
                emptyKeysBySection.remove(sectionId)
            } else {
                emptyKeysBySection[sectionId] = LinkedHashSet(emptyKeys)
            }
        }
    }

    fun prunePopulatedAndGetCount(
        serverId: String,
        sectionKey: String,
        populatedParentKeys: Set<String>,
    ): Int? =
        synchronized(lock) {
            val tracked = emptyKeysBySection[serverId to sectionKey] ?: return null
            if (populatedParentKeys.isNotEmpty()) {
                tracked.removeAll(populatedParentKeys)
            }
            tracked.size
        }

    companion object {
        const val DEFAULT_MAX_SECTIONS = 128
        const val DEFAULT_MAX_KEYS_PER_SECTION = 4_096
        private const val INITIAL_MAP_CAPACITY = 16
        private const val LOAD_FACTOR = 0.75f
    }
}

internal fun advanceLibraryCursor(
    currentCursor: String?,
    nextCursor: String?,
    seenCursors: MutableSet<String>,
    provider: String,
): Either<MiruError, String?> {
    val trimmed = nextCursor?.trim()?.takeIf { it.isNotEmpty() } ?: return Either.Right(null)
    if (trimmed == currentCursor || !seenCursors.add(trimmed)) {
        return Either.Left(
            MiruError.UpstreamUnavailable(
                provider = provider,
                message = "Library pagination returned a repeated cursor",
            ),
        )
    }
    return Either.Right(trimmed)
}

internal class LibraryCursorTracker(
    private val provider: String,
    private val maxConsecutiveEmptyPages: Int = MAX_CONSECUTIVE_EMPTY_CURSOR_PAGES,
) {
    private val seenCursors = HashSet<String>()
    private var currentCursor: String? = null
    private var consecutiveEmptyPages: Int = 0

    fun nextCursor(
        rawNextCursor: String?,
        pageWasEmpty: Boolean,
    ): Either<MiruError, String?> =
        either {
            val next = advanceLibraryCursor(currentCursor, rawNextCursor, seenCursors, provider).bind() ?: return@either null
            if (pageWasEmpty) {
                consecutiveEmptyPages++
                ensure(consecutiveEmptyPages < maxConsecutiveEmptyPages) {
                    MiruError.UpstreamUnavailable(
                        provider = provider,
                        message = "Library pagination exceeded consecutive empty page limit ($maxConsecutiveEmptyPages)",
                    )
                }
            } else {
                consecutiveEmptyPages = 0
            }
            currentCursor = next
            next
        }
}

internal class SectionCountAccumulator(
    private val sectionType: LibrarySectionType,
    initialParentCapacity: Int = 64,
    private val remainingEmptyKeys: MutableSet<String>? = null,
) {
    private val parentKeys =
        if (sectionType == LibrarySectionType.SHOW || sectionType == LibrarySectionType.ARTIST) {
            CompactRatingKeySet(initialCapacity = initialParentCapacity)
        } else {
            null
        }
    private val seasonKeys =
        if (sectionType == LibrarySectionType.SHOW) {
            CompactRatingKeySet(initialCapacity = initialParentCapacity)
        } else {
            null
        }
    private val albumKeys =
        if (sectionType == LibrarySectionType.ARTIST) {
            CompactRatingKeySet(initialCapacity = initialParentCapacity)
        } else {
            null
        }

    var distinctParentKeys: Int = 0
        private set
    var distinctSeasons: Int = 0
        private set
    var distinctAlbums: Int = 0
        private set

    fun emptyKeysSnapshot(): Set<String>? = remainingEmptyKeys?.toSet()

    fun record(item: LibraryItemInfo) {
        val gpKey = item.grandparentRatingKey?.trim()?.takeIf { it.isNotEmpty() }
        if (gpKey != null) {
            remainingEmptyKeys?.remove(gpKey)
            if (parentKeys?.add(gpKey) == true) {
                distinctParentKeys++
            }
        }
        when (sectionType) {
            LibrarySectionType.SHOW -> {
                val seasonNum = item.parentIndex
                if (gpKey != null && seasonNum != null) {
                    val composite = "${gpKey.length}:$gpKey:$seasonNum"
                    if (seasonKeys?.add(composite) == true) {
                        distinctSeasons++
                    }
                }
            }

            LibrarySectionType.ARTIST -> {
                val albumTitle = item.parentTitle?.trim()?.takeIf { it.isNotEmpty() } ?: return
                val artistKey =
                    (gpKey ?: item.grandparentTitle?.trim()?.takeIf { it.isNotEmpty() })
                        .orEmpty()
                        .lowercase(Locale.ROOT)
                val composite = "${artistKey.length}:$artistKey:${albumTitle.lowercase(Locale.ROOT)}"
                if (albumKeys?.add(composite) == true) {
                    distinctAlbums++
                }
            }

            else -> Unit
        }
    }

    fun buildCounts(
        itemsSynced: Int,
        parentMeta: ParentMetadataResult,
        sectionCountHint: Int?,
    ): LibrarySectionCounts =
        when (sectionType) {
            LibrarySectionType.MOVIE,
            LibrarySectionType.PHOTO,
            LibrarySectionType.OTHER,
            -> LibrarySectionCounts(itemCount = itemsSynced, childCount = 0, leafCount = itemsSynced)

            LibrarySectionType.SHOW ->
                LibrarySectionCounts(
                    itemCount = maxOf(parentMeta.distinctParentCount, distinctParentKeys),
                    childCount = distinctSeasons,
                    leafCount = itemsSynced,
                )

            LibrarySectionType.ARTIST ->
                LibrarySectionCounts(
                    itemCount = maxOf(parentMeta.distinctParentCount, distinctParentKeys),
                    childCount = distinctAlbums,
                    leafCount = if (itemsSynced == 0 && sectionCountHint != null) sectionCountHint.coerceAtLeast(0) else itemsSynced,
                )
        }
}

internal fun deriveIncrementalSectionCounts(
    section: LibrarySectionInfo,
    existingSection: LibrarySectionRecord,
    stats: CachedSectionStatsRecord,
    trackedEmptyParentCount: Int? = null,
    coldStartEmptyBaseline: Int? = null,
): LibrarySectionCounts {
    fun hierarchicalItemCount(): Int =
        when {
            trackedEmptyParentCount != null -> stats.itemCount + trackedEmptyParentCount
            coldStartEmptyBaseline != null -> maxOf(existingSection.itemCount, stats.itemCount + coldStartEmptyBaseline)
            else -> maxOf(existingSection.itemCount, stats.itemCount)
        }
    return when (section.type) {
        LibrarySectionType.MOVIE,
        LibrarySectionType.PHOTO,
        LibrarySectionType.OTHER,
        -> LibrarySectionCounts(itemCount = stats.itemCount, childCount = 0, leafCount = stats.leafCount)

        LibrarySectionType.SHOW ->
            LibrarySectionCounts(
                itemCount = hierarchicalItemCount(),
                childCount = stats.childCount,
                leafCount = stats.leafCount,
            )

        LibrarySectionType.ARTIST -> {
            val sectionCountHint = section.count
            if (stats.leafCount == 0 && sectionCountHint != null) {
                LibrarySectionCounts(itemCount = 0, childCount = 0, leafCount = sectionCountHint.coerceAtLeast(0))
            } else {
                LibrarySectionCounts(
                    itemCount = hierarchicalItemCount(),
                    childCount = stats.childCount,
                    leafCount = stats.leafCount,
                )
            }
        }
    }
}

internal fun createDeepCountAccumulator(
    serverId: String,
    section: LibrarySectionInfo,
    parentMetadata: ParentMetadataResult,
    emptyParentTracker: EmptyParentTracker,
    isHierarchical: Boolean,
    fastHierarchyCounts: LibrarySectionCounts?,
): SectionCountAccumulator {
    val seedEmptyKeys =
        when {
            !isHierarchical || fastHierarchyCounts != null -> null
            parentMetadata.fetchSucceeded -> parentMetadata.parentKeys?.toMutableSet()
            else -> emptyParentTracker.copyKeys(serverId, section.sectionKey)
        }
    return SectionCountAccumulator(section.type, remainingEmptyKeys = seedEmptyKeys)
}

internal suspend fun finalizeDeepSectionCounts(
    serverId: String,
    section: LibrarySectionInfo,
    fastHierarchyCounts: LibrarySectionCounts?,
    itemsSynced: Int,
    parentMetadata: ParentMetadataResult,
    countAccumulator: SectionCountAccumulator,
    emptyParentTracker: EmptyParentTracker,
    findExistingSection: suspend () -> Either<MiruError, LibrarySectionRecord?>,
): Either<MiruError, LibrarySectionCounts> =
    either {
        if (fastHierarchyCounts != null) return@either fastHierarchyCounts
        val derived = countAccumulator.buildCounts(itemsSynced, parentMetadata, section.count)
        val isHierarchical = section.type == LibrarySectionType.SHOW || section.type == LibrarySectionType.ARTIST
        if (!isHierarchical) return@either derived
        val remainingEmptyKeys = countAccumulator.emptyKeysSnapshot()
        if (parentMetadata.fetchSucceeded) {
            emptyParentTracker.replace(serverId, section.sectionKey, remainingEmptyKeys)
            derived
        } else {
            if (remainingEmptyKeys != null) {
                emptyParentTracker.replace(serverId, section.sectionKey, remainingEmptyKeys)
            }
            val existingSection = findExistingSection().bind()
            val leafPlusTrackedEmpty =
                if (remainingEmptyKeys != null) {
                    countAccumulator.distinctParentKeys + remainingEmptyKeys.size
                } else {
                    derived.itemCount
                }
            val safeItemCount = maxOf(derived.itemCount, leafPlusTrackedEmpty, existingSection?.itemCount ?: 0)
            derived.copy(itemCount = safeItemCount)
        }
    }

internal suspend fun resolveIncrementalSectionStatsHelper(
    serverId: String,
    section: LibrarySectionInfo,
    existingSection: LibrarySectionRecord,
    remoteCounts: LibrarySectionCounts?,
    populatedParentKeys: Set<String>,
    coldStartEmptyBaseline: Int?,
    emptyParentTracker: EmptyParentTracker,
    summarizeMedia: suspend () -> Either<MiruError, Pair<Long, Long>>,
    summarizeStats: suspend () -> Either<MiruError, CachedSectionStatsRecord>,
): Either<MiruError, Triple<LibrarySectionCounts, Long, Long>> =
    either {
        if (remoteCounts != null) {
            val (sizeBytes, durationMs) = summarizeMedia().bind()
            Triple(remoteCounts, sizeBytes, durationMs)
        } else {
            val stats = summarizeStats().bind()
            val isHierarchical = section.type == LibrarySectionType.SHOW || section.type == LibrarySectionType.ARTIST
            val trackedEmptyCount =
                if (isHierarchical) {
                    emptyParentTracker.prunePopulatedAndGetCount(serverId, section.sectionKey, populatedParentKeys)
                } else {
                    null
                }
            val derivedCounts =
                deriveIncrementalSectionCounts(section, existingSection, stats, trackedEmptyCount, coldStartEmptyBaseline)
            Triple(derivedCounts, stats.totalSizeBytes, stats.totalDurationMs)
        }
    }
