package app.hononeko.miru.http

import app.hononeko.miru.analytics.http.DecisionBreakdownDto
import app.hononeko.miru.analytics.http.LibraryBreakdownDto
import app.hononeko.miru.analytics.http.toDto
import app.hononeko.miru.analytics.service.ActiveStreamItem
import app.hononeko.miru.analytics.service.ActiveStreamsResult
import app.hononeko.miru.analytics.service.ActiveStreamsSummary
import app.hononeko.miru.identity.LinkedUserProfileItem
import app.hononeko.miru.analytics.service.StreamMediaInfo
import app.hononeko.miru.analytics.service.StreamPlayerInfo
import app.hononeko.miru.analytics.service.StreamTechnicalInfoView
import app.hononeko.miru.analytics.service.StreamUserInfo
import app.hononeko.miru.analytics.service.UpdateUserTrackingResult
import app.hononeko.miru.analytics.service.UserDetailResult
import app.hononeko.miru.analytics.service.UserRecentPlayItem
import app.hononeko.miru.identity.UserSummaryItem
import app.hononeko.miru.analytics.service.UserUsageStatItem
import app.hononeko.miru.analytics.service.UsersListResult
import app.hononeko.miru.notification.NotificationChannel
import kotlinx.serialization.Serializable

@Serializable
data class ActiveStreamsSummaryDto(
    val totalStreams: Int = 0,
    val directPlay: Int = 0,
    val directStream: Int = 0,
    val transcode: Int = 0,
    val hwTranscode: Int = 0,
    val totalBandwidthKbps: Int = 0,
    val lanBandwidthKbps: Int = 0,
    val wanBandwidthKbps: Int = 0,
)

@Serializable
data class ActiveStreamsResponse(
    val streams: List<ActiveStreamDto>,
    val totalCount: Int,
    val serverName: String? = null,
    val summary: ActiveStreamsSummaryDto = ActiveStreamsSummaryDto(),
)

@Serializable
data class ActiveStreamDto(
    val serverId: String,
    val serverName: String? = null,
    val serverType: String? = null,
    val sessionKey: String,
    val sessionId: String? = null,
    val user: StreamUserDto,
    val media: StreamMediaDto,
    val player: StreamPlayerDto,
    val technical: StreamTechnicalDto,
    val state: String,
    val viewOffsetMs: Long,
    val progressPercent: Double,
    val startedAtMs: Long,
    val lastSeenAtMs: Long,
    val pausedDurationSec: Int,
    val currentPausedDurationSec: Int = 0,
)

@Serializable
data class StreamUserDto(
    val id: String,
    val username: String? = null,
    val displayName: String? = null,
    val avatarUrl: String? = null,
    val anonymous: Boolean = false,
)

@Serializable
data class StreamMediaDto(
    val ratingKey: String,
    val grandparentRatingKey: String? = null,
    val mediaType: String,
    val title: String,
    val parentTitle: String? = null,
    val grandparentTitle: String? = null,
    val parentIndex: Int? = null,
    val mediaIndex: Int? = null,
    val year: Int? = null,
    val thumbUrl: String? = null,
    val librarySectionKey: String? = null,
    val durationMs: Long,
)

@Serializable
data class StreamPlayerDto(
    val name: String? = null,
    val platform: String? = null,
    val product: String? = null,
    val machineId: String? = null,
    val ipAddress: String? = null,
    val location: String? = null,
)

@Serializable
data class StreamTechnicalDto(
    val streamDecision: String,
    val videoDecision: String? = null,
    val audioDecision: String? = null,
    val hwTranscode: Boolean = false,
    val videoCodec: String? = null,
    val audioCodec: String? = null,
    val videoResolution: String? = null,
    val bandwidthKbps: Int? = null,
    val container: String? = null,
    val transcodeVideoCodec: String? = null,
    val transcodeAudioCodec: String? = null,
    val transcodeContainer: String? = null,
    val transcodeProgress: Double? = null,
    val transcodeSpeed: Double? = null,
    val throttled: Boolean = false,
)

@Serializable
data class SessionStartedEventDto(
    val timestampMs: Long,
    val stream: ActiveStreamDto,
)

@Serializable
data class SessionUpdatedEventDto(
    val timestampMs: Long,
    val stream: ActiveStreamDto,
    val previousState: String,
    val previousStreamDecision: String,
    val streamDecisionChanged: Boolean,
)

@Serializable
data class SessionStoppedEventDto(
    val timestampMs: Long,
    val serverId: String,
    val sessionKey: String,
    val ratingKey: String,
    val userId: String,
    val reason: String,
    val mergedIntoHistory: Boolean,
    val historyId: String? = null,
    val stream: ActiveStreamDto,
)

/**
 * Sent on the live updates stream at a fixed interval, so a client can tell a quiet stream from one that has stopped
 * arriving. An SSE comment would keep proxies from closing the connection too, but browsers never pass comments on.
 */
@Serializable
data class HeartbeatEventDto(
    val serverTimeMs: Long,
)

/**
 * Ephemeral, strictly per-account informative notification pushed over `/api/v1/streams/events`
 * when a user-initiated background action finishes or fails.
 */
@Serializable
data class UserNotificationEventDto(
    val id: String,
    val kind: String,
    val severity: String,
    val title: String,
    val detail: String? = null,
    val dedupeKey: String? = null,
    val inlineScope: String? = null,
    val actionHref: String? = null,
    val actionLabel: String? = null,
    val createdAtMs: Long,
    val channels: List<String> = listOf(NotificationChannel.IN_APP.wireValue),
)

@Serializable
data class LinkedUserProfileDto(
    val userId: String,
    val serverId: String,
    val serverName: String? = null,
    val serverType: String? = null,
    val externalUserId: String,
    val username: String,
    /** The name the media server has for this user, kept up to date by the user sync. */
    val displayName: String? = null,
    val isAdmin: Boolean,
    val avatarUrl: String? = null,
    val lastSeenAtMs: Long? = null,
    val sharedLibraries: List<String>? = null,
    val trackingIgnored: Boolean = false,
)

@Serializable
data class UpdateUserRequest(
    val displayName: PatchField<String?> = PatchField.Absent,
)

@Serializable
data class UpdateUserTrackingRequest(
    val trackingIgnored: PatchField<Boolean> = PatchField.Absent,
)

@Serializable
data class UpdateUserTrackingResponse(
    val userId: String,
    val serverId: String,
    val trackingIgnored: Boolean,
    val discardedStreamCount: Int,
)

@Serializable
data class UsersListResponse(
    val users: List<UserSummaryDto>,
)

@Serializable
data class UserSummaryDto(
    val id: String,
    val accountId: String? = null,
    val serverId: String,
    val serverName: String? = null,
    val serverType: String? = null,
    val externalUserId: String,
    val username: String,
    /** The person's name: the one set in Miru, else the best of their names on the media servers. */
    val displayName: String? = null,
    /** Whether [displayName] was set in Miru; when false, it follows the names on the media servers. */
    val hasCustomDisplayName: Boolean = false,
    val isAdmin: Boolean,
    val avatarUrl: String? = null,
    val isStreaming: Boolean,
    val activeStreamCount: Int,
    val lastSeenAtMs: Long? = null,
    val totalPlays: Long,
    val totalWatchDurationSec: Long,
    val sharedLibraries: List<String>? = null,
    val linkedProfiles: List<LinkedUserProfileDto> = emptyList(),
    val trackingIgnored: Boolean = false,
)

@Serializable
data class UserRecentPlayDto(
    val id: String,
    val serverId: String,
    val serverName: String? = null,
    val serverType: String? = null,
    val ratingKey: String,
    val grandparentRatingKey: String? = null,
    val mediaType: String,
    val title: String,
    val parentTitle: String? = null,
    val grandparentTitle: String? = null,
    val parentIndex: Int? = null,
    val mediaIndex: Int? = null,
    val year: Int? = null,
    val thumbUrl: String? = null,
    val librarySectionKey: String? = null,
    val durationMs: Long,
    val viewOffsetMs: Long,
    val watchedDurationSec: Int,
    val pausedDurationSec: Int,
    val completionPercent: Double,
    val isWatched: Boolean,
    val streamDecision: String,
    val videoDecision: String? = null,
    val audioDecision: String? = null,
    val hwTranscode: Boolean,
    val videoResolution: String? = null,
    val playerName: String? = null,
    val playerPlatform: String? = null,
    val playerProduct: String? = null,
    val location: String? = null,
    val startedAtMs: Long,
    val stoppedAtMs: Long,
    /** Whether the media item is currently present in the synced server library (`null` when unknown). */
    val mediaAvailable: Boolean? = null,
)

@Serializable
data class UserUsageStatDto(
    val name: String,
    val playCount: Long,
    val watchDurationSec: Long,
)

@Serializable
data class UserDetailResponse(
    val user: UserSummaryDto,
    val activeStreams: List<ActiveStreamDto>,
    val totalPlays: Long,
    val totalWatchDurationSec: Long,
    val recentPlays: List<UserRecentPlayDto>,
    val topClients: List<UserUsageStatDto>,
    val topPlatforms: List<UserUsageStatDto>,
    val decisionBreakdown: DecisionBreakdownDto,
    val libraryBreakdown: List<LibraryBreakdownDto>,
)

fun StreamUserInfo.toDto(): StreamUserDto =
    StreamUserDto(
        id = id,
        username = username,
        displayName = displayName,
        avatarUrl = avatarUrl,
        anonymous = anonymous,
    )

fun StreamMediaInfo.toDto(): StreamMediaDto =
    StreamMediaDto(
        ratingKey = ratingKey,
        grandparentRatingKey = grandparentRatingKey,
        mediaType = mediaType,
        title = title,
        parentTitle = parentTitle,
        grandparentTitle = grandparentTitle,
        parentIndex = parentIndex,
        mediaIndex = mediaIndex,
        year = year,
        thumbUrl = thumbUrl,
        librarySectionKey = librarySectionKey,
        durationMs = durationMs,
    )

fun StreamPlayerInfo.toDto(): StreamPlayerDto =
    StreamPlayerDto(
        name = name,
        platform = platform,
        product = product,
        machineId = machineId,
        ipAddress = ipAddress,
        location = location,
    )

fun StreamTechnicalInfoView.toDto(): StreamTechnicalDto =
    StreamTechnicalDto(
        streamDecision = streamDecision,
        videoDecision = videoDecision,
        audioDecision = audioDecision,
        hwTranscode = hwTranscode,
        videoCodec = videoCodec,
        audioCodec = audioCodec,
        videoResolution = videoResolution,
        bandwidthKbps = bandwidthKbps,
        container = container,
        transcodeVideoCodec = transcodeVideoCodec,
        transcodeAudioCodec = transcodeAudioCodec,
        transcodeContainer = transcodeContainer,
        transcodeProgress = transcodeProgress,
        transcodeSpeed = transcodeSpeed,
        throttled = throttled,
    )

fun ActiveStreamItem.toDto(): ActiveStreamDto =
    ActiveStreamDto(
        serverId = serverId,
        serverName = serverName,
        serverType = serverType,
        sessionKey = sessionKey,
        sessionId = sessionId,
        user = user.toDto(),
        media = media.toDto(),
        player = player.toDto(),
        technical = technical.toDto(),
        state = state,
        viewOffsetMs = viewOffsetMs,
        progressPercent = progressPercent,
        startedAtMs = startedAtMs,
        lastSeenAtMs = lastSeenAtMs,
        pausedDurationSec = pausedDurationSec,
        currentPausedDurationSec = currentPausedDurationSec,
    )

fun ActiveStreamsSummary.toDto(): ActiveStreamsSummaryDto =
    ActiveStreamsSummaryDto(
        totalStreams = totalStreams,
        directPlay = directPlay,
        directStream = directStream,
        transcode = transcode,
        hwTranscode = hwTranscode,
        totalBandwidthKbps = totalBandwidthKbps,
        lanBandwidthKbps = lanBandwidthKbps,
        wanBandwidthKbps = wanBandwidthKbps,
    )

fun ActiveStreamsResult.toResponse(): ActiveStreamsResponse =
    ActiveStreamsResponse(
        streams = streams.map { it.toDto() },
        totalCount = totalCount,
        serverName = serverName,
        summary = summary.toDto(),
    )

fun LinkedUserProfileItem.toDto(): LinkedUserProfileDto =
    LinkedUserProfileDto(
        userId = userId,
        serverId = serverId,
        serverName = serverName,
        serverType = serverType,
        externalUserId = externalUserId,
        username = username,
        displayName = displayName,
        isAdmin = isAdmin,
        avatarUrl = avatarUrl,
        lastSeenAtMs = lastSeenAtMs,
        sharedLibraries = sharedLibraries,
        trackingIgnored = trackingIgnored,
    )

fun UpdateUserTrackingResult.toResponse(): UpdateUserTrackingResponse =
    UpdateUserTrackingResponse(
        userId = userId,
        serverId = serverId,
        trackingIgnored = trackingIgnored,
        discardedStreamCount = discardedStreamCount,
    )

fun UserSummaryItem.toDto(): UserSummaryDto =
    UserSummaryDto(
        id = id,
        accountId = accountId,
        serverId = serverId,
        serverName = serverName,
        serverType = serverType,
        externalUserId = externalUserId,
        username = username,
        displayName = displayName,
        hasCustomDisplayName = hasCustomDisplayName,
        isAdmin = isAdmin,
        avatarUrl = avatarUrl,
        isStreaming = isStreaming,
        activeStreamCount = activeStreamCount,
        lastSeenAtMs = lastSeenAtMs,
        totalPlays = totalPlays,
        totalWatchDurationSec = totalWatchDurationSec,
        sharedLibraries = sharedLibraries,
        linkedProfiles = linkedProfiles.map { it.toDto() },
        trackingIgnored = trackingIgnored,
    )

fun UsersListResult.toResponse(): UsersListResponse =
    UsersListResponse(users = users.map { it.toDto() })

fun UserRecentPlayItem.toDto(): UserRecentPlayDto =
    UserRecentPlayDto(
        id = id,
        serverId = serverId,
        serverName = serverName,
        serverType = serverType,
        ratingKey = ratingKey,
        grandparentRatingKey = grandparentRatingKey,
        mediaType = mediaType,
        title = title,
        parentTitle = parentTitle,
        grandparentTitle = grandparentTitle,
        parentIndex = parentIndex,
        mediaIndex = mediaIndex,
        year = year,
        thumbUrl = thumbUrl,
        librarySectionKey = librarySectionKey,
        durationMs = durationMs,
        viewOffsetMs = viewOffsetMs,
        watchedDurationSec = watchedDurationSec,
        pausedDurationSec = pausedDurationSec,
        completionPercent = completionPercent,
        isWatched = isWatched,
        streamDecision = streamDecision,
        videoDecision = videoDecision,
        audioDecision = audioDecision,
        hwTranscode = hwTranscode,
        videoResolution = videoResolution,
        playerName = playerName,
        playerPlatform = playerPlatform,
        playerProduct = playerProduct,
        location = location,
        startedAtMs = startedAtMs,
        stoppedAtMs = stoppedAtMs,
        mediaAvailable = mediaAvailable,
    )

fun UserUsageStatItem.toDto(): UserUsageStatDto =
    UserUsageStatDto(
        name = name,
        playCount = playCount,
        watchDurationSec = watchDurationSec,
    )

fun UserDetailResult.toResponse(): UserDetailResponse =
    UserDetailResponse(
        user = user.toDto(),
        activeStreams = activeStreams.map { it.toDto() },
        totalPlays = totalPlays,
        totalWatchDurationSec = totalWatchDurationSec,
        recentPlays = recentPlays.map { it.toDto() },
        topClients = topClients.map { it.toDto() },
        topPlatforms = topPlatforms.map { it.toDto() },
        decisionBreakdown = decisionBreakdown.toDto(),
        libraryBreakdown = libraryBreakdown.map { it.toDto() },
    )
