package app.hononeko.miru.library

import kotlinx.serialization.Serializable

@Serializable
data class StorageRoiQualityTier(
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
data class SectionStorageRoiSummary(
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
data class BundleMemberRef(
    val serverId: String,
    val serverName: String? = null,
    val serverType: String? = null,
    val sectionKey: String,
    val title: String,
)

@Serializable
data class BundleServerWatchContribution(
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
data class BundleStorageRoiSummary(
    val bundleId: String,
    val name: String,
    val sectionType: String,
    val members: List<BundleMemberRef>,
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
data class LibraryStorageRoi(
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
    val sections: List<SectionStorageRoiSummary>,
    val bundles: List<BundleStorageRoiSummary> = emptyList(),
    val qualityTiers: List<StorageRoiQualityTier>,
)

@Serializable
data class SectionStorageRoi(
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
    val qualityTiers: List<StorageRoiQualityTier>,
)

@Serializable
data class BundleStorageRoi(
    val range: String,
    val bundleId: String,
    val name: String,
    val sectionType: String,
    val members: List<BundleMemberRef>,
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
    val qualityTiers: List<StorageRoiQualityTier>,
    val serverContributions: List<BundleServerWatchContribution> = emptyList(),
)
