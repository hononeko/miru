package app.hononeko.miru.library

import app.hononeko.miru.adapter.LibraryCatalogCapability
import app.hononeko.miru.adapter.LibraryItemInfo
import app.hononeko.miru.adapter.LibraryItemType
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.LibrarySectionType
import app.hononeko.miru.domain.MediaProviderGuid
import app.hononeko.miru.domain.logging.kv
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaItemEnrichedMetadataRecord
import app.hononeko.miru.persistence.model.MediaItemTechRecord
import app.hononeko.miru.persistence.repository.LibraryRepository
import org.slf4j.Logger

private const val CACHE_MILLIS_PER_SECOND = 1_000L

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
    libraryRepository: LibraryRepository,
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
    return libraryRepository.findShowEnrichedMetadata(missingShowKeys).getOrNull().orEmpty()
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
