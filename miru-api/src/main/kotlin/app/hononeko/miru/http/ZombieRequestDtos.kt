package app.hononeko.miru.http

import app.hononeko.miru.service.ZombieRequestItem
import app.hononeko.miru.service.ZombieRequesterBreakdownItem
import app.hononeko.miru.service.ZombieRequestsResult
import kotlinx.serialization.Serializable

@Serializable
data class ZombieRequesterBreakdownResponse(
    val requesterKey: String,
    val displayName: String,
    val miruUserId: String? = null,
    val miruAccountId: String? = null,
    val requesterMatched: Boolean,
    val zombieCount: Int,
    val totalReclaimableBytes: Long,
)

@Serializable
data class ZombieRequestItemResponse(
    val requestId: Long,
    val id: String? = null,
    val sourceType: String? = null,
    val sourceName: String? = null,
    val externalRequestId: String? = null,
    val mediaType: String,
    val is4k: Boolean,
    val tmdbId: Long? = null,
    val seerrUrl: String? = null,
    val externalUrl: String? = null,
    val title: String,
    val year: Int? = null,
    val ratingKey: String,
    val serverId: String,
    val serverName: String? = null,
    val serverType: String? = null,
    val thumbUrl: String? = null,
    val fileSizeBytes: Long? = null,
    val videoResolution: String? = null,
    val episodeCount: Int? = null,
    val requesterKey: String,
    val requesterDisplayName: String,
    val miruUserId: String? = null,
    val miruAccountId: String? = null,
    val requesterMatched: Boolean,
    val requestedAtMs: Long,
    val availableAtMs: Long,
    val daysSinceAvailable: Int,
    val totalPlayCount: Long,
    val requesterPlayCount: Long,
)

@Serializable
data class ZombieRequestsResponse(
    val seerrConfigured: Boolean,
    val seerrEnabled: Boolean,
    val cachedRequestCount: Long,
    val unwatchedDays: Int,
    val scope: String,
    val sort: String,
    val totalZombieCount: Int,
    val totalReclaimableBytes: Long,
    val requesterBreakdown: List<ZombieRequesterBreakdownResponse>,
    val items: List<ZombieRequestItemResponse>,
)

fun ZombieRequesterBreakdownItem.toResponse(): ZombieRequesterBreakdownResponse =
    ZombieRequesterBreakdownResponse(
        requesterKey = requesterKey,
        displayName = displayName,
        miruUserId = miruUserId,
        miruAccountId = miruAccountId,
        requesterMatched = requesterMatched,
        zombieCount = zombieCount,
        totalReclaimableBytes = totalReclaimableBytes,
    )

fun ZombieRequestItem.toResponse(): ZombieRequestItemResponse =
    ZombieRequestItemResponse(
        requestId = requestId,
        id = id,
        sourceType = sourceType,
        sourceName = sourceName,
        externalRequestId = externalRequestId,
        mediaType = mediaType.wireValue,
        is4k = is4k,
        tmdbId = tmdbId,
        seerrUrl = seerrUrl,
        externalUrl = externalUrl,
        title = title,
        year = year,
        ratingKey = ratingKey,
        serverId = serverId,
        serverName = serverName,
        serverType = serverType,
        thumbUrl = buildThumbUrl(ratingKey, thumbPath, serverId),
        fileSizeBytes = fileSizeBytes,
        videoResolution = videoResolution,
        episodeCount = episodeCount,
        requesterKey = requesterKey,
        requesterDisplayName = requesterDisplayName,
        miruUserId = miruUserId,
        miruAccountId = miruAccountId,
        requesterMatched = requesterMatched,
        requestedAtMs = requestedAtMs,
        availableAtMs = availableAtMs,
        daysSinceAvailable = daysSinceAvailable,
        totalPlayCount = totalPlayCount,
        requesterPlayCount = requesterPlayCount,
    )

fun ZombieRequestsResult.toResponse(): ZombieRequestsResponse =
    ZombieRequestsResponse(
        seerrConfigured = seerrConfigured,
        seerrEnabled = seerrEnabled,
        cachedRequestCount = cachedRequestCount,
        unwatchedDays = unwatchedDays,
        scope = scope.wireValue,
        sort = sort.wireValue,
        totalZombieCount = totalZombieCount,
        totalReclaimableBytes = totalReclaimableBytes,
        requesterBreakdown = requesterBreakdown.map { it.toResponse() },
        items = items.map { it.toResponse() },
    )
