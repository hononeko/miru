package app.hononeko.miru.http

import app.hononeko.miru.analytics.http.HistoryPlayerDto
import app.hononeko.miru.analytics.http.HistoryStreamTechDto
import app.hononeko.miru.domain.PlayerPlatformNormalizer
import app.hononeko.miru.domain.normalizedDisplayName
import app.hononeko.miru.issues.CanonicalIssueActivity
import app.hononeko.miru.issues.CanonicalIssueClientObservations
import app.hononeko.miru.issues.CanonicalIssueFile
import app.hononeko.miru.issues.CanonicalIssuePlaybackContext
import app.hononeko.miru.issues.CanonicalIssueReport
import app.hononeko.miru.issues.CanonicalIssueSubtitle
import app.hononeko.miru.issues.CanonicalIssueVersion
import app.hononeko.miru.persistence.model.ReportedIssueCorrelatedPlayRecord
import app.hononeko.miru.service.ReportedIssueCounts
import app.hononeko.miru.service.ReportedIssueDetailResult
import app.hononeko.miru.service.ReportedIssueExternalLink
import app.hononeko.miru.service.ReportedIssueItem
import app.hononeko.miru.service.ReportedIssueListResult
import app.hononeko.miru.service.ReportedIssueSourceInfo
import app.hononeko.miru.service.ReportedIssueSourceSyncOutcome
import app.hononeko.miru.service.ReportedIssueSummaryResult
import app.hononeko.miru.service.ReportedIssueSyncSummary
import kotlinx.serialization.Serializable

@Serializable
data class ReportedIssueCountsDto(
    val openCount: Int,
    val resolvedCount: Int,
    val dismissedCount: Int,
    val totalCount: Int,
)

@Serializable
data class ReportedIssueSummaryResponse(
    val hasSources: Boolean,
    val configuredSourceCount: Int,
    val enabledSourceCount: Int,
    val openCount: Int,
    val resolvedCount: Int,
    val dismissedCount: Int,
    val totalCount: Int,
)

@Serializable
data class ReportedIssueSourceInfoDto(
    val sourceType: String,
    val sourceInstanceId: String,
    val displayName: String,
    val serverId: String? = null,
    val reportingEnabled: Boolean,
    val accessMode: String,
    val effectiveDecisions: List<String> = emptyList(),
    val openCount: Int? = null,
    val resolvedCount: Int? = null,
    val dismissedCount: Int? = null,
    val externalUrl: String? = null,
    val lastSyncedAtMs: Long? = null,
    val lastError: String? = null,
)

@Serializable
data class ReportedIssueExternalLinkDto(
    val sourceType: String,
    val sourceInstanceId: String,
    val displayName: String,
    val externalIssueId: String,
    val externalUrl: String,
)

@Serializable
data class ReportedIssueVersionDto(
    val fileId: String? = null,
    val label: String? = null,
    val edition: String? = null,
    val resolution: String? = null,
    val videoCodec: String? = null,
    val hdr: Boolean? = null,
)

@Serializable
data class ReportedIssueSubtitleDto(
    val trackId: String? = null,
    val language: String? = null,
    val codec: String? = null,
    val format: String? = null,
    val source: String? = null,
    val delivery: String? = null,
    val forced: Boolean? = null,
    val hearingImpaired: Boolean? = null,
)

@Serializable
data class ReportedIssuePlaybackContextDto(
    val playbackSessionId: String? = null,
    val ended: Boolean? = null,
    val playMethod: String? = null,
    val clientName: String? = null,
    val clientVersion: String? = null,
    val clientBuild: String? = null,
    val devicePlatform: String? = null,
    val adaptationReasons: List<String> = emptyList(),
    val targetResolution: String? = null,
    val targetVideoCodec: String? = null,
    val targetAudioCodec: String? = null,
    val targetBitrateKbps: Int? = null,
    val outputContainer: String? = null,
    val outputProtocol: String? = null,
    val hardwareAccel: String? = null,
    val toneMapMode: String? = null,
    val videoDecision: String? = null,
    val audioDecision: String? = null,
    val endReason: String? = null,
    val subtitle: ReportedIssueSubtitleDto? = null,
)

@Serializable
data class ReportedIssueClientObservationsDto(
    val decodeEngine: String? = null,
    val droppedFrames: Long? = null,
    val subtitleDelayMs: Long? = null,
)

@Serializable
data class ReportedIssueReportDto(
    val id: String,
    val reporterDisplayName: String? = null,
    val externalUserId: String? = null,
    val description: String,
    val positionMs: Long? = null,
    val playbackContext: ReportedIssuePlaybackContextDto? = null,
    val clientObservations: ReportedIssueClientObservationsDto? = null,
    val createdAtMs: Long,
)

@Serializable
data class ReportedIssueActivityDto(
    val id: String,
    val kind: String,
    val audience: String? = null,
    val authorRole: String? = null,
    val authorName: String? = null,
    val body: String,
    val statusFrom: String? = null,
    val statusTo: String? = null,
    val reportId: String? = null,
    val createdAtMs: Long,
)

@Serializable
data class ReportedIssueFileDto(
    val fileId: String,
    val filePath: String,
    val libraryName: String? = null,
    val label: String? = null,
    val edition: String? = null,
    val resolution: String? = null,
    val hdr: Boolean = false,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val container: String? = null,
    val fileSizeBytes: Long? = null,
    val present: Boolean = true,
)

@Serializable
data class ReportedIssueCorrelatedPlayDto(
    val id: String,
    val serverId: String,
    val userId: String,
    val username: String? = null,
    val displayName: String? = null,
    val userDeactivated: Boolean = false,
    val ratingKey: String,
    val mediaType: String,
    val title: String,
    val parentIndex: Int? = null,
    val mediaIndex: Int? = null,
    val durationMs: Long,
    val viewOffsetMs: Long,
    val watchedDurationSec: Int,
    val pausedDurationSec: Int,
    val completionPercent: Double,
    val isWatched: Boolean,
    val startedAtMs: Long,
    val stoppedAtMs: Long,
    val streamTech: HistoryStreamTechDto,
    val player: HistoryPlayerDto,
    val matchedBySessionId: Boolean = false,
)

@Serializable
data class ReportedIssueItemDto(
    val id: String,
    val sourceType: String,
    val sourceInstanceId: String,
    val sourceDisplayName: String,
    val serverId: String? = null,
    val externalIssueId: String,
    val revision: String? = null,
    val status: String,
    val category: String,
    val mediaType: String,
    val title: String,
    val episodeTitle: String? = null,
    val year: Int? = null,
    val seasonNumber: Int? = null,
    val episodeNumber: Int? = null,
    val tmdbId: Long? = null,
    val tvdbId: Long? = null,
    val imdbId: String? = null,
    val mediaEntityId: Long? = null,
    val liveServerId: String? = null,
    val liveRatingKey: String? = null,
    val thumbUrl: String? = null,
    val mediaAvailable: Boolean = false,
    val reporterDisplayName: String,
    val miruUserId: String? = null,
    val miruAccountId: String? = null,
    val reporterMatched: Boolean = false,
    val reportCount: Int = 1,
    val summaryText: String? = null,
    val resolutionNote: String? = null,
    val externalUrl: String? = null,
    val mirroredSources: List<ReportedIssueExternalLinkDto> = emptyList(),
    val sourceAccessMode: String = "FULL",
    val allowedDecisions: List<String> = emptyList(),
    val trackerManaged: Boolean = false,
    val supportsInternalNotes: Boolean = false,
    val reportedAtMs: Long,
    val updatedAtMs: Long,
    val resolvedAtMs: Long? = null,
    val syncedAtMs: Long,
)

@Serializable
data class ReportedIssueActionRequest(
    val note: String? = null,
    val expectedRevision: String? = null,
)

@Serializable
data class ReportedIssueReopenRequest(
    val expectedRevision: String? = null,
)

@Serializable
data class ReportedIssueReplyRequest(
    val message: String,
    val targetReportId: String? = null,
    val reporterVisible: Boolean = true,
)

@Serializable
data class ReportedIssueListResponse(
    val items: List<ReportedIssueItemDto>,
    val totalCount: Int,
    val page: Int,
    val pageSize: Int,
    val counts: ReportedIssueCountsDto,
    val sources: List<ReportedIssueSourceInfoDto>,
    val unconfiguredSources: List<UnconfiguredRequestSourceDto> = emptyList(),
)

@Serializable
data class ReportedIssueDetailResponse(
    val item: ReportedIssueItemDto,
    val version: ReportedIssueVersionDto? = null,
    val reports: List<ReportedIssueReportDto> = emptyList(),
    val activity: List<ReportedIssueActivityDto> = emptyList(),
    val files: List<ReportedIssueFileDto> = emptyList(),
    val folderPaths: List<String> = emptyList(),
    val externalLinks: List<ReportedIssueExternalLinkDto> = emptyList(),
    val recentPlays: List<ReportedIssueCorrelatedPlayDto> = emptyList(),
)

@Serializable
data class ReportedIssueSourceSyncOutcomeDto(
    val sourceType: String,
    val sourceInstanceId: String,
    val displayName: String,
    val accessMode: String,
    val syncedCount: Int = 0,
    val detailsFetched: Int = 0,
    val matchedMediaCount: Int = 0,
    val matchedUserCount: Int = 0,
    val prunedCount: Int = 0,
    val pagesFetched: Int = 0,
    val skipped: Boolean = false,
    val error: String? = null,
)

@Serializable
data class ReportedIssueSyncResponse(
    val syncedCount: Int,
    val detailsFetched: Int,
    val matchedMediaCount: Int,
    val matchedUserCount: Int,
    val prunedCount: Int,
    val pagesFetched: Int,
    val sourcesAttempted: Int,
    val sourcesSucceeded: Int,
    val sourcesFailed: Int,
    val skippedReason: String? = null,
    val summary: String,
    val sources: List<ReportedIssueSourceSyncOutcomeDto> = emptyList(),
)

fun ReportedIssueCounts.toDto(): ReportedIssueCountsDto =
    ReportedIssueCountsDto(
        openCount = openCount,
        resolvedCount = resolvedCount,
        dismissedCount = dismissedCount,
        totalCount = totalCount,
    )

fun ReportedIssueSummaryResult.toResponse(): ReportedIssueSummaryResponse =
    ReportedIssueSummaryResponse(
        hasSources = hasSources,
        configuredSourceCount = configuredSourceCount,
        enabledSourceCount = enabledSourceCount,
        openCount = counts.openCount,
        resolvedCount = counts.resolvedCount,
        dismissedCount = counts.dismissedCount,
        totalCount = counts.totalCount,
    )

fun ReportedIssueSourceInfo.toDto(): ReportedIssueSourceInfoDto =
    ReportedIssueSourceInfoDto(
        sourceType = sourceType,
        sourceInstanceId = sourceInstanceId,
        displayName = displayName,
        serverId = serverId,
        reportingEnabled = reportingEnabled,
        accessMode = accessMode.name,
        effectiveDecisions = effectiveDecisions.map { it.wireValue }.sorted(),
        openCount = openCount,
        resolvedCount = resolvedCount,
        dismissedCount = dismissedCount,
        externalUrl = externalUrl,
        lastSyncedAtMs = lastSyncedAtMs,
        lastError = lastError,
    )

fun ReportedIssueExternalLink.toDto(): ReportedIssueExternalLinkDto =
    ReportedIssueExternalLinkDto(
        sourceType = sourceType,
        sourceInstanceId = sourceInstanceId,
        displayName = displayName,
        externalIssueId = externalIssueId,
        externalUrl = externalUrl,
    )

fun CanonicalIssueVersion.toDto(): ReportedIssueVersionDto =
    ReportedIssueVersionDto(
        fileId = fileId,
        label = label,
        edition = edition,
        resolution = resolution,
        videoCodec = videoCodec,
        hdr = hdr,
    )

fun CanonicalIssueSubtitle.toDto(): ReportedIssueSubtitleDto =
    ReportedIssueSubtitleDto(
        trackId = trackId,
        language = language,
        codec = codec,
        format = format,
        source = source,
        delivery = delivery,
        forced = forced,
        hearingImpaired = hearingImpaired,
    )

fun CanonicalIssuePlaybackContext.toDto(): ReportedIssuePlaybackContextDto =
    ReportedIssuePlaybackContextDto(
        playbackSessionId = playbackSessionId,
        ended = ended,
        playMethod = playMethod,
        clientName = clientName,
        clientVersion = clientVersion,
        clientBuild = clientBuild,
        devicePlatform = devicePlatform,
        adaptationReasons = adaptationReasons,
        targetResolution = targetResolution,
        targetVideoCodec = targetVideoCodec,
        targetAudioCodec = targetAudioCodec,
        targetBitrateKbps = targetBitrateKbps,
        outputContainer = outputContainer,
        outputProtocol = outputProtocol,
        hardwareAccel = hardwareAccel,
        toneMapMode = toneMapMode,
        videoDecision = videoDecision,
        audioDecision = audioDecision,
        endReason = endReason,
        subtitle = subtitle?.toDto(),
    )

fun CanonicalIssueClientObservations.toDto(): ReportedIssueClientObservationsDto =
    ReportedIssueClientObservationsDto(
        decodeEngine = decodeEngine,
        droppedFrames = droppedFrames,
        subtitleDelayMs = subtitleDelayMs,
    )

fun CanonicalIssueReport.toDto(): ReportedIssueReportDto =
    ReportedIssueReportDto(
        id = id,
        reporterDisplayName = reporter.displayName,
        externalUserId = reporter.externalUserId ?: reporter.externalProfileId,
        description = description,
        positionMs = positionMs,
        playbackContext = playbackContext?.toDto(),
        clientObservations = clientObservations?.toDto(),
        createdAtMs = createdAtMs,
    )

fun CanonicalIssueActivity.toDto(): ReportedIssueActivityDto =
    ReportedIssueActivityDto(
        id = id,
        kind = kind,
        audience = audience,
        authorRole = authorRole,
        authorName = authorName,
        body = body,
        statusFrom = statusFrom,
        statusTo = statusTo,
        reportId = reportId,
        createdAtMs = createdAtMs,
    )

fun CanonicalIssueFile.toDto(): ReportedIssueFileDto =
    ReportedIssueFileDto(
        fileId = fileId,
        filePath = filePath,
        libraryName = libraryName,
        label = label,
        edition = edition,
        resolution = resolution,
        hdr = hdr,
        videoCodec = videoCodec,
        audioCodec = audioCodec,
        container = container,
        fileSizeBytes = fileSizeBytes,
        present = present,
    )

fun ReportedIssueCorrelatedPlayRecord.toDto(): ReportedIssueCorrelatedPlayDto =
    ReportedIssueCorrelatedPlayDto(
        id = id,
        serverId = serverId,
        userId = userId,
        username = username,
        displayName =
            accountDisplayName.normalizedDisplayName()
                ?: alias.normalizedDisplayName()
                ?: displayName.normalizedDisplayName()
                ?: username.normalizedDisplayName(),
        userDeactivated = userDeactivated,
        ratingKey = ratingKey,
        mediaType = mediaType,
        title = title,
        parentIndex = parentIndex,
        mediaIndex = mediaIndex,
        durationMs = durationMs,
        viewOffsetMs = viewOffsetMs,
        watchedDurationSec = watchedDurationSec,
        pausedDurationSec = pausedDurationSec,
        completionPercent = completionPercent,
        isWatched = isWatched,
        startedAtMs = startedAtMs,
        stoppedAtMs = stoppedAtMs,
        streamTech =
            HistoryStreamTechDto(
                streamDecision = streamDecision,
                videoDecision = videoDecision,
                audioDecision = audioDecision,
                hwTranscode = hwTranscode,
                videoCodec = videoCodec,
                audioCodec = audioCodec,
                videoResolution = videoResolution,
                bandwidthKbps = bandwidthKbps,
                transcodeVideoCodec = transcodeVideoCodec,
                transcodeAudioCodec = transcodeAudioCodec,
                container = container,
                transcodeContainer = transcodeContainer,
                subtitleDecision = subtitleDecision,
            ),
        player =
            HistoryPlayerDto(
                playerName = playerName,
                playerPlatform =
                    PlayerPlatformNormalizer.resolvePlatform(
                        platform = playerPlatform,
                        product = playerProduct,
                        title = playerName,
                    ),
                playerProduct = playerProduct,
                playerMachineId = playerMachineId,
                ipAddress = ipAddress,
                location = location,
            ),
        matchedBySessionId = matchedBySessionId,
    )

fun ReportedIssueItem.toDto(): ReportedIssueItemDto =
    ReportedIssueItemDto(
        id = id,
        sourceType = sourceType,
        sourceInstanceId = sourceInstanceId,
        sourceDisplayName = sourceDisplayName,
        serverId = serverId,
        externalIssueId = externalIssueId,
        revision = revision,
        status = status.wireValue,
        category = category.wireValue,
        mediaType = mediaType.wireValue,
        title = title,
        episodeTitle = episodeTitle,
        year = year,
        seasonNumber = seasonNumber,
        episodeNumber = episodeNumber,
        tmdbId = tmdbId,
        tvdbId = tvdbId,
        imdbId = imdbId,
        mediaEntityId = mediaEntityId,
        liveServerId = liveServerId,
        liveRatingKey = liveRatingKey,
        thumbUrl = thumbUrl,
        mediaAvailable = mediaAvailable,
        reporterDisplayName = reporterDisplayName,
        miruUserId = miruUserId,
        miruAccountId = miruAccountId,
        reporterMatched = reporterMatched,
        reportCount = reportCount,
        summaryText = summaryText,
        resolutionNote = resolutionNote,
        externalUrl = externalUrl,
        mirroredSources = mirroredSources.map { it.toDto() },
        sourceAccessMode = sourceAccessMode.name,
        allowedDecisions = allowedDecisions.map { it.wireValue }.sorted(),
        trackerManaged = trackerManaged,
        supportsInternalNotes = supportsInternalNotes,
        reportedAtMs = reportedAtMs,
        updatedAtMs = updatedAtMs,
        resolvedAtMs = resolvedAtMs,
        syncedAtMs = syncedAtMs,
    )

fun ReportedIssueListResult.toResponse(): ReportedIssueListResponse =
    ReportedIssueListResponse(
        items = items.map { it.toDto() },
        totalCount = totalCount,
        page = page,
        pageSize = pageSize,
        counts = counts.toDto(),
        sources = sources.map { it.toDto() },
        unconfiguredSources = unconfiguredSources.map { it.toDto() },
    )

fun ReportedIssueDetailResult.toResponse(): ReportedIssueDetailResponse =
    ReportedIssueDetailResponse(
        item = item.toDto(),
        version = version?.toDto(),
        reports = reports.map { it.toDto() },
        activity = activity.map { it.toDto() },
        files = files.map { it.toDto() },
        folderPaths = folderPaths,
        externalLinks = externalLinks.map { it.toDto() },
        recentPlays = recentPlays.map { it.toDto() },
    )

fun ReportedIssueSourceSyncOutcome.toDto(): ReportedIssueSourceSyncOutcomeDto =
    ReportedIssueSourceSyncOutcomeDto(
        sourceType = sourceType,
        sourceInstanceId = sourceInstanceId,
        displayName = displayName,
        accessMode = accessMode.name,
        syncedCount = syncedCount,
        detailsFetched = detailsFetched,
        matchedMediaCount = matchedMediaCount,
        matchedUserCount = matchedUserCount,
        prunedCount = prunedCount,
        pagesFetched = pagesFetched,
        skipped = skipped,
        error = error,
    )

fun ReportedIssueSyncSummary.toResponse(): ReportedIssueSyncResponse =
    ReportedIssueSyncResponse(
        syncedCount = syncedCount,
        detailsFetched = detailsFetched,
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
