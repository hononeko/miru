package app.hononeko.miru.http

import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaTechnicalSpecs
import app.hononeko.miru.domain.PlayerPlatformNormalizer
import app.hononeko.miru.adapter.SeasonDetailsInfo
import app.hononeko.miru.adapter.SeriesOverviewInfo
import app.hononeko.miru.analytics.http.HistoryPlayerDto
import app.hononeko.miru.analytics.http.HistoryStreamTechDto
import app.hononeko.miru.persistence.model.MediaPlaySummary
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.service.MediaChildrenResult
import app.hononeko.miru.service.MediaDetailsResult
import app.hononeko.miru.service.MediaReportedIssueSummary
import app.hononeko.miru.service.MediaReportedIssuesContext
import app.hononeko.miru.service.MediaResolveResult
import app.hononeko.miru.service.MediaSeerrContext
import app.hononeko.miru.service.MediaSeerrRequestEntry
import app.hononeko.miru.service.MediaStatsResult
import app.hononeko.miru.service.MediaStatsUserEntry
import app.hononeko.miru.service.MediaStatsWindowEntry
import app.hononeko.miru.service.ResolvedMediaEntityEntry
import app.hononeko.miru.service.ResolvedMediaTargetEntry
import kotlinx.serialization.Serializable

private const val MILLIS_PER_SECOND = 1_000L

/**
 * Proxy URL for an item's background art. Plex points an episode's or season's `art` at its show's artwork
 * (`/library/metadata/<showKey>/art/<timestamp>`), so the rating key comes from the art path when it names one.
 */
fun buildArtUrl(
    ratingKey: String,
    artPath: String?,
    serverId: String? = null,
): String? = buildMediaArtworkUrl(ratingKey = ratingKey, artworkPath = artPath, kind = "art", serverId = serverId)

@Serializable
data class MediaTechnicalSpecsDto(
    val videoResolution: String? = null,
    val videoCodec: String? = null,
    val videoProfile: String? = null,
    val audioCodec: String? = null,
    val audioChannels: Int? = null,
    val container: String? = null,
    val bitrateKbps: Int? = null,
    val fileSizeBytes: Long? = null,
    val subtitleLanguages: List<String> = emptyList(),
)

@Serializable
data class SeriesOverviewDto(
    val ratingKey: String,
    val title: String,
    val year: Int? = null,
    val studio: String? = null,
    val contentRating: String? = null,
    val summary: String? = null,
    val genres: List<String> = emptyList(),
    val seasonCount: Int? = null,
    val episodeCount: Int? = null,
    val thumbUrl: String? = null,
)

@Serializable
data class SeasonDetailsDto(
    val ratingKey: String,
    val title: String,
    val seasonIndex: Int? = null,
    val year: Int? = null,
    val summary: String? = null,
    val episodeCount: Int? = null,
    val currentEpisodeIndex: Int? = null,
    val thumbUrl: String? = null,
)

@Serializable
data class MediaPlaySummaryDto(
    val totalPlays: Long,
    val uniqueUsers: Int,
    val lastWatchedAtMs: Long? = null,
    val lastWatchedUsername: String? = null,
    val averageCompletionPercent: Double? = null,
    val directPlay: Long,
    val directStream: Long,
    val transcode: Long,
    val hwTranscode: Long = 0L,
    val swTranscode: Long = 0L,
    val audioTranscode: Long = 0L,
    val totalWatchDurationSec: Long,
)

@Serializable
data class MediaRecentPlayDto(
    val id: String,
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
)

@Serializable
data class MediaSeerrRequestDto(
    val requestId: Long,
    val id: String? = null,
    val sourceType: String? = null,
    val sourceDisplayName: String? = null,
    val externalRequestId: String? = null,
    val externalUrl: String? = null,
    val is4k: Boolean,
    val requestStatus: String,
    val mediaStatus: String,
    val requesterDisplayName: String,
    val miruUserId: String? = null,
    val miruAccountId: String? = null,
    val requesterMatched: Boolean = false,
    val requestedByViewer: Boolean = false,
    val requestedAtMs: Long,
    val availableAtMs: Long? = null,
)

@Serializable
data class MediaSeerrContextDto(
    val seerrUrl: String? = null,
    val tmdbId: Long? = null,
    val requests: List<MediaSeerrRequestDto> = emptyList(),
)

@Serializable
data class MediaReportedIssueSummaryDto(
    val id: String,
    val category: String,
    val sourceType: String,
    val sourceDisplayName: String,
    val reporterDisplayName: String,
    val reportedAtMs: Long,
    val summaryText: String? = null,
)

@Serializable
data class MediaReportedIssuesDto(
    val openCount: Int,
    val items: List<MediaReportedIssueSummaryDto> = emptyList(),
)

@Serializable
data class MediaDetailsResponse(
    val serverId: String? = null,
    val serverName: String? = null,
    val serverType: String? = null,
    val externalUrl: String? = null,
    val ratingKey: String,
    val mediaType: String,
    val title: String,
    val year: Int? = null,
    val originallyAvailableAt: String? = null,
    val durationMs: Long? = null,
    val contentRating: String? = null,
    val studio: String? = null,
    val summary: String? = null,
    val genres: List<String> = emptyList(),
    val directors: List<String> = emptyList(),
    val librarySectionKey: String? = null,
    val librarySectionTitle: String? = null,
    val addedAtMs: Long? = null,
    val parentRatingKey: String? = null,
    val grandparentRatingKey: String? = null,
    val parentTitle: String? = null,
    val grandparentTitle: String? = null,
    val parentIndex: Int? = null,
    val mediaIndex: Int? = null,
    val childCount: Int? = null,
    val leafCount: Int? = null,
    val viewedLeafCount: Int? = null,
    val thumbUrl: String? = null,
    val artUrl: String? = null,
    val technical: MediaTechnicalSpecsDto? = null,
    val series: SeriesOverviewDto? = null,
    val season: SeasonDetailsDto? = null,
    val playSummary: MediaPlaySummaryDto,
    val seriesPlaySummary: MediaPlaySummaryDto? = null,
    val recentPlays: List<MediaRecentPlayDto> = emptyList(),
    /** True when the item is no longer on the media server and details were reconstructed from Miru playback history. */
    val removedFromServer: Boolean = false,
    val seerr: MediaSeerrContextDto? = null,
    val reportedIssues: MediaReportedIssuesDto? = null,
)

fun MediaTechnicalSpecs.toDto(): MediaTechnicalSpecsDto =
    MediaTechnicalSpecsDto(
        videoResolution = videoResolution,
        videoCodec = videoCodec,
        videoProfile = videoProfile,
        audioCodec = audioCodec,
        audioChannels = audioChannels,
        container = container,
        bitrateKbps = bitrateKbps,
        fileSizeBytes = fileSizeBytes,
        subtitleLanguages = subtitleLanguages,
    )

fun SeriesOverviewInfo.toDto(serverId: String? = null): SeriesOverviewDto =
    SeriesOverviewDto(
        ratingKey = ratingKey,
        title = title,
        year = year,
        studio = studio,
        contentRating = contentRating,
        summary = summary,
        genres = genres,
        seasonCount = seasonCount,
        episodeCount = episodeCount,
        thumbUrl = if (hasThumb && ratingKey.isNotBlank()) buildDirectMediaArtworkUrl(ratingKey, "thumb", serverId) else null,
    )

fun SeasonDetailsInfo.toDto(serverId: String? = null): SeasonDetailsDto =
    SeasonDetailsDto(
        ratingKey = ratingKey,
        title = title,
        seasonIndex = seasonIndex,
        year = year,
        summary = summary,
        episodeCount = episodeCount,
        currentEpisodeIndex = currentEpisodeIndex,
        thumbUrl = if (hasThumb && ratingKey.isNotBlank()) buildDirectMediaArtworkUrl(ratingKey, "thumb", serverId) else null,
    )

fun MediaPlaySummary.toDto(): MediaPlaySummaryDto =
    MediaPlaySummaryDto(
        totalPlays = totalPlays,
        uniqueUsers = uniqueUsers,
        lastWatchedAtMs = lastWatchedAtMs,
        lastWatchedUsername = lastWatchedUsername,
        averageCompletionPercent = avgCompletionPercent,
        directPlay = directPlayCount,
        directStream = directStreamCount,
        transcode = transcodeCount,
        hwTranscode = hwTranscodeCount,
        swTranscode = swTranscodeCount,
        audioTranscode = audioTranscodeCount,
        totalWatchDurationSec = totalWatchDurationSec,
    )

fun PlaybackHistoryRecord.toMediaRecentPlayDto(user: UserRecord?): MediaRecentPlayDto =
    MediaRecentPlayDto(
        id = id,
        userId = userId,
        username = user?.username,
        displayName = user?.shownName,
        userDeactivated = user?.isDeactivated == true,
        ratingKey = media.ratingKey,
        mediaType = media.mediaType,
        title = media.title,
        parentIndex = media.parentIndex,
        mediaIndex = media.mediaIndex,
        durationMs = media.durationMs,
        viewOffsetMs = viewOffsetMs,
        watchedDurationSec = watchedDurationSec,
        pausedDurationSec = pausedDurationSec,
        completionPercent = completionPercent,
        isWatched = isWatched,
        startedAtMs = startedAtMs,
        stoppedAtMs = stoppedAtMs,
        streamTech =
            HistoryStreamTechDto(
                streamDecision = streamTech.streamDecision,
                videoDecision = streamTech.videoDecision,
                audioDecision = streamTech.audioDecision,
                hwTranscode = streamTech.hwTranscode,
                videoCodec = streamTech.videoCodec,
                audioCodec = streamTech.audioCodec,
                videoResolution = streamTech.videoResolution,
                bandwidthKbps = streamTech.bandwidthKbps,
                transcodeVideoCodec = streamTech.transcodeVideoCodec,
                transcodeAudioCodec = streamTech.transcodeAudioCodec,
                container = streamTech.container,
                transcodeContainer = streamTech.transcodeContainer,
                subtitleDecision = streamTech.subtitleDecision,
            ),
        player =
            HistoryPlayerDto(
                playerName = player.playerName,
                playerPlatform =
                    PlayerPlatformNormalizer.resolvePlatform(
                        platform = player.playerPlatform,
                        product = player.playerProduct,
                        title = player.playerName,
                    ),
                playerProduct = player.playerProduct,
                playerMachineId = player.playerMachineId,
                ipAddress = player.ipAddress,
                location = player.location,
            ),
    )

fun MediaSeerrRequestEntry.toDto(): MediaSeerrRequestDto =
    MediaSeerrRequestDto(
        requestId = requestId,
        id = id,
        sourceType = sourceType,
        sourceDisplayName = sourceDisplayName,
        externalRequestId = externalRequestId,
        externalUrl = externalUrl,
        is4k = is4k,
        requestStatus = requestStatus.wireValue,
        mediaStatus = mediaStatus.wireValue,
        requesterDisplayName = requesterDisplayName,
        miruUserId = miruUserId,
        miruAccountId = miruAccountId,
        requesterMatched = requesterMatched,
        requestedByViewer = requestedByViewer,
        requestedAtMs = requestedAtMs,
        availableAtMs = availableAtMs,
    )

fun MediaSeerrContext.toDto(): MediaSeerrContextDto =
    MediaSeerrContextDto(
        seerrUrl = seerrUrl,
        tmdbId = tmdbId,
        requests = requests.map(MediaSeerrRequestEntry::toDto),
    )

fun MediaReportedIssueSummary.toDto(): MediaReportedIssueSummaryDto =
    MediaReportedIssueSummaryDto(
        id = id,
        category = category.wireValue,
        sourceType = sourceType,
        sourceDisplayName = sourceDisplayName,
        reporterDisplayName = reporterDisplayName,
        reportedAtMs = reportedAtMs,
        summaryText = summaryText,
    )

fun MediaReportedIssuesContext.toDto(): MediaReportedIssuesDto =
    MediaReportedIssuesDto(
        openCount = openCount,
        items = items.map(MediaReportedIssueSummary::toDto),
    )

fun MediaItemDetails.toResponse(
    playSummary: MediaPlaySummary,
    seriesPlaySummary: MediaPlaySummary? = null,
    recentPlays: List<MediaRecentPlayDto> = emptyList(),
    server: MediaServerRecord? = null,
    externalUrl: String? = null,
    seerr: MediaSeerrContext? = null,
    reportedIssues: MediaReportedIssuesContext? = null,
): MediaDetailsResponse =
    MediaDetailsResponse(
        serverId = server?.id,
        serverName = server?.name?.normalizedDisplayName(),
        serverType = server?.serverType?.lowercase(),
        externalUrl = externalUrl,
        ratingKey = ratingKey,
        mediaType = mediaType.name.lowercase(),
        title = title,
        year = year,
        originallyAvailableAt = originallyAvailableAt,
        durationMs = durationMs,
        contentRating = contentRating,
        studio = studio,
        summary = summary,
        genres = genres,
        directors = directors,
        librarySectionKey = librarySectionId,
        librarySectionTitle = librarySectionTitle,
        addedAtMs = addedAtEpochSeconds?.times(MILLIS_PER_SECOND),
        parentRatingKey = parentRatingKey,
        grandparentRatingKey = grandparentRatingKey,
        parentTitle = parentTitle,
        grandparentTitle = grandparentTitle,
        parentIndex = parentIndex,
        mediaIndex = index,
        childCount = childCount,
        leafCount = leafCount,
        viewedLeafCount = viewedLeafCount,
        thumbUrl = buildThumbUrl(ratingKey, thumbPath, server?.id),
        artUrl = buildArtUrl(ratingKey, artPath, server?.id),
        technical = technical?.toDto(),
        series = series?.toDto(server?.id),
        season = season?.toDto(server?.id),
        playSummary = playSummary.toDto(),
        seriesPlaySummary = seriesPlaySummary?.toDto(),
        recentPlays = recentPlays,
        seerr = seerr?.toDto(),
        reportedIssues = reportedIssues?.toDto(),
    )

fun MediaDetailsResult.toResponse(): MediaDetailsResponse =
    when (this) {
        is MediaDetailsResult.Live ->
            details.toResponse(
                playSummary = playSummary,
                seriesPlaySummary = seriesPlaySummary,
                recentPlays = recentPlays.map { it.record.toMediaRecentPlayDto(it.user) },
                server = server,
                externalUrl = externalUrl,
                seerr = seerr,
                reportedIssues = reportedIssues,
            )

        is MediaDetailsResult.Archived ->
            MediaDetailsResponse(
                serverId = serverId,
                serverName = server?.name?.normalizedDisplayName(),
                serverType = server?.serverType?.lowercase(),
                ratingKey = ratingKey,
                mediaType = mediaType,
                title = title,
                year = year,
                durationMs = durationMs,
                librarySectionKey = librarySectionKey,
                librarySectionTitle = librarySectionTitle,
                parentTitle = parentTitle,
                grandparentTitle = grandparentTitle,
                parentIndex = parentIndex,
                mediaIndex = mediaIndex,
                playSummary = playSummary.toDto(),
                seriesPlaySummary = seriesPlaySummary?.toDto(),
                recentPlays = recentPlays.map { it.record.toMediaRecentPlayDto(it.user) },
                removedFromServer = true,
                seerr = seerr?.toDto(),
                reportedIssues = reportedIssues?.toDto(),
            )
    }

@Serializable
data class ResolvedMediaTargetDto(
    val serverId: String,
    val serverSlug: String? = null,
    val serverName: String? = null,
    val serverType: String? = null,
    val ratingKey: String,
    val sectionKey: String? = null,
    val available: Boolean,
    val thumbUrl: String? = null,
    val externalUrl: String? = null,
)

@Serializable
data class ResolvedMediaEntityDto(
    val mediaType: String,
    val title: String,
    val year: Int? = null,
    val available: Boolean,
    val guids: List<String> = emptyList(),
    val targets: List<ResolvedMediaTargetDto> = emptyList(),
)

@Serializable
data class MediaResolveResponse(
    val guid: String,
    val matches: List<ResolvedMediaEntityDto>,
)

fun ResolvedMediaTargetEntry.toDto(): ResolvedMediaTargetDto =
    ResolvedMediaTargetDto(
        serverId = serverId,
        serverSlug = serverSlug,
        serverName = serverName?.normalizedDisplayName(),
        serverType = serverType,
        ratingKey = ratingKey,
        sectionKey = sectionKey,
        available = available,
        thumbUrl = buildThumbUrl(ratingKey, thumbPath, serverId),
        externalUrl = externalUrl,
    )

fun ResolvedMediaEntityEntry.toDto(): ResolvedMediaEntityDto =
    ResolvedMediaEntityDto(
        mediaType = mediaType,
        title = title,
        year = year,
        available = available,
        guids = guids,
        targets = targets.map { it.toDto() },
    )

fun MediaResolveResult.toResponse(): MediaResolveResponse =
    MediaResolveResponse(
        guid = guid,
        matches = matches.map { it.toDto() },
    )

@Serializable
data class MediaChildItemDto(
    val ratingKey: String,
    val mediaType: String,
    val title: String,
    val year: Int? = null,
    val durationMs: Long? = null,
    val parentRatingKey: String? = null,
    val grandparentRatingKey: String? = null,
    val parentTitle: String? = null,
    val grandparentTitle: String? = null,
    val parentIndex: Int? = null,
    val mediaIndex: Int? = null,
    val childCount: Int? = null,
    val leafCount: Int? = null,
    val viewedLeafCount: Int? = null,
    val addedAtMs: Long? = null,
    val thumbUrl: String? = null,
    val artUrl: String? = null,
)

@Serializable
data class MediaChildrenResponse(
    val serverId: String? = null,
    val serverName: String? = null,
    val serverType: String? = null,
    val parentRatingKey: String,
    val allLeaves: Boolean,
    val children: List<MediaChildItemDto>,
)

@Serializable
data class MediaWatchWindowStatDto(
    val days: Int,
    val totalPlays: Long,
    val totalWatchDurationSec: Long,
)

@Serializable
data class MediaUserWatchStatDto(
    val userId: String,
    val externalUserId: String? = null,
    val username: String? = null,
    val displayName: String? = null,
    val avatarUrl: String? = null,
    val userDeactivated: Boolean = false,
    val totalPlays: Long,
    val totalWatchDurationSec: Long,
    val lastWatchedAtMs: Long,
)

@Serializable
data class MediaStatsResponse(
    val serverId: String? = null,
    val serverName: String? = null,
    val serverType: String? = null,
    val ratingKey: String,
    val mediaType: String,
    val title: String,
    val windows: List<MediaWatchWindowStatDto>,
    val users: List<MediaUserWatchStatDto>,
    val removedFromServer: Boolean = false,
)

fun MediaItemDetails.toChildDto(serverId: String? = null): MediaChildItemDto =
    MediaChildItemDto(
        ratingKey = ratingKey,
        mediaType = mediaType.name.lowercase(),
        title = title,
        year = year,
        durationMs = durationMs,
        parentRatingKey = parentRatingKey,
        grandparentRatingKey = grandparentRatingKey,
        parentTitle = parentTitle,
        grandparentTitle = grandparentTitle,
        parentIndex = parentIndex,
        mediaIndex = index,
        childCount = childCount,
        leafCount = leafCount,
        viewedLeafCount = viewedLeafCount,
        addedAtMs = addedAtEpochSeconds?.times(MILLIS_PER_SECOND),
        thumbUrl = buildThumbUrl(ratingKey, thumbPath, serverId),
        artUrl = buildArtUrl(ratingKey, artPath, serverId),
    )

fun MediaChildrenResult.toResponse(): MediaChildrenResponse =
    MediaChildrenResponse(
        serverId = serverId,
        serverName = server?.name?.normalizedDisplayName(),
        serverType = server?.serverType?.lowercase(),
        parentRatingKey = parentRatingKey,
        allLeaves = allLeaves,
        children = children.map { it.toChildDto(serverId) },
    )

fun MediaStatsWindowEntry.toDto(): MediaWatchWindowStatDto =
    MediaWatchWindowStatDto(
        days = days,
        totalPlays = totalPlays,
        totalWatchDurationSec = totalWatchDurationSec,
    )

fun MediaStatsUserEntry.toDto(): MediaUserWatchStatDto =
    MediaUserWatchStatDto(
        userId = userId,
        externalUserId = externalUserId,
        username = username,
        displayName = displayName,
        avatarUrl = avatarUrl,
        userDeactivated = userDeactivated,
        totalPlays = totalPlays,
        totalWatchDurationSec = totalWatchDurationSec,
        lastWatchedAtMs = lastWatchedAtMs,
    )

fun MediaStatsResult.toResponse(): MediaStatsResponse =
    MediaStatsResponse(
        serverId = serverId,
        serverName = server?.name?.normalizedDisplayName(),
        serverType = server?.serverType?.lowercase(),
        ratingKey = ratingKey,
        mediaType = mediaType,
        title = title,
        windows = windows.map { it.toDto() },
        users = users.map { it.toDto() },
        removedFromServer = removedFromServer,
    )
