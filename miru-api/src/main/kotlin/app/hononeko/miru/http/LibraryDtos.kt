package app.hononeko.miru.http

import app.hononeko.miru.library.LibraryStorageRoi
import app.hononeko.miru.library.LibrarySyncMode
import app.hononeko.miru.library.LibrarySyncSummary
import app.hononeko.miru.library.SectionStorageRoi
import app.hononeko.miru.library.SectionStorageRoiSummary
import app.hononeko.miru.library.StorageRoiQualityTier
import app.hononeko.miru.persistence.model.LibraryGrowthDayRecord
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.LibrarySnapshotRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.StaleMediaItemRecord
import app.hononeko.miru.analytics.service.CrossLibraryRecentResult
import app.hononeko.miru.analytics.service.LibraryHygieneSummaryResult
import app.hononeko.miru.analytics.service.LibraryRecentResult
import app.hononeko.miru.analytics.service.LibrarySectionPlayStats
import app.hononeko.miru.analytics.service.LibraryStaleResult
import app.hononeko.miru.analytics.service.LibraryStatsResult
import app.hononeko.miru.analytics.service.SectionHygieneSummaryResult
import kotlinx.serialization.Serializable
import java.time.LocalDate

@Serializable
data class LibrarySectionResponse(
    val id: String,
    val serverId: String,
    val serverName: String? = null,
    val serverType: String? = null,
    val sectionKey: String,
    val title: String,
    val sectionType: String,
    val itemCount: Int,
    val childCount: Int,
    val leafCount: Int,
    val totalSizeBytes: Long,
    val totalDurationMs: Long,
    val lastSyncedAtMs: Long? = null,
    val updatedAtMs: Long,
    val bundleId: String? = null,
    val totalPlays: Long? = null,
    val totalWatchDurationSec: Long? = null,
    val lastPlayedAtMs: Long? = null,
    val lastPlayedTitle: String? = null,
)

@Serializable
data class LibraryListResponse(
    val libraries: List<LibrarySectionResponse>,
    val bundles: List<LibraryBundleSummaryResponse> = emptyList(),
)

@Serializable
data class LibrarySnapshotResponse(
    val id: String,
    val capturedAtMs: Long,
    val itemCount: Int,
    val childCount: Int,
    val leafCount: Int,
    val totalSizeBytes: Long,
    val totalDurationMs: Long,
)

/** Items (movies, episodes or tracks) added and removed on one UTC day. */
@Serializable
data class LibraryGrowthDayResponse(
    val date: String,
    val added: Long,
    val removed: Long,
    val sizeDeltaBytes: Long,
)

@Serializable
data class LibraryStatsResponse(
    val section: LibrarySectionResponse,
    val byResolution: Map<String, Int>,
    val byVideoCodec: Map<String, Int>,
    val byAudioCodec: Map<String, Int>,
    val snapshots: List<LibrarySnapshotResponse>,
    /** Days with additions or removals, oldest first. */
    val growth: List<LibraryGrowthDayResponse>,
)

@Serializable
data class RecentMediaItemResponse(
    val ratingKey: String,
    val serverId: String? = null,
    val serverName: String? = null,
    val serverType: String? = null,
    val sectionKey: String,
    val sectionTitle: String? = null,
    val mediaType: String,
    val title: String,
    val parentTitle: String? = null,
    val grandparentTitle: String? = null,
    val year: Int? = null,
    val thumbUrl: String? = null,
    val durationMs: Long? = null,
    val fileSizeBytes: Long? = null,
    val videoResolution: String? = null,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val addedAtMs: Long,
    val bundleId: String? = null,
)

@Serializable
data class RecentMediaListResponse(
    val sectionKey: String,
    val items: List<RecentMediaItemResponse>,
)

@Serializable
data class CrossLibraryRecentListResponse(
    val items: List<RecentMediaItemResponse>,
)

@Serializable
data class SectionHygieneSummaryResponse(
    val serverId: String,
    val serverName: String? = null,
    val serverType: String? = null,
    val sectionKey: String,
    val title: String,
    val sectionType: String,
    val staleCount: Int,
    val reclaimableBytes: Long,
    val neverPlayedCount: Int,
    val totalSizeBytes: Long,
)

@Serializable
data class LibraryHygieneSummaryResponse(
    val unwatchedDays: Int,
    val totalStaleCount: Int,
    val totalReclaimableBytes: Long,
    val neverPlayedCount: Int,
    val sections: List<SectionHygieneSummaryResponse>,
    val bundles: List<BundleHygieneSummaryResponse> = emptyList(),
)

@Serializable
data class StorageRoiQualityTierResponse(
    val tier: String,
    val itemCount: Int,
    val sizeBytes: Long,
    val sizeSharePercent: Double,
    val watchDurationSec: Long,
    val watchSharePercent: Double,
    val playCount: Long,
    val watchHoursPerTiB: Double? = null,
    val activeSizeBytes: Long,
    val archiveSizeBytes: Long,
    val neverPlayedSizeBytes: Long,
    val dormantSizeBytes: Long,
    val activePercent: Double? = null,
    val archivePercent: Double? = null,
    val neverPlayedPercent: Double? = null,
    val directVideoPlayCount: Long,
    val videoTranscodePlayCount: Long,
    val downscaledPlayCount: Long,
    val videoTranscodePercent: Double? = null,
    val downscaledPercent: Double? = null,
)

@Serializable
data class SectionStorageRoiSummaryResponse(
    val serverId: String,
    val serverName: String? = null,
    val serverType: String? = null,
    val sectionKey: String,
    val title: String,
    val sectionType: String,
    val itemCount: Int,
    val totalSizeBytes: Long,
    val watchDurationSec: Long,
    val playCount: Long,
    val watchHoursPerTiB: Double? = null,
    val activeSizeBytes: Long,
    val archiveSizeBytes: Long,
    val neverPlayedSizeBytes: Long,
    val dormantSizeBytes: Long,
    val activePercent: Double? = null,
    val archivePercent: Double? = null,
    val neverPlayedPercent: Double? = null,
)

@Serializable
data class LibraryStorageRoiResponse(
    val range: String,
    val totalSizeBytes: Long,
    val itemCount: Int,
    val watchDurationSec: Long,
    val playCount: Long,
    val watchHoursPerTiB: Double? = null,
    val activeSizeBytes: Long,
    val archiveSizeBytes: Long,
    val neverPlayedSizeBytes: Long,
    val dormantSizeBytes: Long,
    val activePercent: Double? = null,
    val archivePercent: Double? = null,
    val neverPlayedPercent: Double? = null,
    val sections: List<SectionStorageRoiSummaryResponse>,
    val bundles: List<BundleStorageRoiSummaryResponse> = emptyList(),
    val qualityTiers: List<StorageRoiQualityTierResponse>,
)

@Serializable
data class SectionStorageRoiResponse(
    val range: String,
    val serverId: String,
    val serverName: String? = null,
    val serverType: String? = null,
    val sectionKey: String,
    val title: String,
    val sectionType: String,
    val itemCount: Int,
    val totalSizeBytes: Long,
    val watchDurationSec: Long,
    val playCount: Long,
    val watchHoursPerTiB: Double? = null,
    val activeSizeBytes: Long,
    val archiveSizeBytes: Long,
    val neverPlayedSizeBytes: Long,
    val dormantSizeBytes: Long,
    val activePercent: Double? = null,
    val archivePercent: Double? = null,
    val neverPlayedPercent: Double? = null,
    val qualityTiers: List<StorageRoiQualityTierResponse>,
)

@Serializable
data class StaleMediaItemResponse(
    val ratingKey: String,
    val serverId: String? = null,
    val serverName: String? = null,
    val serverType: String? = null,
    val sectionKey: String,
    val mediaType: String,
    val title: String,
    val parentTitle: String? = null,
    val grandparentTitle: String? = null,
    val year: Int? = null,
    val thumbUrl: String? = null,
    val durationMs: Long? = null,
    val fileSizeBytes: Long? = null,
    val videoResolution: String? = null,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val addedAtMs: Long,
    val lastPlayedAtMs: Long? = null,
    val playCount: Long,
)

@Serializable
data class StaleMediaListResponse(
    val sectionKey: String,
    val unwatchedDays: Int,
    val sort: String,
    val totalStaleCount: Int,
    val totalReclaimableBytes: Long,
    val neverPlayedCount: Int,
    val items: List<StaleMediaItemResponse>,
)

@Serializable
data class LibrarySyncResponse(
    val mode: LibrarySyncMode,
    val syncedSections: Int,
    val failedSections: Int,
    val totalItemsSynced: Int,
    val snapshotsCreated: Int,
    val prunedItems: Int,
    val syncedAtMs: Long,
)

fun LibrarySectionRecord.toResponse(
    server: MediaServerRecord? = null,
    bundleId: String? = null,
    playStats: LibrarySectionPlayStats? = null,
): LibrarySectionResponse =
    LibrarySectionResponse(
        id = sectionKey,
        serverId = serverId,
        serverName = server?.name?.normalizedDisplayName(),
        serverType = server?.serverType?.lowercase(),
        sectionKey = sectionKey,
        title = title,
        sectionType = sectionType,
        itemCount = itemCount,
        childCount = childCount,
        leafCount = leafCount,
        totalSizeBytes = totalSizeBytes,
        totalDurationMs = totalDurationMs,
        lastSyncedAtMs = lastSyncedAtMs,
        updatedAtMs = updatedAtMs,
        bundleId = bundleId,
        totalPlays = playStats?.totalPlays,
        totalWatchDurationSec = playStats?.totalWatchDurationSec,
        lastPlayedAtMs = playStats?.lastPlayedAtMs,
        lastPlayedTitle = playStats?.lastPlayedTitle,
    )

fun LibrarySnapshotRecord.toResponse(): LibrarySnapshotResponse =
    LibrarySnapshotResponse(
        id = id,
        capturedAtMs = capturedAtMs,
        itemCount = itemCount,
        childCount = childCount,
        leafCount = leafCount,
        totalSizeBytes = totalSizeBytes,
        totalDurationMs = totalDurationMs,
    )

fun LibraryGrowthDayRecord.toResponse(): LibraryGrowthDayResponse =
    LibraryGrowthDayResponse(
        date = LocalDate.ofEpochDay(epochDay).toString(),
        added = added,
        removed = removed,
        sizeDeltaBytes = sizeDeltaBytes,
    )

fun LibraryStatsResult.toResponse(server: MediaServerRecord? = null): LibraryStatsResponse =
    LibraryStatsResponse(
        section = section.toResponse(server),
        byResolution = aggregates.byResolution,
        byVideoCodec = aggregates.byVideoCodec,
        byAudioCodec = aggregates.byAudioCodec,
        snapshots = snapshots.map { it.toResponse() },
        growth = growth.map { it.toResponse() },
    )

fun MediaItemCacheRecord.toRecentResponse(
    server: MediaServerRecord? = null,
    sectionTitle: String? = null,
    bundleId: String? = null,
): RecentMediaItemResponse =
    RecentMediaItemResponse(
        ratingKey = ratingKey,
        serverId = serverId,
        serverName = server?.name?.normalizedDisplayName(),
        serverType = server?.serverType?.lowercase(),
        sectionKey = sectionKey,
        sectionTitle = sectionTitle,
        mediaType = mediaType,
        title = title,
        parentTitle = parentTitle,
        grandparentTitle = grandparentTitle,
        year = year,
        thumbUrl = buildThumbUrl(ratingKey, thumbPath, serverId),
        durationMs = durationMs,
        fileSizeBytes = tech.fileSizeBytes,
        videoResolution = tech.videoResolution,
        videoCodec = tech.videoCodec,
        audioCodec = tech.audioCodec,
        addedAtMs = addedAtMs,
        bundleId = bundleId,
    )

fun LibraryRecentResult.toResponse(server: MediaServerRecord? = null): RecentMediaListResponse =
    RecentMediaListResponse(
        sectionKey = section.sectionKey,
        items = items.map { it.toRecentResponse(server = server, sectionTitle = section.title) },
    )

fun CrossLibraryRecentResult.toResponse(
    serversById: Map<String, MediaServerRecord>,
): CrossLibraryRecentListResponse =
    CrossLibraryRecentListResponse(
        items =
            items.map { item ->
                val section = sectionsByKey[item.serverId to item.sectionKey]
                item.toRecentResponse(
                    server = serversById[item.serverId],
                    sectionTitle = section?.title,
                    bundleId = bundleIdByItemKey[item.serverId to item.ratingKey],
                )
            },
    )

fun SectionHygieneSummaryResult.toResponse(server: MediaServerRecord? = null): SectionHygieneSummaryResponse =
    SectionHygieneSummaryResponse(
        serverId = section.serverId,
        serverName = server?.name?.normalizedDisplayName(),
        serverType = server?.serverType?.lowercase(),
        sectionKey = section.sectionKey,
        title = section.title,
        sectionType = section.sectionType,
        staleCount = staleCount,
        reclaimableBytes = reclaimableBytes,
        neverPlayedCount = neverPlayedCount,
        totalSizeBytes = section.totalSizeBytes,
    )

fun LibraryHygieneSummaryResult.toResponse(
    serversById: Map<String, MediaServerRecord>,
): LibraryHygieneSummaryResponse =
    LibraryHygieneSummaryResponse(
        unwatchedDays = unwatchedDays,
        totalStaleCount = totalStaleCount,
        totalReclaimableBytes = totalReclaimableBytes,
        neverPlayedCount = neverPlayedCount,
        sections = sections.map { it.toResponse(serversById[it.section.serverId]) },
        bundles = bundles.map { it.toResponse() },
    )

fun StaleMediaItemRecord.toResponse(server: MediaServerRecord? = null): StaleMediaItemResponse =
    StaleMediaItemResponse(
        ratingKey = item.ratingKey,
        serverId = item.serverId,
        serverName = server?.name?.normalizedDisplayName(),
        serverType = server?.serverType?.lowercase(),
        sectionKey = item.sectionKey,
        mediaType = item.mediaType,
        title = item.title,
        parentTitle = item.parentTitle,
        grandparentTitle = item.grandparentTitle,
        year = item.year,
        thumbUrl = buildThumbUrl(item.ratingKey, item.thumbPath, item.serverId),
        durationMs = item.durationMs,
        fileSizeBytes = item.tech.fileSizeBytes,
        videoResolution = item.tech.videoResolution,
        videoCodec = item.tech.videoCodec,
        audioCodec = item.tech.audioCodec,
        addedAtMs = item.addedAtMs,
        lastPlayedAtMs = lastPlayedAtMs,
        playCount = playCount,
    )

fun LibraryStaleResult.toResponse(server: MediaServerRecord? = null): StaleMediaListResponse =
    StaleMediaListResponse(
        sectionKey = section.sectionKey,
        unwatchedDays = unwatchedDays,
        sort = sort,
        totalStaleCount = report.totalStaleCount,
        totalReclaimableBytes = report.totalReclaimableBytes,
        neverPlayedCount = report.neverPlayedCount,
        items = report.items.map { it.toResponse(server) },
    )

fun LibrarySyncSummary.toResponse(): LibrarySyncResponse =
    LibrarySyncResponse(
        mode = mode,
        syncedSections = syncedSections,
        failedSections = failedSections,
        totalItemsSynced = totalItemsSynced,
        snapshotsCreated = snapshotsCreated,
        prunedItems = prunedItems,
        syncedAtMs = syncedAtMs,
    )

fun StorageRoiQualityTier.toResponse(): StorageRoiQualityTierResponse =
    StorageRoiQualityTierResponse(
        tier = tier,
        itemCount = itemCount,
        sizeBytes = sizeBytes,
        sizeSharePercent = sizeSharePercent,
        watchDurationSec = watchDurationSec,
        watchSharePercent = watchSharePercent,
        playCount = playCount,
        watchHoursPerTiB = watchHoursPerTiB,
        activeSizeBytes = activeSizeBytes,
        archiveSizeBytes = archiveSizeBytes,
        neverPlayedSizeBytes = neverPlayedSizeBytes,
        dormantSizeBytes = dormantSizeBytes,
        activePercent = activePercent,
        archivePercent = archivePercent,
        neverPlayedPercent = neverPlayedPercent,
        directVideoPlayCount = directVideoPlayCount,
        videoTranscodePlayCount = videoTranscodePlayCount,
        downscaledPlayCount = downscaledPlayCount,
        videoTranscodePercent = videoTranscodePercent,
        downscaledPercent = downscaledPercent,
    )

fun SectionStorageRoiSummary.toResponse(): SectionStorageRoiSummaryResponse =
    SectionStorageRoiSummaryResponse(
        serverId = serverId,
        serverName = serverName,
        serverType = serverType,
        sectionKey = sectionKey,
        title = title,
        sectionType = sectionType,
        itemCount = itemCount,
        totalSizeBytes = totalSizeBytes,
        watchDurationSec = watchDurationSec,
        playCount = playCount,
        watchHoursPerTiB = watchHoursPerTiB,
        activeSizeBytes = activeSizeBytes,
        archiveSizeBytes = archiveSizeBytes,
        neverPlayedSizeBytes = neverPlayedSizeBytes,
        dormantSizeBytes = dormantSizeBytes,
        activePercent = activePercent,
        archivePercent = archivePercent,
        neverPlayedPercent = neverPlayedPercent,
    )

fun LibraryStorageRoi.toResponse(): LibraryStorageRoiResponse =
    LibraryStorageRoiResponse(
        range = range,
        totalSizeBytes = totalSizeBytes,
        itemCount = itemCount,
        watchDurationSec = watchDurationSec,
        playCount = playCount,
        watchHoursPerTiB = watchHoursPerTiB,
        activeSizeBytes = activeSizeBytes,
        archiveSizeBytes = archiveSizeBytes,
        neverPlayedSizeBytes = neverPlayedSizeBytes,
        dormantSizeBytes = dormantSizeBytes,
        activePercent = activePercent,
        archivePercent = archivePercent,
        neverPlayedPercent = neverPlayedPercent,
        sections = sections.map { it.toResponse() },
        bundles = bundles.map { it.toResponse() },
        qualityTiers = qualityTiers.map { it.toResponse() },
    )

fun SectionStorageRoi.toResponse(): SectionStorageRoiResponse =
    SectionStorageRoiResponse(
        range = range,
        serverId = serverId,
        serverName = serverName,
        serverType = serverType,
        sectionKey = sectionKey,
        title = title,
        sectionType = sectionType,
        itemCount = itemCount,
        totalSizeBytes = totalSizeBytes,
        watchDurationSec = watchDurationSec,
        playCount = playCount,
        watchHoursPerTiB = watchHoursPerTiB,
        activeSizeBytes = activeSizeBytes,
        archiveSizeBytes = archiveSizeBytes,
        neverPlayedSizeBytes = neverPlayedSizeBytes,
        dormantSizeBytes = dormantSizeBytes,
        activePercent = activePercent,
        archivePercent = archivePercent,
        neverPlayedPercent = neverPlayedPercent,
        qualityTiers = qualityTiers.map { it.toResponse() },
    )
