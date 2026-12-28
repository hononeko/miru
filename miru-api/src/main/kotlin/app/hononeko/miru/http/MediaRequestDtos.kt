package app.hononeko.miru.http

import app.hononeko.miru.canonical.CanonicalUnconfiguredSource
import app.hononeko.miru.requests.CanonicalRequestDownload
import app.hononeko.miru.requests.CanonicalRequestEvent
import app.hononeko.miru.requests.CanonicalRequestSeasonProgress
import app.hononeko.miru.requests.CanonicalRequestTarget
import app.hononeko.miru.service.MediaRequestConfigResult
import app.hononeko.miru.service.MediaRequestDetailResult
import app.hononeko.miru.service.MediaRequestItem
import app.hononeko.miru.service.MediaRequestListResult
import app.hononeko.miru.service.MediaRequestMirroredSourceInfo
import app.hononeko.miru.service.MediaRequestQueueCounts
import app.hononeko.miru.service.MediaRequestSourceConfigItem
import app.hononeko.miru.service.MediaRequestSourceInfo
import app.hononeko.miru.service.MediaRequestSourceSyncOutcome
import app.hononeko.miru.service.MediaRequestSummaryResult
import app.hononeko.miru.service.MediaRequestSyncSummary
import kotlinx.serialization.Serializable

@Serializable
data class MediaRequestQueueCountsDto(
    val needsApproval: Int,
    val inProgress: Int,
    val failed: Int,
    val done: Int,
    val total: Int,
)

@Serializable
data class MediaRequestSummaryResponse(
    val hasSources: Boolean,
    val configuredSourceCount: Int,
    val enabledSourceCount: Int,
    val needsApproval: Int,
    val inProgress: Int,
    val failed: Int,
    val done: Int,
    val total: Int,
)

@Serializable
data class MediaRequestSourceInfoDto(
    val sourceType: String,
    val sourceInstanceId: String,
    val displayName: String,
    val serverId: String? = null,
    val requestsEnabled: Boolean,
    val accessMode: String,
    val effectiveDecisions: List<String> = emptyList(),
    val supportedDecisions: List<String> = emptyList(),
    val supportsDeclineReason: Boolean = false,
    val supportsCancelReason: Boolean = false,
    val supportsEvents: Boolean = false,
    val externalUrl: String? = null,
    val lastSyncedAtMs: Long? = null,
    val lastError: String? = null,
    val triageDisabledByAdmin: Boolean = false,
)

@Serializable
data class MediaRequestSourceConfigDto(
    val sourceType: String,
    val sourceInstanceId: String,
    val displayName: String,
    val serverId: String,
    val syncEnabled: Boolean,
    val allowTriage: Boolean,
    val showExternalUrlToViewers: Boolean,
    val hasExternalUrl: Boolean,
    val externalUrl: String? = null,
    val requestsEnabled: Boolean,
    val accessMode: String,
    val effectiveDecisions: List<String> = emptyList(),
    val supportedDecisions: List<String> = emptyList(),
    val cachedRequestCount: Long = 0L,
    val lastSyncedAtMs: Long? = null,
    val lastError: String? = null,
    val updatedAtMs: Long? = null,
    val usesManagedRealtimeKey: Boolean = false,
)

@Serializable
data class MediaRequestConfigResponse(
    val sources: List<MediaRequestSourceConfigDto>,
)

@Serializable
data class UpdateMediaRequestSourceConfigRequest(
    val syncEnabled: Boolean = true,
    val allowTriage: Boolean = true,
    val showExternalUrlToViewers: Boolean = false,
)

@Serializable
data class UnconfiguredRequestSourceDto(
    val providerType: String,
    val displayName: String,
)

@Serializable
data class MediaRequestDownloadDto(
    val phase: String,
    val downloads: Int = 0,
    val percent: Int? = null,
    val bytesLeft: Long? = null,
    val bytesTotal: Long? = null,
    val estimatedCompletionAtMs: Long? = null,
    val updatedAtMs: Long? = null,
)

@Serializable
data class MediaRequestTargetDto(
    val id: String,
    val quality: String? = null,
    val isAnime: Boolean = false,
    val status: String,
    val integrationKind: String? = null,
    val instanceName: String? = null,
    val routeName: String? = null,
    val externalId: String? = null,
    val externalStatus: String? = null,
    val lastError: String? = null,
    val download: MediaRequestDownloadDto? = null,
)

@Serializable
data class MediaRequestSeasonProgressDto(
    val seasonNumber: Int,
    val episodesAired: Int,
    val episodesAvailable: Int,
)

@Serializable
data class MediaRequestMirroredSourceDto(
    val sourceType: String,
    val sourceInstanceId: String,
    val displayName: String,
    val externalRequestId: String,
    val externalUrl: String? = null,
)

@Serializable
data class MediaRequestEventDto(
    val id: String,
    val type: String,
    val actorUserId: String? = null,
    val actorUsername: String? = null,
    val message: String? = null,
    val createdAtMs: Long,
)

@Serializable
data class MediaRequestItemDto(
    val id: String,
    val sourceType: String,
    val sourceInstanceId: String,
    val sourceDisplayName: String,
    val serverId: String? = null,
    val externalRequestId: String,
    val requestStatus: String,
    val queueView: String,
    val mediaStatus: String,
    val is4k: Boolean,
    val mediaType: String,
    val title: String,
    val year: Int? = null,
    val seasons: List<Int> = emptyList(),
    val seasonProgress: List<MediaRequestSeasonProgressDto> = emptyList(),
    val tmdbId: Long? = null,
    val tvdbId: Long? = null,
    val mediaEntityId: Long? = null,
    val liveServerId: String? = null,
    val liveRatingKey: String? = null,
    val thumbUrl: String? = null,
    val mediaAvailable: Boolean = false,
    val requesterDisplayName: String,
    val miruUserId: String? = null,
    val miruAccountId: String? = null,
    val requesterMatched: Boolean = false,
    val sourceOrigin: String,
    val outcomeReason: String? = null,
    val targets: List<MediaRequestTargetDto> = emptyList(),
    val download: MediaRequestDownloadDto? = null,
    val externalUrl: String? = null,
    val mirroredSources: List<MediaRequestMirroredSourceDto> = emptyList(),
    val availableDecisions: List<String> = emptyList(),
    val sourceAccessMode: String,
    val supportsDeclineReason: Boolean = false,
    val supportsCancelReason: Boolean = false,
    val requestedAtMs: Long,
    val approvedAtMs: Long? = null,
    val availableAtMs: Long? = null,
    val updatedAtMs: Long? = null,
    val syncedAtMs: Long,
)

@Serializable
data class MediaRequestListResponse(
    val items: List<MediaRequestItemDto>,
    val totalCount: Int,
    val page: Int,
    val pageSize: Int,
    val counts: MediaRequestQueueCountsDto,
    val sources: List<MediaRequestSourceInfoDto>,
    val unconfiguredSources: List<UnconfiguredRequestSourceDto> = emptyList(),
)

@Serializable
data class MediaRequestDetailResponse(
    val item: MediaRequestItemDto,
    val events: List<MediaRequestEventDto> = emptyList(),
    val eventsSupported: Boolean = false,
    val eventsError: String? = null,
)

@Serializable
data class MediaRequestDecisionRequest(
    val reason: String? = null,
)

@Serializable
data class MediaRequestSourceSyncOutcomeDto(
    val sourceType: String,
    val sourceInstanceId: String,
    val displayName: String,
    val accessMode: String,
    val syncedCount: Int = 0,
    val matchedMediaCount: Int = 0,
    val matchedUserCount: Int = 0,
    val prunedCount: Int = 0,
    val pagesFetched: Int = 0,
    val skipped: Boolean = false,
    val error: String? = null,
)

@Serializable
data class MediaRequestSyncResponse(
    val syncedCount: Int,
    val matchedMediaCount: Int,
    val matchedUserCount: Int,
    val prunedCount: Int,
    val pagesFetched: Int,
    val sourcesAttempted: Int,
    val sourcesSucceeded: Int,
    val sourcesFailed: Int,
    val skippedReason: String? = null,
    val summary: String,
    val sources: List<MediaRequestSourceSyncOutcomeDto> = emptyList(),
)

fun MediaRequestQueueCounts.toDto(): MediaRequestQueueCountsDto =
    MediaRequestQueueCountsDto(
        needsApproval = needsApproval,
        inProgress = inProgress,
        failed = failed,
        done = done,
        total = total,
    )

fun MediaRequestSummaryResult.toResponse(): MediaRequestSummaryResponse =
    MediaRequestSummaryResponse(
        hasSources = hasSources,
        configuredSourceCount = configuredSourceCount,
        enabledSourceCount = enabledSourceCount,
        needsApproval = counts.needsApproval,
        inProgress = counts.inProgress,
        failed = counts.failed,
        done = counts.done,
        total = counts.total,
    )

fun MediaRequestSourceInfo.toDto(): MediaRequestSourceInfoDto =
    MediaRequestSourceInfoDto(
        sourceType = sourceType,
        sourceInstanceId = sourceInstanceId,
        displayName = displayName,
        serverId = serverId,
        requestsEnabled = requestsEnabled,
        accessMode = accessMode.name,
        effectiveDecisions = effectiveDecisions.map { it.wireValue }.sorted(),
        supportedDecisions = supportedDecisions.map { it.wireValue }.sorted(),
        supportsDeclineReason = supportsDeclineReason,
        supportsCancelReason = supportsCancelReason,
        supportsEvents = supportsEvents,
        externalUrl = externalUrl,
        lastSyncedAtMs = lastSyncedAtMs,
        lastError = lastError,
        triageDisabledByAdmin = triageDisabledByAdmin,
    )

fun MediaRequestSourceConfigItem.toDto(): MediaRequestSourceConfigDto =
    MediaRequestSourceConfigDto(
        sourceType = sourceType,
        sourceInstanceId = sourceInstanceId,
        displayName = displayName,
        serverId = serverId,
        syncEnabled = syncEnabled,
        allowTriage = allowTriage,
        showExternalUrlToViewers = showExternalUrlToViewers,
        hasExternalUrl = hasExternalUrl,
        externalUrl = externalUrl,
        requestsEnabled = requestsEnabled,
        accessMode = accessMode.name,
        effectiveDecisions = effectiveDecisions.map { it.wireValue }.sorted(),
        supportedDecisions = supportedDecisions.map { it.wireValue }.sorted(),
        cachedRequestCount = cachedRequestCount,
        lastSyncedAtMs = lastSyncedAtMs,
        lastError = lastError,
        updatedAtMs = updatedAtMs,
        usesManagedRealtimeKey = usesManagedRealtimeKey,
    )

fun MediaRequestConfigResult.toResponse(): MediaRequestConfigResponse =
    MediaRequestConfigResponse(sources = sources.map { it.toDto() })

fun CanonicalUnconfiguredSource.toDto(): UnconfiguredRequestSourceDto =
    UnconfiguredRequestSourceDto(
        providerType = providerType,
        displayName = displayName,
    )

fun CanonicalRequestDownload.toDto(): MediaRequestDownloadDto =
    MediaRequestDownloadDto(
        phase = phase,
        downloads = downloads,
        percent = percent,
        bytesLeft = bytesLeft,
        bytesTotal = bytesTotal,
        estimatedCompletionAtMs = estimatedCompletionAtMs,
        updatedAtMs = updatedAtMs,
    )

fun CanonicalRequestTarget.toDto(): MediaRequestTargetDto =
    MediaRequestTargetDto(
        id = id,
        quality = quality,
        isAnime = isAnime,
        status = status,
        integrationKind = integrationKind,
        instanceName = instanceName,
        routeName = routeName,
        externalId = externalId,
        externalStatus = externalStatus,
        lastError = lastError,
        download = download?.toDto(),
    )

fun CanonicalRequestSeasonProgress.toDto(): MediaRequestSeasonProgressDto =
    MediaRequestSeasonProgressDto(
        seasonNumber = seasonNumber,
        episodesAired = episodesAired,
        episodesAvailable = episodesAvailable,
    )

fun MediaRequestMirroredSourceInfo.toDto(): MediaRequestMirroredSourceDto =
    MediaRequestMirroredSourceDto(
        sourceType = sourceType,
        sourceInstanceId = sourceInstanceId,
        displayName = displayName,
        externalRequestId = externalRequestId,
        externalUrl = externalUrl,
    )

fun CanonicalRequestEvent.toDto(): MediaRequestEventDto =
    MediaRequestEventDto(
        id = id,
        type = type,
        actorUserId = actorUserId,
        actorUsername = actorUsername,
        message = message,
        createdAtMs = createdAtMs,
    )

fun MediaRequestItem.toDto(): MediaRequestItemDto =
    MediaRequestItemDto(
        id = id,
        sourceType = sourceType,
        sourceInstanceId = sourceInstanceId,
        sourceDisplayName = sourceDisplayName,
        serverId = serverId,
        externalRequestId = externalRequestId,
        requestStatus = requestStatus.wireValue,
        queueView = queueView.wireValue,
        mediaStatus = mediaStatus.wireValue,
        is4k = is4k,
        mediaType = mediaType.wireValue,
        title = title,
        year = year,
        seasons = seasons,
        seasonProgress = seasonProgress.map { it.toDto() },
        tmdbId = tmdbId,
        tvdbId = tvdbId,
        mediaEntityId = mediaEntityId,
        liveServerId = liveServerId,
        liveRatingKey = liveRatingKey,
        thumbUrl = thumbUrl,
        mediaAvailable = mediaAvailable,
        requesterDisplayName = requesterDisplayName,
        miruUserId = miruUserId,
        miruAccountId = miruAccountId,
        requesterMatched = requesterMatched,
        sourceOrigin = sourceOrigin.wireValue,
        outcomeReason = outcomeReason,
        targets = targets.map { it.toDto() },
        download = download?.toDto(),
        externalUrl = externalUrl,
        mirroredSources = mirroredSources.map { it.toDto() },
        availableDecisions = availableDecisions.map { it.wireValue }.sorted(),
        sourceAccessMode = sourceAccessMode.name,
        supportsDeclineReason = supportsDeclineReason,
        supportsCancelReason = supportsCancelReason,
        requestedAtMs = requestedAtMs,
        approvedAtMs = approvedAtMs,
        availableAtMs = availableAtMs,
        updatedAtMs = updatedAtMs,
        syncedAtMs = syncedAtMs,
    )

fun MediaRequestListResult.toResponse(): MediaRequestListResponse =
    MediaRequestListResponse(
        items = items.map { it.toDto() },
        totalCount = totalCount,
        page = page,
        pageSize = pageSize,
        counts = counts.toDto(),
        sources = sources.map { it.toDto() },
        unconfiguredSources = unconfiguredSources.map { it.toDto() },
    )

fun MediaRequestDetailResult.toResponse(): MediaRequestDetailResponse =
    MediaRequestDetailResponse(
        item = item.toDto(),
        events = events.map { it.toDto() },
        eventsSupported = eventsSupported,
        eventsError = eventsError,
    )

fun MediaRequestSourceSyncOutcome.toDto(): MediaRequestSourceSyncOutcomeDto =
    MediaRequestSourceSyncOutcomeDto(
        sourceType = sourceType,
        sourceInstanceId = sourceInstanceId,
        displayName = displayName,
        accessMode = accessMode.name,
        syncedCount = syncedCount,
        matchedMediaCount = matchedMediaCount,
        matchedUserCount = matchedUserCount,
        prunedCount = prunedCount,
        pagesFetched = pagesFetched,
        skipped = skipped,
        error = error,
    )

fun MediaRequestSyncSummary.toResponse(): MediaRequestSyncResponse =
    MediaRequestSyncResponse(
        syncedCount = syncedCount,
        matchedMediaCount = matchedMediaCount,
        matchedUserCount = matchedUserCount,
        prunedCount = prunedCount,
        pagesFetched = pagesFetched,
        sourcesAttempted = sourcesAttempted,
        sourcesSucceeded = sourcesSucceeded,
        sourcesFailed = sourcesFailed,
        skippedReason = skippedReason,
        summary = formatJobSummary(),
        sources = sourceOutcomes.map { it.toDto() },
    )
