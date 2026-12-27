package app.hononeko.miru.library

import app.hononeko.miru.adapter.LibraryCatalogCapability
import app.hononeko.miru.adapter.LibraryItemInfo
import app.hononeko.miru.adapter.LibraryItemType
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.LibrarySectionType
import app.hononeko.miru.adapter.MediaUserLibraryAccess
import app.hononeko.miru.domain.MediaProviderGuid
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.logging.kv
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaItemEnrichedMetadataRecord
import app.hononeko.miru.persistence.model.MediaItemTechRecord
import app.hononeko.miru.persistence.model.UserLibraryAccessRecord
import app.hononeko.miru.persistence.repository.MediaGraphReadRepository
import app.hononeko.miru.webhook.WebhookEvent
import arrow.core.Either
import arrow.core.raise.either
import org.slf4j.Logger

private const val CACHE_MILLIS_PER_SECOND = 1_000L
private const val MAX_ADDED_ITEM_TITLES = 25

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
): Map<String, ShowEnrichedMetadata> {
    val result = LinkedHashMap<String, ShowEnrichedMetadata>()
    var start = 0
    while (true) {
        val page =
            catalog
                .fetchLibraryItems(
                    sectionKey = sectionKey,
                    start = start,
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
                        return result
                    },
                    ifRight = { it },
                )
        val items = page.items
        if (items.isEmpty()) break
        for (item in items) {
            val key = item.ratingKey.trim()
            val showGuids =
                MediaProviderGuid.normalizeAll(
                    item.externalGuids + listOfNotNull(item.providerGuid),
                )
            val showGuid =
                MediaProviderGuid.selectPrimary(showGuids)
                    ?: item.providerGuid?.trim()?.takeIf { it.isNotEmpty() }
            val hasShowGuids = showGuid != null || showGuids.isNotEmpty()
            if (key.isEmpty() || (!item.hasEnrichedFields() && !hasShowGuids)) continue
            result[key] =
                ShowEnrichedMetadata(
                    genres = item.genres,
                    directors = item.directors,
                    cast = item.cast,
                    studio = item.studio?.trim()?.takeIf { it.isNotEmpty() },
                    providerGuid = showGuid,
                    externalGuids = showGuids,
                )
        }
        val nextStart = start + items.size
        if (nextStart >= page.totalSize) break
        start = nextStart
    }
    return result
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

internal data class SectionCounts(
    val itemCount: Int,
    val childCount: Int,
    val leafCount: Int,
) {
    val isNonEmpty: Boolean
        get() = itemCount > 0 || childCount > 0 || leafCount > 0
}

internal suspend fun fetchSectionCounts(
    catalog: LibraryCatalogCapability,
    section: LibrarySectionInfo,
): Either<MiruError, SectionCounts> =
    either {
        when (section.type) {
            LibrarySectionType.MOVIE,
            LibrarySectionType.PHOTO,
            LibrarySectionType.OTHER,
            -> {
                val count = catalog.fetchLibraryCount(section.sectionKey).bind()
                SectionCounts(itemCount = count, childCount = 0, leafCount = count)
            }

            LibrarySectionType.SHOW -> {
                val shows = catalog.fetchLibraryCount(section.sectionKey, itemType = LibraryItemType.SHOW).bind()
                val seasons = catalog.fetchLibraryCount(section.sectionKey, itemType = LibraryItemType.SEASON).bind()
                val episodes = catalog.fetchLibraryCount(section.sectionKey, itemType = LibraryItemType.EPISODE).bind()
                SectionCounts(itemCount = shows, childCount = seasons, leafCount = episodes)
            }

            LibrarySectionType.ARTIST -> {
                val artists = catalog.fetchLibraryCount(section.sectionKey, itemType = LibraryItemType.ARTIST).bind()
                val albums = catalog.fetchLibraryCount(section.sectionKey, itemType = LibraryItemType.ALBUM).bind()
                val tracks = catalog.fetchLibraryCount(section.sectionKey, itemType = LibraryItemType.TRACK).bind()
                SectionCounts(itemCount = artists, childCount = albums, leafCount = tracks)
            }
        }
    }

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

internal fun buildLibraryItemAddedEvents(
    serverId: String,
    section: LibrarySectionInfo,
    newlyAdded: List<LibraryItemInfo>,
    timestampMs: Long,
): List<WebhookEvent.LibraryItemAdded> {
    if (newlyAdded.isEmpty()) return emptyList()
    val grouped =
        newlyAdded.groupBy { item ->
            val groupName = item.grandparentTitle?.trim()?.takeIf { it.isNotEmpty() } ?: item.ratingKey
            item.mediaType to groupName
        }
    return grouped.values.map { items ->
        val first = items.first()
        val distinctParents = items.mapNotNull { it.parentTitle?.trim()?.takeIf(String::isNotEmpty) }.distinct()
        val uniformParent = distinctParents.singleOrNull()
        val itemTitles = items.map { it.title }.filter { it.isNotBlank() }.take(MAX_ADDED_ITEM_TITLES)
        WebhookEvent.LibraryItemAdded(
            serverId = serverId,
            sectionKey = section.sectionKey,
            sectionTitle = section.title,
            mediaType = first.mediaType.name.lowercase(),
            ratingKey = first.ratingKey,
            title = first.title,
            grandparentTitle = first.grandparentTitle,
            parentTitle = uniformParent,
            year = first.year,
            videoResolution = first.videoResolution,
            addedCount = items.size,
            itemTitles = itemTitles.ifEmpty { listOf(first.title) },
            timestampMs = timestampMs,
        )
    }
}
