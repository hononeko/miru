package app.hononeko.miru.library.collector

import app.hononeko.miru.adapter.LibraryCatalogCapability
import app.hononeko.miru.adapter.LibraryItemInfo
import app.hononeko.miru.adapter.LibraryItemType
import app.hononeko.miru.adapter.LibrarySectionCounts
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.LibrarySectionType
import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.MediaUserLibraryAccess
import app.hononeko.miru.domain.MediaProviderGuid
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamFailureReason
import app.hononeko.miru.domain.logging.kv
import app.hononeko.miru.persistence.model.CachedSectionStatsRecord
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaItemEnrichedMetadataRecord
import app.hononeko.miru.persistence.model.MediaItemTechRecord
import app.hononeko.miru.persistence.model.UserLibraryAccessRecord
import app.hononeko.miru.persistence.repository.MediaGraphReadRepository
import app.hononeko.miru.webhook.WebhookEvent
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.CompletableDeferred
import org.slf4j.Logger
import java.util.Locale
import app.hononeko.miru.library.LibraryNormalizer
import app.hononeko.miru.library.LibrarySyncMode
import app.hononeko.miru.library.LibrarySyncSummary

private const val CACHE_MILLIS_PER_SECOND = 1_000L
private const val MAX_ADDED_ITEM_TITLES = 25
internal const val DEFAULT_MAX_PARENT_METADATA_ENTRIES = 16_384
internal const val MAX_CONSECUTIVE_EMPTY_CURSOR_PAGES = 16

/**
 * Thread-safe bounded queue of dirty library sections awaiting incremental timeline sync.
 *
 * - Bounds memory strictly to [maxPendingSections]: if distinct pending sections would exceed the
 *   bound, coalesces cleanly into `allSections = true` so no section change is silently dropped.
 * - Supports [requeue] when a timeline sync fails or is deferred during backoff so failed sections
 *   are retried once backoff expires instead of being lost after draining.
 */
internal class DirtySectionTracker(
    private val maxPendingSections: Int = DEFAULT_MAX_PENDING_SECTIONS,
) {
    init {
        require(maxPendingSections > 0) { "maxPendingSections must be positive" }
    }

    data class PendingBatch(
        val allSections: Boolean,
        val sectionKeys: Set<String>,
    ) {
        val isEmpty: Boolean
            get() = !allSections && sectionKeys.isEmpty()
    }

    private val lock = Any()
    private var pendingAllSections = false
    private val pendingSectionKeys = linkedSetOf<String>()

    fun record(sectionKey: String?) {
        synchronized(lock) {
            if (pendingAllSections) return
            if (sectionKey == null) {
                pendingAllSections = true
                pendingSectionKeys.clear()
                return
            }
            if (sectionKey in pendingSectionKeys) return
            if (pendingSectionKeys.size >= maxPendingSections) {
                pendingAllSections = true
                pendingSectionKeys.clear()
            } else {
                pendingSectionKeys += sectionKey
            }
        }
    }

    fun requeue(
        allSections: Boolean,
        sectionKeys: Set<String>,
    ) {
        synchronized(lock) {
            if (pendingAllSections || allSections) {
                pendingAllSections = true
                pendingSectionKeys.clear()
                return
            }
            for (key in sectionKeys) {
                if (key in pendingSectionKeys) continue
                if (pendingSectionKeys.size >= maxPendingSections) {
                    pendingAllSections = true
                    pendingSectionKeys.clear()
                    return
                }
                pendingSectionKeys += key
            }
        }
    }

    fun hasPending(): Boolean =
        synchronized(lock) {
            pendingAllSections || pendingSectionKeys.isNotEmpty()
        }

    fun drain(): PendingBatch =
        synchronized(lock) {
            val all = pendingAllSections
            val keys = pendingSectionKeys.toSet()
            pendingAllSections = false
            pendingSectionKeys.clear()
            PendingBatch(allSections = all, sectionKeys = keys)
        }

    fun pendingCount(): Int = synchronized(lock) { pendingSectionKeys.size }

    fun isAllSectionsPending(): Boolean = synchronized(lock) { pendingAllSections }

    companion object {
        const val DEFAULT_MAX_PENDING_SECTIONS = 128
    }
}

internal enum class ActiveCatalogSync {
    NONE,
    FAST,
    DEEP,
}

/**
 * Coordinates mutually-exclusive catalog syncs on a single server while allowing concurrent manual
 * or timeline triggers to fail-fast or coalesce whenever a multi-minute deep sync is already active.
 */
internal class CatalogSyncCoordinator(
    private val dirtyTracker: DirtySectionTracker,
) {
    private sealed interface LockAttempt {
        data object Acquired : LockAttempt

        data class Wait(
            val done: CompletableDeferred<Unit>,
        ) : LockAttempt

        data object DeepActive : LockAttempt
    }

    private val lock = Any()
    private var activeSync: ActiveCatalogSync = ActiveCatalogSync.NONE
    private var activeSyncDone: CompletableDeferred<Unit>? = null
    private var deferredTimelineAfterDeepSync: Boolean = false

    @Volatile
    var timelineWakeupCallback: (() -> Unit)? = null

    fun isDeepSyncActive(): Boolean = synchronized(lock) { activeSync == ActiveCatalogSync.DEEP }

    fun promoteToDeep() {
        synchronized(lock) {
            if (activeSync != ActiveCatalogSync.NONE) {
                activeSync = ActiveCatalogSync.DEEP
            }
        }
    }

    fun markDeferredTimelineAfterDeepSync() {
        val wakeImmediately =
            synchronized(lock) {
                if (activeSync == ActiveCatalogSync.DEEP) {
                    deferredTimelineAfterDeepSync = true
                    false
                } else {
                    true
                }
            }
        if (wakeImmediately) {
            timelineWakeupCallback?.invoke()
        }
    }

    fun deferTimelineDuringDeepSync(sectionKeyFilter: String?) {
        dirtyTracker.record(sectionKeyFilter)
        markDeferredTimelineAfterDeepSync()
    }

    suspend fun <T> withLock(
        initialMode: ActiveCatalogSync,
        onDeepActive: (() -> T)? = null,
        block: suspend () -> T,
    ): T {
        while (true) {
            val attempt: LockAttempt =
                synchronized(lock) {
                    val activeDone = activeSyncDone
                    when {
                        activeSync == ActiveCatalogSync.DEEP && onDeepActive != null -> LockAttempt.DeepActive
                        activeSync == ActiveCatalogSync.NONE || activeDone == null -> {
                            activeSync = initialMode
                            activeSyncDone = CompletableDeferred()
                            LockAttempt.Acquired
                        }
                        else -> LockAttempt.Wait(activeDone)
                    }
                }
            when (attempt) {
                LockAttempt.DeepActive -> {
                    val fallback = onDeepActive ?: continue
                    return fallback()
                }
                is LockAttempt.Wait -> attempt.done.await()
                LockAttempt.Acquired -> {
                    return try {
                        block()
                    } finally {
                        release()
                    }
                }
            }
        }
    }

    private fun release() {
        var doneToComplete: CompletableDeferred<Unit>? = null
        var shouldWakeTimeline = false
        synchronized(lock) {
            val wasDeep = activeSync == ActiveCatalogSync.DEEP
            activeSync = ActiveCatalogSync.NONE
            doneToComplete = activeSyncDone
            activeSyncDone = null
            if (wasDeep && deferredTimelineAfterDeepSync) {
                deferredTimelineAfterDeepSync = false
                shouldWakeTimeline = true
            }
        }
        doneToComplete?.complete(Unit)
        if (shouldWakeTimeline) {
            timelineWakeupCallback?.invoke()
        }
    }
}

/**
 * Compact open-addressed 128-bit fingerprint set for cross-page rating-key deduplication during
 * deep library scans without retaining O(N) heap `String` objects or boxed hash-map entries.
 */
internal class CompactRatingKeySet(
    initialCapacity: Int = DEFAULT_INITIAL_CAPACITY,
) {
    private var hiTable: LongArray
    private var loTable: LongArray
    private var used: BooleanArray
    private var mask: Int
    private var size: Int = 0
    private var resizeThreshold: Int

    init {
        val cap = tableSizeFor(initialCapacity)
        hiTable = LongArray(cap)
        loTable = LongArray(cap)
        used = BooleanArray(cap)
        mask = cap - 1
        resizeThreshold = (cap * 2) / 3
    }

    fun add(key: String): Boolean {
        val hi = hashForward64(key)
        val lo = hashReverse64(key)
        if (size >= resizeThreshold && hiTable.size < MAX_TABLE_CAPACITY) {
            rehash()
        }
        return insert(hi, lo)
    }

    private fun insert(
        hi: Long,
        lo: Long,
    ): Boolean {
        var slot = (hi xor lo).toInt() and mask
        var probed = 0
        while (used[slot]) {
            if (hiTable[slot] == hi && loTable[slot] == lo) return false
            probed++
            if (probed >= used.size) return true
            slot = (slot + 1) and mask
        }
        used[slot] = true
        hiTable[slot] = hi
        loTable[slot] = lo
        size++
        return true
    }

    private fun rehash() {
        val oldHi = hiTable
        val oldLo = loTable
        val oldUsed = used
        val newCap = oldHi.size shl 1
        hiTable = LongArray(newCap)
        loTable = LongArray(newCap)
        used = BooleanArray(newCap)
        mask = newCap - 1
        resizeThreshold = (newCap * 2) / 3
        size = 0
        for (i in oldUsed.indices) {
            if (oldUsed[i]) {
                insert(oldHi[i], oldLo[i])
            }
        }
    }

    private companion object {
        const val DEFAULT_INITIAL_CAPACITY = 64
        const val MIN_TABLE_CAPACITY = 16
        const val MAX_TABLE_CAPACITY = 1 shl 28

        val FNV_OFFSET_HI: Long = 0xcbf29ce484222325uL.toLong()
        const val FNV_PRIME_HI: Long = 0x100000001b3L
        val FNV_OFFSET_LO: Long = 0x6c62272e07bb0142uL.toLong()
        val FNV_PRIME_LO: Long = 0x9e3779b97f4a7c15uL.toLong()
        val MIX_MUL_1: Long = 0xbf58476d1ce4e5b9uL.toLong()
        val MIX_MUL_2: Long = 0x94d049bb133111ebuL.toLong()

        fun tableSizeFor(requested: Int): Int {
            val target = requested.coerceIn(MIN_TABLE_CAPACITY, MAX_TABLE_CAPACITY)
            val highBit = Integer.highestOneBit(target - 1)
            val pow2 = if (highBit <= 0) MIN_TABLE_CAPACITY else highBit shl 1
            return pow2.coerceIn(MIN_TABLE_CAPACITY, MAX_TABLE_CAPACITY)
        }

        fun hashForward64(key: String): Long {
            var h = FNV_OFFSET_HI xor key.length.toLong()
            for (i in 0 until key.length) {
                h = (h xor key[i].code.toLong()) * FNV_PRIME_HI
            }
            return mix64(h)
        }

        fun hashReverse64(key: String): Long {
            var h = FNV_OFFSET_LO xor (key.length.toLong() shl 32)
            for (i in key.length - 1 downTo 0) {
                h = (h xor key[i].code.toLong()) * FNV_PRIME_LO
            }
            return mix64(h)
        }

        fun mix64(value: Long): Long {
            var x = value
            x = (x xor (x ushr 30)) * MIX_MUL_1
            x = (x xor (x ushr 27)) * MIX_MUL_2
            return x xor (x ushr 31)
        }
    }
}

internal data class ShowEnrichedMetadata(
    val genres: List<String>,
    val directors: List<String>,
    val cast: List<String>,
    val studio: String?,
    val providerGuid: String? = null,
    val externalGuids: List<String> = emptyList(),
)

internal data class ParentMetadataResult(
    val metadataByKey: Map<String, ShowEnrichedMetadata>,
    val distinctParentCount: Int,
    val fetchSucceeded: Boolean,
) {
    companion object {
        val EMPTY = ParentMetadataResult(metadataByKey = emptyMap(), distinctParentCount = 0, fetchSucceeded = true)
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

    fun record(item: LibraryItemInfo) {
        val gpKey = item.grandparentRatingKey?.trim()?.takeIf { it.isNotEmpty() }
        if (gpKey != null && parentKeys?.add(gpKey) == true) {
            distinctParentKeys++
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
): LibrarySectionCounts =
    when (section.type) {
        LibrarySectionType.MOVIE,
        LibrarySectionType.PHOTO,
        LibrarySectionType.OTHER,
        -> LibrarySectionCounts(itemCount = stats.itemCount, childCount = 0, leafCount = stats.leafCount)

        LibrarySectionType.SHOW ->
            LibrarySectionCounts(
                itemCount = maxOf(existingSection.itemCount, stats.itemCount),
                childCount = stats.childCount,
                leafCount = stats.leafCount,
            )

        LibrarySectionType.ARTIST -> {
            val sectionCountHint = section.count
            if (stats.leafCount == 0 && sectionCountHint != null) {
                LibrarySectionCounts(itemCount = 0, childCount = 0, leafCount = sectionCountHint.coerceAtLeast(0))
            } else {
                LibrarySectionCounts(
                    itemCount = maxOf(existingSection.itemCount, stats.itemCount),
                    childCount = stats.childCount,
                    leafCount = stats.leafCount,
                )
            }
        }
    }

internal fun LibraryItemInfo.hasEnrichedFields(): Boolean =
    genres.isNotEmpty() || directors.isNotEmpty() || cast.isNotEmpty() || !studio.isNullOrBlank()

internal fun LibraryItemInfo.mergeShowMetadata(showMeta: ShowEnrichedMetadata?): LibraryItemInfo {
    if (showMeta == null) return this
    val mergedGrandparentGuids =
        MediaProviderGuid.normalizeAll(
            buildList(grandparentExternalGuids.size + showMeta.externalGuids.size + 2) {
                addAll(grandparentExternalGuids)
                addAll(showMeta.externalGuids)
                grandparentProviderGuid?.let(::add)
                showMeta.providerGuid?.let(::add)
            },
        )
    val mergedPrimaryGuid =
        grandparentProviderGuid?.trim()?.takeIf { it.isNotEmpty() }
            ?: showMeta.providerGuid?.trim()?.takeIf { it.isNotEmpty() }
            ?: MediaProviderGuid.selectPrimary(mergedGrandparentGuids)
    return copy(
        genres = genres.ifEmpty { showMeta.genres },
        directors = directors.ifEmpty { showMeta.directors },
        cast = cast.ifEmpty { showMeta.cast },
        studio = studio?.trim()?.takeIf { it.isNotEmpty() } ?: showMeta.studio,
        grandparentProviderGuid = mergedPrimaryGuid,
        grandparentExternalGuids = mergedGrandparentGuids,
    )
}

internal fun LibraryItemInfo.toCacheRecord(
    serverId: String,
    sectionKey: String,
    nowMs: Long,
    markMetadataSynced: Boolean,
): MediaItemCacheRecord =
    MediaItemCacheRecord(
        serverId = serverId,
        ratingKey = ratingKey,
        sectionKey = sectionKey,
        mediaType = mediaType.name.lowercase(),
        title = title,
        parentTitle = parentTitle,
        grandparentTitle = grandparentTitle,
        year = year,
        thumbPath = thumbPath,
        durationMs = durationMs,
        tech =
            MediaItemTechRecord(
                fileSizeBytes = fileSizeBytes,
                videoResolution = videoResolution,
                videoCodec = videoCodec,
                audioCodec = audioCodec,
            ),
        addedAtMs = addedAtEpochSeconds?.let { it * CACHE_MILLIS_PER_SECOND } ?: nowMs,
        updatedAtMs = nowMs,
        grandparentRatingKey = grandparentRatingKey,
        genres = genres,
        directors = directors,
        cast = cast,
        studio = studio,
        metadataSyncedAtMs = if (markMetadataSynced) nowMs else null,
        providerGuid = providerGuid,
        externalGuids = externalGuids,
        grandparentProviderGuid = grandparentProviderGuid,
        grandparentExternalGuids = grandparentExternalGuids,
        parentIndex = parentIndex,
        mediaIndex = index,
    )

internal fun leafLibraryItemType(sectionType: LibrarySectionType): LibraryItemType? =
    when (sectionType) {
        LibrarySectionType.SHOW -> LibraryItemType.EPISODE
        LibrarySectionType.ARTIST -> LibraryItemType.TRACK
        LibrarySectionType.MOVIE,
        LibrarySectionType.PHOTO,
        LibrarySectionType.OTHER,
        -> null
    }

internal fun accumulateHistograms(
    sectionType: LibrarySectionType,
    item: LibraryItemInfo,
    byResolution: MutableMap<String, Int>,
    byVideoCodec: MutableMap<String, Int>,
    byAudioCodec: MutableMap<String, Int>,
) {
    when (sectionType) {
        LibrarySectionType.ARTIST -> {
            if (!item.videoResolution.isNullOrBlank()) {
                val res = LibraryNormalizer.normalizeResolution(item.videoResolution)
                byResolution[res] = (byResolution[res] ?: 0) + 1
            }
            if (!item.videoCodec.isNullOrBlank()) {
                val vCodec = LibraryNormalizer.normalizeCodec(item.videoCodec)
                byVideoCodec[vCodec] = (byVideoCodec[vCodec] ?: 0) + 1
            }
            val aCodec = LibraryNormalizer.normalizeCodec(item.audioCodec)
            byAudioCodec[aCodec] = (byAudioCodec[aCodec] ?: 0) + 1
        }

        LibrarySectionType.PHOTO -> Unit

        LibrarySectionType.MOVIE,
        LibrarySectionType.SHOW,
        LibrarySectionType.OTHER,
        -> {
            val res = LibraryNormalizer.normalizeResolution(item.videoResolution)
            byResolution[res] = (byResolution[res] ?: 0) + 1

            val vCodec = LibraryNormalizer.normalizeCodec(item.videoCodec)
            byVideoCodec[vCodec] = (byVideoCodec[vCodec] ?: 0) + 1

            val aCodec = LibraryNormalizer.normalizeCodec(item.audioCodec)
            byAudioCodec[aCodec] = (byAudioCodec[aCodec] ?: 0) + 1
        }
    }
}

internal suspend fun fetchSectionParentMetadata(
    catalog: LibraryCatalogCapability,
    sectionKey: String,
    parentItemType: LibraryItemType,
    pageSize: Int,
    logger: Logger,
    provider: String = "media_server",
    maxEntries: Int = DEFAULT_MAX_PARENT_METADATA_ENTRIES,
    maxConsecutiveEmptyPages: Int = MAX_CONSECUTIVE_EMPTY_CURSOR_PAGES,
): ParentMetadataResult {
    val result = LinkedHashMap<String, ShowEnrichedMetadata>()
    val seenParentKeys = CompactRatingKeySet()
    val cursorTracker = LibraryCursorTracker(provider = provider, maxConsecutiveEmptyPages = maxConsecutiveEmptyPages)
    val stringPool = HashMap<String, String>()
    fun dedup(value: String): String = stringPool.getOrPut(value) { value }
    fun dedupList(values: List<String>): List<String> =
        if (values.isEmpty()) emptyList() else values.map(::dedup)

    var distinctParentCount = 0
    var capWarned = false
    var cursor: String? = null
    while (true) {
        val page =
            catalog
                .fetchLibraryItemsPage(
                    sectionKey = sectionKey,
                    cursor = cursor,
                    size = pageSize,
                    itemType = parentItemType,
                ).fold(
                    ifLeft = { error ->
                        logger.warn(
                            "Parent {} metadata fetch failed for section {} ({}); continuing leaf sync without inherited parent metadata",
                            parentItemType.name.lowercase(),
                            kv("sectionKey", sectionKey),
                            error.message,
                        )
                        return ParentMetadataResult(
                            metadataByKey = result,
                            distinctParentCount = distinctParentCount,
                            fetchSucceeded = false,
                        )
                    },
                    ifRight = { it },
                )
        val items = page.items
        for (item in items) {
            val key = item.ratingKey.trim()
            if (key.isEmpty()) continue
            if (seenParentKeys.add(key)) {
                distinctParentCount++
            }
            val showGuids =
                MediaProviderGuid.normalizeAll(
                    item.externalGuids + listOfNotNull(item.providerGuid),
                )
            val showGuid =
                MediaProviderGuid.selectPrimary(showGuids)
                    ?: item.providerGuid?.trim()?.takeIf { it.isNotEmpty() }
            val hasShowGuids = showGuid != null || showGuids.isNotEmpty()
            if (!item.hasEnrichedFields() && !hasShowGuids) continue
            if (key !in result && result.size >= maxEntries) {
                if (!capWarned) {
                    capWarned = true
                    logger.warn(
                        "Parent {} metadata cache reached cap ({}) for section {}; skipping remaining parent entries",
                        parentItemType.name.lowercase(),
                        maxEntries,
                        kv("sectionKey", sectionKey),
                    )
                }
                continue
            }
            result[key] =
                ShowEnrichedMetadata(
                    genres = dedupList(item.genres),
                    directors = dedupList(item.directors),
                    cast = dedupList(item.cast),
                    studio = item.studio?.trim()?.takeIf { it.isNotEmpty() }?.let(::dedup),
                    providerGuid = showGuid?.let(::dedup),
                    externalGuids = dedupList(showGuids),
                )
        }
        val nextCursor =
            cursorTracker.nextCursor(rawNextCursor = page.nextCursor, pageWasEmpty = items.isEmpty()).fold(
                ifLeft = { error ->
                    logger.warn(
                        "Parent {} metadata pagination aborted for section {} ({}); continuing leaf sync with partial parent metadata",
                        parentItemType.name.lowercase(),
                        kv("sectionKey", sectionKey),
                        error.message,
                    )
                    return ParentMetadataResult(
                        metadataByKey = result,
                        distinctParentCount = distinctParentCount,
                        fetchSucceeded = false,
                    )
                },
                ifRight = { it },
            ) ?: break
        cursor = nextCursor
    }
    return ParentMetadataResult(
        metadataByKey = result,
        distinctParentCount = distinctParentCount,
        fetchSucceeded = true,
    )
}

internal suspend fun loadInheritedShowMetadata(
    mediaGraphReadRepository: MediaGraphReadRepository,
    serverId: String,
    sectionType: LibrarySectionType,
    items: List<LibraryItemInfo>,
): Map<Pair<String, String>, MediaItemEnrichedMetadataRecord> {
    if (sectionType != LibrarySectionType.SHOW) return emptyMap()
    val missingShowKeys =
        items
            .mapNotNull { item ->
                if (item.genres.isNotEmpty() && !item.studio.isNullOrBlank() && item.grandparentExternalGuids.isNotEmpty()) {
                    return@mapNotNull null
                }
                item.grandparentRatingKey?.trim()?.takeIf { it.isNotEmpty() }?.let { serverId to it }
            }.toSet()
    if (missingShowKeys.isEmpty()) return emptyMap()
    return mediaGraphReadRepository.findShowEnrichedMetadata(missingShowKeys).getOrNull().orEmpty()
}

internal fun buildIncrementalPageItems(
    serverId: String,
    section: LibrarySectionInfo,
    items: List<LibraryItemInfo>,
    seenKeys: MutableSet<String>,
    inheritedShowMetadata: Map<Pair<String, String>, MediaItemEnrichedMetadataRecord>,
    nowMs: Long,
): List<Pair<LibraryItemInfo, MediaItemCacheRecord>> {
    val uniquePageItems = ArrayList<Pair<LibraryItemInfo, MediaItemCacheRecord>>(items.size)
    for (item in items) {
        if (item.ratingKey.isBlank() || !seenKeys.add(item.ratingKey)) continue
        val gpKey = item.grandparentRatingKey?.trim()?.takeIf { it.isNotEmpty() }
        val showMeta =
            gpKey?.let { inheritedShowMetadata[serverId to it] }?.let { rec ->
                ShowEnrichedMetadata(
                    genres = rec.genres,
                    directors = rec.directors,
                    cast = rec.cast,
                    studio = rec.studio,
                    providerGuid = rec.providerGuid,
                    externalGuids = rec.externalGuids,
                )
            }
        val enrichedItem = item.mergeShowMetadata(showMeta)
        val markSynced =
            if (section.type == LibrarySectionType.SHOW) {
                enrichedItem.genres.isNotEmpty() || !enrichedItem.studio.isNullOrBlank()
            } else {
                enrichedItem.hasEnrichedFields()
            }
        val cacheRecord =
            enrichedItem.toCacheRecord(
                serverId = serverId,
                sectionKey = section.sectionKey,
                nowMs = nowMs,
                markMetadataSynced = markSynced,
            )
        uniquePageItems += enrichedItem to cacheRecord
    }
    return uniquePageItems
}

internal suspend fun fetchSectionCounts(
    catalog: LibraryCatalogCapability,
    section: LibrarySectionInfo,
): Either<MiruError, LibrarySectionCounts> = catalog.fetchSectionCounts(section)

internal fun buildUserLibraryAccessRecords(
    serverId: String,
    entries: List<MediaUserLibraryAccess>,
    nowMs: Long,
): List<UserLibraryAccessRecord> =
    entries.mapNotNull { entry ->
        val externalUserId = entry.externalUserId.trim()
        if (externalUserId.isEmpty()) {
            null
        } else {
            UserLibraryAccessRecord(
                serverId = serverId,
                externalUserId = externalUserId,
                allLibraries = entry.allLibraries,
                sectionKeys = if (entry.allLibraries) emptySet() else entry.sectionKeys,
                updatedAtMs = nowMs,
            )
        }
    }

/**
 * Streaming, strictly-bounded aggregator for newly added library items during deep and incremental
 * scans. Groups items incrementally by `(mediaType, grandparentTitle ?: ratingKey)` without
 * retaining [LibraryItemInfo] lists in memory, capping both per-group title samples
 * ([MAX_ADDED_ITEM_TITLES]) and total distinct groups ([maxGroups]).
 */
internal class BoundedNewlyAddedAggregator(
    val maxGroups: Int = DEFAULT_MAX_GROUPS,
) {
    init {
        require(maxGroups > 0) { "maxGroups must be positive" }
    }

    private class GroupAccumulator(
        val mediaType: MediaType,
        val firstRatingKey: String,
        val firstTitle: String,
        val grandparentTitle: String?,
        val year: Int?,
        val videoResolution: String?,
    ) {
        var addedCount: Int = 0
        val itemTitles: ArrayList<String> = ArrayList()
        private var seenParent: String? = null
        private var multipleParents: Boolean = false

        val uniformParent: String?
            get() = if (multipleParents) null else seenParent

        fun record(item: LibraryItemInfo) {
            addedCount++
            if (item.title.isNotBlank() && itemTitles.size < MAX_ADDED_ITEM_TITLES) {
                itemTitles += item.title
            }
            val normalizedParent = item.parentTitle?.trim()?.takeIf { it.isNotEmpty() } ?: return
            if (multipleParents) return
            val current = seenParent
            if (current == null) {
                seenParent = normalizedParent
            } else if (current != normalizedParent) {
                multipleParents = true
                seenParent = null
            }
        }
    }

    private val groups = LinkedHashMap<Pair<MediaType, String>, GroupAccumulator>()

    var totalRecordedItems: Int = 0
        private set

    var omittedItemCount: Int = 0
        private set

    val groupCount: Int
        get() = groups.size

    fun isEmpty(): Boolean = groups.isEmpty()

    fun record(item: LibraryItemInfo) {
        totalRecordedItems++
        val groupName = item.grandparentTitle?.trim()?.takeIf { it.isNotEmpty() } ?: item.ratingKey
        val key = item.mediaType to groupName
        val existing = groups[key]
        if (existing != null) {
            existing.record(item)
            return
        }
        if (groups.size >= maxGroups) {
            omittedItemCount++
            return
        }
        val created =
            GroupAccumulator(
                mediaType = item.mediaType,
                firstRatingKey = item.ratingKey,
                firstTitle = item.title,
                grandparentTitle = item.grandparentTitle,
                year = item.year,
                videoResolution = item.videoResolution,
            )
        created.record(item)
        groups[key] = created
    }

    fun buildEvents(
        serverId: String,
        section: LibrarySectionInfo,
        timestampMs: Long,
    ): List<WebhookEvent.LibraryItemAdded> {
        if (groups.isEmpty()) return emptyList()
        return groups.values.map { group ->
            WebhookEvent.LibraryItemAdded(
                serverId = serverId,
                sectionKey = section.sectionKey,
                sectionTitle = section.title,
                mediaType = group.mediaType.name.lowercase(),
                ratingKey = group.firstRatingKey,
                title = group.firstTitle,
                grandparentTitle = group.grandparentTitle,
                parentTitle = group.uniformParent,
                year = group.year,
                videoResolution = group.videoResolution,
                addedCount = group.addedCount,
                itemTitles = group.itemTitles.ifEmpty { listOf(group.firstTitle) },
                timestampMs = timestampMs,
            )
        }
    }

    companion object {
        const val DEFAULT_MAX_GROUPS = 256
    }
}

internal suspend fun resolveTargetLibrarySections(
    catalog: LibraryCatalogCapability,
    serverId: String,
    sectionKeyFilter: String?,
    sectionKeysFilter: Set<String>?,
    allowSkipDisabledSectionFilter: Boolean,
    excludedSectionsProvider: suspend (String) -> Set<String>,
    featurePolicy: MediaFeaturePolicy,
): Either<MiruError, List<LibrarySectionInfo>> =
    either {
        val normalizedFilter = sectionKeyFilter?.trim()?.takeIf { it.isNotEmpty() }
        val excludedKeys = excludedSectionsProvider(serverId)
        if (normalizedFilter != null && normalizedFilter in excludedKeys) {
            raise(MiruError.Conflict("Library section '$normalizedFilter' is excluded from syncing"))
        }
        val allSections = catalog.fetchLibrarySections().bind()
        val nonExcluded =
            if (excludedKeys.isEmpty()) {
                allSections
            } else {
                allSections.filterNot { it.sectionKey in excludedKeys }
            }
        when {
            normalizedFilter != null -> {
                val matched = nonExcluded.filter { it.sectionKey == normalizedFilter }
                ensure(matched.isNotEmpty()) {
                    MiruError.NotFound(resource = "Library section", id = normalizedFilter)
                }
                val enabled = matched.filter { featurePolicy.isLibrarySectionEnabled(it.type) }
                if (enabled.isEmpty()) {
                    if (allowSkipDisabledSectionFilter) {
                        return@either emptyList()
                    }
                    raise(
                        MiruError.Conflict(
                            "Music is disabled (ENABLE_MUSIC=false); library section '$normalizedFilter' cannot be synced",
                        ),
                    )
                }
                enabled
            }
            sectionKeysFilter != null ->
                nonExcluded.filter { it.sectionKey in sectionKeysFilter && featurePolicy.isLibrarySectionEnabled(it.type) }
            else -> nonExcluded.filter { featurePolicy.isLibrarySectionEnabled(it.type) }
        }
    }

internal fun isNotConfiguredSyncError(error: MiruError): Boolean =
    error is MiruError.UpstreamUnavailable && error.reason == UpstreamFailureReason.NOT_CONFIGURED

internal fun emptyLibrarySyncSummary(
    mode: LibrarySyncMode,
    syncedAtMs: Long,
): LibrarySyncSummary =
    LibrarySyncSummary(
        mode = mode,
        syncedSections = 0,
        failedSections = 0,
        totalItemsSynced = 0,
        snapshotsCreated = 0,
        prunedItems = 0,
        syncedAtMs = syncedAtMs,
    )

internal fun computeTimelineFailureBackoffMs(consecutiveFailures: Int): Long {
    val shift = minOf((consecutiveFailures - 1).coerceAtLeast(0), MAX_TIMELINE_BACKOFF_SHIFT)
    return minOf(MAX_TIMELINE_FAILURE_BACKOFF_MS, BASE_TIMELINE_FAILURE_BACKOFF_MS shl shift)
}

private const val BASE_TIMELINE_FAILURE_BACKOFF_MS = 30_000L
private const val MAX_TIMELINE_FAILURE_BACKOFF_MS = 300_000L
private const val MAX_TIMELINE_BACKOFF_SHIFT = 4

internal fun buildLibraryItemAddedEvents(
    serverId: String,
    section: LibrarySectionInfo,
    newlyAdded: List<LibraryItemInfo>,
    timestampMs: Long,
    maxGroups: Int = BoundedNewlyAddedAggregator.DEFAULT_MAX_GROUPS,
): List<WebhookEvent.LibraryItemAdded> {
    if (newlyAdded.isEmpty()) return emptyList()
    val aggregator = BoundedNewlyAddedAggregator(maxGroups = maxGroups)
    newlyAdded.forEach(aggregator::record)
    return aggregator.buildEvents(serverId = serverId, section = section, timestampMs = timestampMs)
}
