package app.hononeko.miru.analytics.service

import app.hononeko.miru.domain.normalizedDisplayName
import app.hononeko.miru.library.BundleMemberRef
import app.hononeko.miru.library.BundleServerWatchContribution
import app.hononeko.miru.library.BundleStorageRoi
import app.hononeko.miru.library.BundleStorageRoiSummary
import app.hononeko.miru.library.LibraryStorageRoi
import app.hononeko.miru.library.SectionStorageRoiSummary
import app.hononeko.miru.library.StorageRoiQualityTier
import app.hononeko.miru.persistence.model.BundleServerWatchShareRecord
import app.hononeko.miru.persistence.model.BundleStorageRoiBucketRecord
import app.hononeko.miru.persistence.model.BundledLibrarySummaryRecord
import app.hononeko.miru.persistence.model.BundledRecentMediaItemRecord
import app.hononeko.miru.persistence.model.BundledStaleMediaReportRecord
import app.hononeko.miru.persistence.model.LibraryBundleRecord
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.StorageRoiBucketRecord
import kotlin.math.round

data class ResolvedActiveBundle(
    val bundle: LibraryBundleRecord,
    val activeSections: List<LibrarySectionRecord>,
) {
    val memberKeys: Set<Pair<String, String>>
        get() = activeSections.map { it.serverId to it.sectionKey }.toSet()
}

data class LibrarySectionPlayStats(
    val totalPlays: Long,
    val totalWatchDurationSec: Long,
    val lastPlayedAtMs: Long? = null,
    val lastPlayedTitle: String? = null,
)

data class LibraryBundleSummaryResult(
    val id: String,
    val name: String,
    val sectionType: String,
    val members: List<BundleMemberRef>,
    val itemCount: Int,
    val childCount: Int,
    val leafCount: Int,
    val totalSizeBytes: Long,
    val totalDurationMs: Long,
    val lastSyncedAtMs: Long? = null,
    val unsyncedMemberCount: Int = 0,
    val unmatchedItemCount: Int = 0,
    val playStats: LibrarySectionPlayStats? = null,
)

data class LibraryListWithBundlesResult(
    val sections: List<LibrarySectionRecord>,
    val bundles: List<LibraryBundleSummaryResult>,
    val bundleIdBySection: Map<Pair<String, String>, String>,
    val playStatsBySection: Map<Pair<String, String>, LibrarySectionPlayStats> = emptyMap(),
)

data class BundleHygieneSummaryResult(
    val bundleId: String,
    val name: String,
    val sectionType: String,
    val members: List<BundleMemberRef>,
    val staleCount: Int,
    val reclaimableBytes: Long,
    val neverPlayedCount: Int,
    val totalSizeBytes: Long,
)

data class LibraryBundleDetailResult(
    val summary: LibraryBundleSummaryResult,
    val memberSections: List<LibrarySectionRecord>,
)

data class BundleRecentResult(
    val bundleId: String,
    val items: List<BundledRecentMediaItemRecord>,
    val sectionsByKey: Map<Pair<String, String>, LibrarySectionRecord>,
)

data class BundleStaleResult(
    val bundleId: String,
    val name: String,
    val unwatchedDays: Int,
    val sort: String,
    val report: BundledStaleMediaReportRecord,
)

internal class BundleRoiAccumulator {
    var itemCount: Int = 0
    var totalSizeBytes: Long = 0L
    var activeSizeBytes: Long = 0L
    var archiveSizeBytes: Long = 0L
    var neverPlayedSizeBytes: Long = 0L
    var dormantSizeBytes: Long = 0L
    var playCount: Long = 0L
    var watchDurationSec: Long = 0L
    var videoTranscodePlayCount: Long = 0L
    var downscaledPlayCount: Long = 0L

    fun add(bucket: StorageRoiBucketRecord) {
        itemCount += bucket.itemCount
        totalSizeBytes += bucket.totalSizeBytes
        activeSizeBytes += bucket.activeSizeBytes
        archiveSizeBytes += bucket.archiveSizeBytes
        neverPlayedSizeBytes += bucket.neverPlayedSizeBytes
        dormantSizeBytes += bucket.dormantSizeBytes
        playCount += bucket.playCount
        watchDurationSec += bucket.watchDurationSec
        videoTranscodePlayCount += bucket.videoTranscodePlayCount
        downscaledPlayCount += bucket.downscaledPlayCount
    }

    fun add(bucket: BundleStorageRoiBucketRecord) {
        itemCount += bucket.itemCount
        totalSizeBytes += bucket.totalSizeBytes
        activeSizeBytes += bucket.activeSizeBytes
        archiveSizeBytes += bucket.archiveSizeBytes
        neverPlayedSizeBytes += bucket.neverPlayedSizeBytes
        dormantSizeBytes += bucket.dormantSizeBytes
        playCount += bucket.playCount
        watchDurationSec += bucket.watchDurationSec
        videoTranscodePlayCount += bucket.videoTranscodePlayCount
        downscaledPlayCount += bucket.downscaledPlayCount
    }
}

private const val BUNDLE_SECONDS_PER_HOUR = 3_600.0
private const val BUNDLE_BYTES_PER_TIB = 1_099_511_627_776.0
private const val BUNDLE_PERCENT_SCALE = 100.0
private const val BUNDLE_ONE_DECIMAL = 10.0
private const val BUNDLE_TWO_DECIMALS = 100.0
private val BUNDLE_QUALITY_TIER_ORDER = listOf("4K", "1080p", "720p", "SD", "Unknown")
private val BUNDLE_NON_VIDEO_TYPES = setOf("artist", "photo")

internal fun resolveActiveBundlesForSections(
    allBundles: List<LibraryBundleRecord>,
    visibleSections: List<LibrarySectionRecord>,
): List<ResolvedActiveBundle> {
    if (allBundles.isEmpty() || visibleSections.size < 2) return emptyList()
    val visibleByKey = visibleSections.associateBy { it.serverId to it.sectionKey }
    return allBundles.mapNotNull { bundle ->
        val activeMembers = bundle.members.mapNotNull { visibleByKey[it.serverId to it.sectionKey] }
        if (activeMembers.size >= 2) {
            ResolvedActiveBundle(bundle = bundle, activeSections = activeMembers)
        } else {
            null
        }
    }
}

internal fun toBundleMemberRefs(
    sections: List<LibrarySectionRecord>,
    serversById: Map<String, MediaServerRecord>,
): List<BundleMemberRef> =
    sections.map { section ->
        val server = serversById[section.serverId]
        BundleMemberRef(
            serverId = section.serverId,
            serverName = server?.name?.normalizedDisplayName(),
            serverType = server?.serverType?.lowercase(),
            sectionKey = section.sectionKey,
            title = section.title,
        )
    }

internal fun buildBundleSummaryResult(
    resolved: ResolvedActiveBundle,
    catalog: BundledLibrarySummaryRecord?,
    serversById: Map<String, MediaServerRecord>,
): LibraryBundleSummaryResult {
    val unsyncedMembers = resolved.activeSections.count { it.lastSyncedAtMs == null }
    val memberMaxSynced = resolved.activeSections.mapNotNull { it.lastSyncedAtMs }.maxOrNull()
    return LibraryBundleSummaryResult(
        id = resolved.bundle.id,
        name = resolved.bundle.name,
        sectionType = resolved.bundle.sectionType,
        members = toBundleMemberRefs(resolved.activeSections, serversById),
        itemCount = catalog?.itemCount ?: 0,
        childCount = catalog?.childCount ?: 0,
        leafCount = catalog?.leafCount ?: 0,
        totalSizeBytes = catalog?.totalSizeBytes ?: 0L,
        totalDurationMs = catalog?.totalDurationMs ?: 0L,
        lastSyncedAtMs = memberMaxSynced ?: catalog?.lastSyncedAtMs,
        unsyncedMemberCount = unsyncedMembers,
        unmatchedItemCount = catalog?.unmatchedItemCount ?: 0,
    )
}

internal fun buildBundledLibraryStorageRoi(
    rangeLabel: String,
    standaloneSections: List<LibrarySectionRecord>,
    standaloneBuckets: List<StorageRoiBucketRecord>,
    bundleResults: List<Pair<ResolvedActiveBundle, List<BundleStorageRoiBucketRecord>>>,
    serversById: Map<String, MediaServerRecord>,
): LibraryStorageRoi {
    val standaloneByKey = standaloneSections.associateBy { it.serverId to it.sectionKey }
    val perStandalone = linkedMapOf<Pair<String, String>, BundleRoiAccumulator>()
    val perTier = linkedMapOf<String, BundleRoiAccumulator>()
    val overall = BundleRoiAccumulator()

    for (bucket in standaloneBuckets) {
        val key = bucket.serverId to bucket.sectionKey
        val section = standaloneByKey[key] ?: continue
        overall.add(bucket)
        perStandalone.getOrPut(key) { BundleRoiAccumulator() }.add(bucket)
        if (section.sectionType.trim().lowercase() !in BUNDLE_NON_VIDEO_TYPES) {
            perTier.getOrPut(normalizeStorageRoiTier(bucket.videoResolution)) { BundleRoiAccumulator() }.add(bucket)
        }
    }

    val bundleSummaries =
        bundleResults
            .map { (resolved, buckets) ->
                val acc = BundleRoiAccumulator()
                val isVideo = resolved.bundle.sectionType.trim().lowercase() !in BUNDLE_NON_VIDEO_TYPES
                for (bucket in buckets) {
                    overall.add(bucket)
                    acc.add(bucket)
                    if (isVideo) {
                        perTier.getOrPut(normalizeStorageRoiTier(bucket.videoResolution)) { BundleRoiAccumulator() }.add(bucket)
                    }
                }
                BundleStorageRoiSummary(
                    bundleId = resolved.bundle.id,
                    name = resolved.bundle.name,
                    sectionType = resolved.bundle.sectionType,
                    members = toBundleMemberRefs(resolved.activeSections, serversById),
                    itemCount = acc.itemCount,
                    totalSizeBytes = acc.totalSizeBytes,
                    watchDurationSec = acc.watchDurationSec,
                    playCount = acc.playCount,
                    watchHoursPerTiB = bundleWatchHoursPerTiB(acc.watchDurationSec, acc.totalSizeBytes),
                    activeSizeBytes = acc.activeSizeBytes,
                    archiveSizeBytes = acc.archiveSizeBytes,
                    neverPlayedSizeBytes = acc.neverPlayedSizeBytes,
                    dormantSizeBytes = acc.dormantSizeBytes,
                    activePercent = bundleNullablePercent(acc.activeSizeBytes, acc.totalSizeBytes),
                    archivePercent = bundleNullablePercent(acc.archiveSizeBytes, acc.totalSizeBytes),
                    neverPlayedPercent = bundleNullablePercent(acc.neverPlayedSizeBytes, acc.totalSizeBytes),
                )
            }.sortedWith(
                compareByDescending<BundleStorageRoiSummary> { it.totalSizeBytes }
                    .thenByDescending { it.watchDurationSec }
                    .thenBy { it.name.lowercase() },
            )

    val sectionSummaries =
        standaloneSections
            .map { section ->
                val acc = perStandalone[section.serverId to section.sectionKey] ?: BundleRoiAccumulator()
                val server = serversById[section.serverId]
                SectionStorageRoiSummary(
                    serverId = section.serverId,
                    serverName = server?.name?.normalizedDisplayName(),
                    serverType = server?.serverType?.lowercase(),
                    sectionKey = section.sectionKey,
                    title = section.title,
                    sectionType = section.sectionType,
                    itemCount = acc.itemCount,
                    totalSizeBytes = acc.totalSizeBytes,
                    watchDurationSec = acc.watchDurationSec,
                    playCount = acc.playCount,
                    watchHoursPerTiB = bundleWatchHoursPerTiB(acc.watchDurationSec, acc.totalSizeBytes),
                    activeSizeBytes = acc.activeSizeBytes,
                    archiveSizeBytes = acc.archiveSizeBytes,
                    neverPlayedSizeBytes = acc.neverPlayedSizeBytes,
                    dormantSizeBytes = acc.dormantSizeBytes,
                    activePercent = bundleNullablePercent(acc.activeSizeBytes, acc.totalSizeBytes),
                    archivePercent = bundleNullablePercent(acc.archiveSizeBytes, acc.totalSizeBytes),
                    neverPlayedPercent = bundleNullablePercent(acc.neverPlayedSizeBytes, acc.totalSizeBytes),
                )
            }.sortedWith(
                compareByDescending<SectionStorageRoiSummary> { it.totalSizeBytes }
                    .thenByDescending { it.watchDurationSec }
                    .thenBy { it.title.lowercase() }
                    .thenBy { it.serverId }
                    .thenBy { it.sectionKey },
            )

    return LibraryStorageRoi(
        range = rangeLabel,
        totalSizeBytes = overall.totalSizeBytes,
        itemCount = overall.itemCount,
        watchDurationSec = overall.watchDurationSec,
        playCount = overall.playCount,
        watchHoursPerTiB = bundleWatchHoursPerTiB(overall.watchDurationSec, overall.totalSizeBytes),
        activeSizeBytes = overall.activeSizeBytes,
        archiveSizeBytes = overall.archiveSizeBytes,
        neverPlayedSizeBytes = overall.neverPlayedSizeBytes,
        dormantSizeBytes = overall.dormantSizeBytes,
        activePercent = bundleNullablePercent(overall.activeSizeBytes, overall.totalSizeBytes),
        archivePercent = bundleNullablePercent(overall.archiveSizeBytes, overall.totalSizeBytes),
        neverPlayedPercent = bundleNullablePercent(overall.neverPlayedSizeBytes, overall.totalSizeBytes),
        sections = sectionSummaries,
        bundles = bundleSummaries,
        qualityTiers = buildBundleQualityTiers(perTier),
    )
}

internal fun buildSingleBundleStorageRoi(
    rangeLabel: String,
    resolved: ResolvedActiveBundle,
    buckets: List<BundleStorageRoiBucketRecord>,
    serverShares: List<BundleServerWatchShareRecord>,
    serversById: Map<String, MediaServerRecord>,
): BundleStorageRoi {
    val total = BundleRoiAccumulator()
    val perTier = linkedMapOf<String, BundleRoiAccumulator>()
    val includeTiers = resolved.bundle.sectionType.trim().lowercase() !in BUNDLE_NON_VIDEO_TYPES
    for (bucket in buckets) {
        total.add(bucket)
        if (includeTiers) {
            perTier.getOrPut(normalizeStorageRoiTier(bucket.videoResolution)) { BundleRoiAccumulator() }.add(bucket)
        }
    }

    val sharesByKey = serverShares.associateBy { it.serverId to it.sectionKey }
    val totalWatchSec = serverShares.sumOf { it.watchDurationSec }
    val contributions =
        resolved.activeSections
            .map { section ->
                val share = sharesByKey[section.serverId to section.sectionKey]
                val server = serversById[section.serverId]
                val watchSec = share?.watchDurationSec ?: 0L
                BundleServerWatchContribution(
                    serverId = section.serverId,
                    serverName = server?.name?.normalizedDisplayName(),
                    serverType = server?.serverType?.lowercase(),
                    sectionKey = section.sectionKey,
                    title = section.title,
                    playCount = share?.playCount ?: 0L,
                    watchDurationSec = watchSec,
                    watchSharePercent = bundleSharePercent(watchSec, totalWatchSec),
                    itemCount = share?.itemCount ?: section.itemCount,
                    totalSizeBytes = share?.totalSizeBytes ?: section.totalSizeBytes,
                )
            }.sortedWith(
                compareByDescending<BundleServerWatchContribution> { it.watchDurationSec }
                    .thenByDescending { it.playCount }
                    .thenBy { it.serverName?.lowercase() ?: it.serverId },
            )

    return BundleStorageRoi(
        range = rangeLabel,
        bundleId = resolved.bundle.id,
        name = resolved.bundle.name,
        sectionType = resolved.bundle.sectionType,
        members = toBundleMemberRefs(resolved.activeSections, serversById),
        itemCount = total.itemCount,
        totalSizeBytes = total.totalSizeBytes,
        watchDurationSec = total.watchDurationSec,
        playCount = total.playCount,
        watchHoursPerTiB = bundleWatchHoursPerTiB(total.watchDurationSec, total.totalSizeBytes),
        activeSizeBytes = total.activeSizeBytes,
        archiveSizeBytes = total.archiveSizeBytes,
        neverPlayedSizeBytes = total.neverPlayedSizeBytes,
        dormantSizeBytes = total.dormantSizeBytes,
        activePercent = bundleNullablePercent(total.activeSizeBytes, total.totalSizeBytes),
        archivePercent = bundleNullablePercent(total.archiveSizeBytes, total.totalSizeBytes),
        neverPlayedPercent = bundleNullablePercent(total.neverPlayedSizeBytes, total.totalSizeBytes),
        qualityTiers = if (includeTiers) buildBundleQualityTiers(perTier) else emptyList(),
        serverContributions = contributions,
    )
}

private fun buildBundleQualityTiers(
    perTier: Map<String, BundleRoiAccumulator>,
): List<StorageRoiQualityTier> {
    val totalTierSizeBytes = perTier.values.sumOf { it.totalSizeBytes }
    val totalTierWatchSec = perTier.values.sumOf { it.watchDurationSec }
    return BUNDLE_QUALITY_TIER_ORDER.mapNotNull { tier ->
        val acc = perTier[tier] ?: return@mapNotNull null
        if (acc.itemCount <= 0 && acc.totalSizeBytes <= 0L) return@mapNotNull null
        val directVideoPlays = (acc.playCount - acc.videoTranscodePlayCount).coerceAtLeast(0L)
        StorageRoiQualityTier(
            tier = tier,
            itemCount = acc.itemCount,
            sizeBytes = acc.totalSizeBytes,
            sizeSharePercent = bundleSharePercent(acc.totalSizeBytes, totalTierSizeBytes),
            watchDurationSec = acc.watchDurationSec,
            watchSharePercent = bundleSharePercent(acc.watchDurationSec, totalTierWatchSec),
            playCount = acc.playCount,
            watchHoursPerTiB = bundleWatchHoursPerTiB(acc.watchDurationSec, acc.totalSizeBytes),
            activeSizeBytes = acc.activeSizeBytes,
            archiveSizeBytes = acc.archiveSizeBytes,
            neverPlayedSizeBytes = acc.neverPlayedSizeBytes,
            dormantSizeBytes = acc.dormantSizeBytes,
            activePercent = bundleNullablePercent(acc.activeSizeBytes, acc.totalSizeBytes),
            archivePercent = bundleNullablePercent(acc.archiveSizeBytes, acc.totalSizeBytes),
            neverPlayedPercent = bundleNullablePercent(acc.neverPlayedSizeBytes, acc.totalSizeBytes),
            directVideoPlayCount = directVideoPlays,
            videoTranscodePlayCount = acc.videoTranscodePlayCount,
            downscaledPlayCount = acc.downscaledPlayCount,
            videoTranscodePercent = bundleNullablePercent(acc.videoTranscodePlayCount, acc.playCount),
            downscaledPercent = bundleNullablePercent(acc.downscaledPlayCount, acc.playCount),
        )
    }
}

private fun bundleWatchHoursPerTiB(
    watchDurationSec: Long,
    sizeBytes: Long,
): Double? {
    if (sizeBytes <= 0L) return null
    val watchHours = watchDurationSec.toDouble() / BUNDLE_SECONDS_PER_HOUR
    val tib = sizeBytes.toDouble() / BUNDLE_BYTES_PER_TIB
    return round((watchHours / tib) * BUNDLE_TWO_DECIMALS) / BUNDLE_TWO_DECIMALS
}

private fun bundleNullablePercent(
    part: Long,
    total: Long,
): Double? {
    if (total <= 0L) return null
    val clamped = ((part.toDouble() / total.toDouble()) * BUNDLE_PERCENT_SCALE).coerceIn(0.0, BUNDLE_PERCENT_SCALE)
    return round(clamped * BUNDLE_ONE_DECIMAL) / BUNDLE_ONE_DECIMAL
}

private fun bundleSharePercent(
    part: Long,
    total: Long,
): Double {
    if (total <= 0L || part <= 0L) return 0.0
    val clamped = ((part.toDouble() / total.toDouble()) * BUNDLE_PERCENT_SCALE).coerceIn(0.0, BUNDLE_PERCENT_SCALE)
    return round(clamped * BUNDLE_ONE_DECIMAL) / BUNDLE_ONE_DECIMAL
}
