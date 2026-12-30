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
import java.util.Collections
import java.util.Locale
import java.util.concurrent.atomic.AtomicReference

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
 * Lock-free bounded per-section memory of empty parent IDs (shows/artists with zero cached leaf
 * items) so incremental syncs on `!hasFastSectionCounts` servers distinguish newly added shows
 * from empty ones without blocking locks.
 */
internal class EmptyParentTracker(
    private val maxSections: Int = DEFAULT_MAX_SECTIONS,
    val maxKeysPerSection: Int = DEFAULT_MAX_KEYS_PER_SECTION,
) {
    private val stateRef = AtomicReference<Map<Pair<String, String>, Set<String>>>(emptyMap())

    fun hasSection(
        serverId: String,
        sectionKey: String,
    ): Boolean = (serverId to sectionKey) in stateRef.get()

    fun copyKeys(
        serverId: String,
        sectionKey: String,
    ): MutableSet<String>? = stateRef.get()[serverId to sectionKey]?.toMutableSet()

    fun invalidate(
        serverId: String,
        sectionKey: String,
    ) {
        replace(serverId, sectionKey, null)
    }

    fun replace(
        serverId: String,
        sectionKey: String,
        emptyKeys: Set<String>?,
    ) {
        val sectionId = serverId to sectionKey
        stateRef.updateAndGet { current ->
            val next = LinkedHashMap<Pair<String, String>, Set<String>>(current)
            next.remove(sectionId)
            if (emptyKeys != null && emptyKeys.size <= maxKeysPerSection) {
                next[sectionId] = Collections.unmodifiableSet(LinkedHashSet(emptyKeys))
            }
            val bounded =
                if (next.size > maxSections) {
                    val dropCount = next.size - maxSections
                    LinkedHashMap<Pair<String, String>, Set<String>>().apply {
                        next.entries.drop(dropCount).forEach { (k, v) -> put(k, v) }
                    }
                } else {
                    next
                }
            Collections.unmodifiableMap(bounded)
        }
    }

    fun prunePopulatedAndGetCount(
        serverId: String,
        sectionKey: String,
        populatedParentKeys: Set<String>,
    ): Int? {
        val sectionId = serverId to sectionKey
        while (true) {
            val current = stateRef.get()
            val tracked = current[sectionId] ?: return null
            if (populatedParentKeys.isEmpty() || populatedParentKeys.none { it in tracked }) {
                return tracked.size
            }
            val pruned = Collections.unmodifiableSet(tracked.filterTo(LinkedHashSet()) { it !in populatedParentKeys })
            val next = LinkedHashMap<Pair<String, String>, Set<String>>(current)
            next.remove(sectionId)
            next[sectionId] = pruned
            if (stateRef.compareAndSet(current, Collections.unmodifiableMap(next))) {
                return pruned.size
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_SECTIONS = 128
        const val DEFAULT_MAX_KEYS_PER_SECTION = 4_096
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
    resolvedUntrackedItemCount: Int? = null,
): LibrarySectionCounts {
    fun hierarchicalItemCount(): Int =
        when {
            trackedEmptyParentCount != null -> stats.itemCount + trackedEmptyParentCount
            resolvedUntrackedItemCount != null -> resolvedUntrackedItemCount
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

private suspend fun resolveUntrackedHierarchicalItemCount(
    existingItemCount: Int,
    beforeCachedItemCount: Int,
    afterCachedItemCount: Int,
    fetchParentCount: suspend () -> Either<MiruError, Int>,
): Int =
    when {
        existingItemCount <= beforeCachedItemCount -> afterCachedItemCount
        afterCachedItemCount <= beforeCachedItemCount -> existingItemCount
        else ->
            fetchParentCount().fold(
                ifLeft = { maxOf(existingItemCount, afterCachedItemCount) },
                ifRight = { remoteParentCount -> maxOf(remoteParentCount, afterCachedItemCount) },
            )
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

internal data class DeepSectionCountResolution(
    val counts: LibrarySectionCounts,
    val shouldUpdateEmptyParents: Boolean,
    val nextEmptyParentKeys: Set<String>?,
)

internal suspend fun finalizeDeepSectionCounts(
    fastHierarchyCounts: LibrarySectionCounts?,
    section: LibrarySectionInfo,
    itemsSynced: Int,
    parentMetadata: ParentMetadataResult,
    countAccumulator: SectionCountAccumulator,
    findExistingSection: suspend () -> Either<MiruError, LibrarySectionRecord?>,
): Either<MiruError, DeepSectionCountResolution> =
    either {
        if (fastHierarchyCounts != null) {
            return@either DeepSectionCountResolution(fastHierarchyCounts, shouldUpdateEmptyParents = false, nextEmptyParentKeys = null)
        }
        val derived = countAccumulator.buildCounts(itemsSynced, parentMetadata, section.count)
        val isHierarchical = section.type == LibrarySectionType.SHOW || section.type == LibrarySectionType.ARTIST
        if (!isHierarchical) {
            return@either DeepSectionCountResolution(derived, shouldUpdateEmptyParents = false, nextEmptyParentKeys = null)
        }
        val remainingEmptyKeys = countAccumulator.emptyKeysSnapshot()
        if (parentMetadata.fetchSucceeded) {
            DeepSectionCountResolution(derived, shouldUpdateEmptyParents = true, nextEmptyParentKeys = remainingEmptyKeys)
        } else {
            val existingSection = findExistingSection().bind()
            val leafPlusTrackedEmpty =
                if (remainingEmptyKeys != null) {
                    countAccumulator.distinctParentKeys + remainingEmptyKeys.size
                } else {
                    derived.itemCount
                }
            val safeItemCount = maxOf(derived.itemCount, leafPlusTrackedEmpty, existingSection?.itemCount ?: 0)
            DeepSectionCountResolution(
                counts = derived.copy(itemCount = safeItemCount),
                shouldUpdateEmptyParents = remainingEmptyKeys != null,
                nextEmptyParentKeys = remainingEmptyKeys,
            )
        }
    }

internal suspend fun resolveIncrementalSectionStatsHelper(
    serverId: String,
    section: LibrarySectionInfo,
    existingSection: LibrarySectionRecord,
    remoteCounts: LibrarySectionCounts?,
    populatedParentKeys: Set<String>,
    beforeCachedItemCount: Int?,
    emptyParentTracker: EmptyParentTracker,
    fetchParentCount: suspend () -> Either<MiruError, Int>,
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
            val isHintedEmptyArtist = section.type == LibrarySectionType.ARTIST && stats.leafCount == 0 && section.count != null
            val trackedEmptyCount =
                if (isHierarchical) {
                    emptyParentTracker.prunePopulatedAndGetCount(serverId, section.sectionKey, populatedParentKeys)
                } else {
                    null
                }
            val needsUntrackedResolution = trackedEmptyCount == null && isHierarchical && !isHintedEmptyArtist
            val resolvedUntrackedItemCount =
                if (needsUntrackedResolution && beforeCachedItemCount != null) {
                    resolveUntrackedHierarchicalItemCount(
                        existingSection.itemCount,
                        beforeCachedItemCount,
                        stats.itemCount,
                        fetchParentCount,
                    )
                } else {
                    null
                }
            val derivedCounts =
                deriveIncrementalSectionCounts(section, existingSection, stats, trackedEmptyCount, resolvedUntrackedItemCount)
            Triple(derivedCounts, stats.totalSizeBytes, stats.totalDurationMs)
        }
    }
