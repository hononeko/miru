package app.hononeko.miru.http

import app.hononeko.miru.domain.normalizedDisplayName
import app.hononeko.miru.library.BundleMemberRef
import app.hononeko.miru.library.BundleServerWatchContribution
import app.hononeko.miru.library.BundleStorageRoi
import app.hononeko.miru.library.BundleStorageRoiSummary
import app.hononeko.miru.persistence.model.BundledStaleMediaItemRecord
import app.hononeko.miru.persistence.model.LibraryBundleMemberRefRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.service.AdminBundleMemberDetail
import app.hononeko.miru.service.AdminLibraryBundleDetail
import app.hononeko.miru.analytics.service.BundleHygieneSummaryResult
import app.hononeko.miru.analytics.service.BundleRecentResult
import app.hononeko.miru.analytics.service.BundleStaleResult
import app.hononeko.miru.service.BundleSuggestionMember
import app.hononeko.miru.analytics.service.LibraryBundleDetailResult
import app.hononeko.miru.service.LibraryBundleSuggestion
import app.hononeko.miru.analytics.service.LibraryBundleSummaryResult
import kotlinx.serialization.Serializable

@Serializable
data class LibraryBundleMemberRequest(
    val serverId: String,
    val sectionKey: String,
)

@Serializable
data class CreateLibraryBundleRequest(
    val name: String,
    val members: List<LibraryBundleMemberRequest>,
)

@Serializable
data class UpdateLibraryBundleRequest(
    val name: String? = null,
    val members: List<LibraryBundleMemberRequest>? = null,
)

@Serializable
data class AdminBundleMemberDto(
    val serverId: String,
    val serverName: String,
    val serverType: String,
    val sectionKey: String,
    val title: String,
    val itemCount: Int,
    val totalSizeBytes: Long,
    val status: String,
)

@Serializable
data class AdminLibraryBundleDto(
    val id: String,
    val name: String,
    val sectionType: String,
    val members: List<AdminBundleMemberDto>,
    val activeMemberCount: Int,
    val degraded: Boolean,
    val createdAtMs: Long,
    val updatedAtMs: Long,
)

@Serializable
data class AdminLibraryBundlesResponse(
    val bundles: List<AdminLibraryBundleDto>,
)

@Serializable
data class BundleSuggestionMemberDto(
    val serverId: String,
    val serverName: String,
    val serverType: String,
    val sectionKey: String,
    val title: String,
    val itemCount: Int,
    val totalSizeBytes: Long,
)

@Serializable
data class LibraryBundleSuggestionDto(
    val suggestedName: String,
    val sectionType: String,
    val members: List<BundleSuggestionMemberDto>,
    val sharedEntityCount: Int,
    val overlapPercent: Double,
)

@Serializable
data class AdminLibraryBundleSuggestionsResponse(
    val suggestions: List<LibraryBundleSuggestionDto>,
)

@Serializable
data class BundleMemberRefResponse(
    val serverId: String,
    val serverName: String? = null,
    val serverType: String? = null,
    val sectionKey: String,
    val title: String,
)

@Serializable
data class LibraryBundleSummaryResponse(
    val id: String,
    val name: String,
    val sectionType: String,
    val members: List<BundleMemberRefResponse>,
    val itemCount: Int,
    val childCount: Int,
    val leafCount: Int,
    val totalSizeBytes: Long,
    val totalDurationMs: Long,
    val lastSyncedAtMs: Long? = null,
    val unsyncedMemberCount: Int = 0,
    val unmatchedItemCount: Int = 0,
    val totalPlays: Long? = null,
    val totalWatchDurationSec: Long? = null,
    val lastPlayedAtMs: Long? = null,
    val lastPlayedTitle: String? = null,
)

@Serializable
data class LibraryBundleDetailResponse(
    val id: String,
    val name: String,
    val sectionType: String,
    val members: List<BundleMemberRefResponse>,
    val itemCount: Int,
    val childCount: Int,
    val leafCount: Int,
    val totalSizeBytes: Long,
    val totalDurationMs: Long,
    val lastSyncedAtMs: Long? = null,
    val unsyncedMemberCount: Int = 0,
    val unmatchedItemCount: Int = 0,
    val memberSections: List<LibrarySectionResponse>,
)

@Serializable
data class BundleRecentListResponse(
    val bundleId: String,
    val items: List<RecentMediaItemResponse>,
)

@Serializable
data class BundleHygieneSummaryResponse(
    val bundleId: String,
    val name: String,
    val sectionType: String,
    val members: List<BundleMemberRefResponse>,
    val staleCount: Int,
    val reclaimableBytes: Long,
    val neverPlayedCount: Int,
    val totalSizeBytes: Long,
)

@Serializable
data class BundleServerWatchContributionResponse(
    val serverId: String,
    val serverName: String? = null,
    val serverType: String? = null,
    val sectionKey: String,
    val title: String,
    val playCount: Long,
    val watchDurationSec: Long,
    val watchSharePercent: Double,
    val itemCount: Int,
    val totalSizeBytes: Long,
)

@Serializable
data class BundleStorageRoiSummaryResponse(
    val bundleId: String,
    val name: String,
    val sectionType: String,
    val members: List<BundleMemberRefResponse>,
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
data class BundleStorageRoiResponse(
    val range: String,
    val bundleId: String,
    val name: String,
    val sectionType: String,
    val members: List<BundleMemberRefResponse>,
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
    val serverContributions: List<BundleServerWatchContributionResponse>,
)

@Serializable
data class BundledStaleMediaItemResponse(
    val ratingKey: String,
    val serverId: String? = null,
    val serverName: String? = null,
    val serverType: String? = null,
    val serverIds: List<String>,
    val serverNames: List<String>,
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
data class BundleStaleMediaListResponse(
    val bundleId: String,
    val name: String,
    val unwatchedDays: Int,
    val sort: String,
    val totalStaleCount: Int,
    val totalReclaimableBytes: Long,
    val neverPlayedCount: Int,
    val items: List<BundledStaleMediaItemResponse>,
)

fun LibraryBundleMemberRequest.toRecord(): LibraryBundleMemberRefRecord =
    LibraryBundleMemberRefRecord(serverId = serverId, sectionKey = sectionKey)

fun AdminBundleMemberDetail.toDto(): AdminBundleMemberDto =
    AdminBundleMemberDto(
        serverId = serverId,
        serverName = serverName,
        serverType = serverType,
        sectionKey = sectionKey,
        title = title,
        itemCount = itemCount,
        totalSizeBytes = totalSizeBytes,
        status = status.name,
    )

fun AdminLibraryBundleDetail.toDto(): AdminLibraryBundleDto =
    AdminLibraryBundleDto(
        id = id,
        name = name,
        sectionType = sectionType,
        members = members.map { it.toDto() },
        activeMemberCount = activeMemberCount,
        degraded = degraded,
        createdAtMs = createdAtMs,
        updatedAtMs = updatedAtMs,
    )

fun BundleSuggestionMember.toDto(): BundleSuggestionMemberDto =
    BundleSuggestionMemberDto(
        serverId = serverId,
        serverName = serverName,
        serverType = serverType,
        sectionKey = sectionKey,
        title = title,
        itemCount = itemCount,
        totalSizeBytes = totalSizeBytes,
    )

fun LibraryBundleSuggestion.toDto(): LibraryBundleSuggestionDto =
    LibraryBundleSuggestionDto(
        suggestedName = suggestedName,
        sectionType = sectionType,
        members = members.map { it.toDto() },
        sharedEntityCount = sharedEntityCount,
        overlapPercent = overlapPercent,
    )

fun BundleMemberRef.toResponse(): BundleMemberRefResponse =
    BundleMemberRefResponse(
        serverId = serverId,
        serverName = serverName,
        serverType = serverType,
        sectionKey = sectionKey,
        title = title,
    )

fun LibraryBundleSummaryResult.toResponse(): LibraryBundleSummaryResponse =
    LibraryBundleSummaryResponse(
        id = id,
        name = name,
        sectionType = sectionType,
        members = members.map { it.toResponse() },
        itemCount = itemCount,
        childCount = childCount,
        leafCount = leafCount,
        totalSizeBytes = totalSizeBytes,
        totalDurationMs = totalDurationMs,
        lastSyncedAtMs = lastSyncedAtMs,
        unsyncedMemberCount = unsyncedMemberCount,
        unmatchedItemCount = unmatchedItemCount,
        totalPlays = playStats?.totalPlays,
        totalWatchDurationSec = playStats?.totalWatchDurationSec,
        lastPlayedAtMs = playStats?.lastPlayedAtMs,
        lastPlayedTitle = playStats?.lastPlayedTitle,
    )

fun LibraryBundleDetailResult.toResponse(
    serversById: Map<String, MediaServerRecord>,
): LibraryBundleDetailResponse =
    LibraryBundleDetailResponse(
        id = summary.id,
        name = summary.name,
        sectionType = summary.sectionType,
        members = summary.members.map { it.toResponse() },
        itemCount = summary.itemCount,
        childCount = summary.childCount,
        leafCount = summary.leafCount,
        totalSizeBytes = summary.totalSizeBytes,
        totalDurationMs = summary.totalDurationMs,
        lastSyncedAtMs = summary.lastSyncedAtMs,
        unsyncedMemberCount = summary.unsyncedMemberCount,
        unmatchedItemCount = summary.unmatchedItemCount,
        memberSections = memberSections.map { it.toResponse(serversById[it.serverId], bundleId = summary.id) },
    )

fun BundleRecentResult.toResponse(
    serversById: Map<String, MediaServerRecord>,
): BundleRecentListResponse =
    BundleRecentListResponse(
        bundleId = bundleId,
        items =
            items.map { entry ->
                val item = entry.item
                val section = sectionsByKey[item.serverId to item.sectionKey]
                item.toRecentResponse(
                    server = serversById[item.serverId],
                    sectionTitle = section?.title,
                    bundleId = entry.bundleId,
                )
            },
    )

fun BundleHygieneSummaryResult.toResponse(): BundleHygieneSummaryResponse =
    BundleHygieneSummaryResponse(
        bundleId = bundleId,
        name = name,
        sectionType = sectionType,
        members = members.map { it.toResponse() },
        staleCount = staleCount,
        reclaimableBytes = reclaimableBytes,
        neverPlayedCount = neverPlayedCount,
        totalSizeBytes = totalSizeBytes,
    )

fun BundleServerWatchContribution.toResponse(): BundleServerWatchContributionResponse =
    BundleServerWatchContributionResponse(
        serverId = serverId,
        serverName = serverName,
        serverType = serverType,
        sectionKey = sectionKey,
        title = title,
        playCount = playCount,
        watchDurationSec = watchDurationSec,
        watchSharePercent = watchSharePercent,
        itemCount = itemCount,
        totalSizeBytes = totalSizeBytes,
    )

fun BundleStorageRoiSummary.toResponse(): BundleStorageRoiSummaryResponse =
    BundleStorageRoiSummaryResponse(
        bundleId = bundleId,
        name = name,
        sectionType = sectionType,
        members = members.map { it.toResponse() },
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

fun BundleStorageRoi.toResponse(): BundleStorageRoiResponse =
    BundleStorageRoiResponse(
        range = range,
        bundleId = bundleId,
        name = name,
        sectionType = sectionType,
        members = members.map { it.toResponse() },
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
        serverContributions = serverContributions.map { it.toResponse() },
    )

fun BundledStaleMediaItemRecord.toResponse(
    serversById: Map<String, MediaServerRecord>,
): BundledStaleMediaItemResponse {
    val primaryServer = serversById[item.serverId]
    val names =
        serverIds.map { sid ->
            serversById[sid]?.name?.normalizedDisplayName() ?: sid
        }
    return BundledStaleMediaItemResponse(
        ratingKey = item.ratingKey,
        serverId = item.serverId,
        serverName = primaryServer?.name?.normalizedDisplayName(),
        serverType = primaryServer?.serverType?.lowercase(),
        serverIds = serverIds,
        serverNames = names,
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
}

fun BundleStaleResult.toResponse(
    serversById: Map<String, MediaServerRecord>,
): BundleStaleMediaListResponse =
    BundleStaleMediaListResponse(
        bundleId = bundleId,
        name = name,
        unwatchedDays = unwatchedDays,
        sort = sort,
        totalStaleCount = report.totalStaleCount,
        totalReclaimableBytes = report.totalReclaimableBytes,
        neverPlayedCount = report.neverPlayedCount,
        items = report.items.map { it.toResponse(serversById) },
    )
