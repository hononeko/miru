package app.hononeko.miru.service

import app.hononeko.miru.analytics.service.DecisionBreakdown
import app.hononeko.miru.analytics.service.LibraryBreakdown

data class ActiveStreamsResult(
    val streams: List<ActiveStreamItem>,
    val totalCount: Int,
    val serverName: String? = null,
)

data class ActiveStreamItem(
    val serverId: String,
    val serverName: String? = null,
    val serverType: String? = null,
    val sessionKey: String,
    val sessionId: String? = null,
    val user: StreamUserInfo,
    val media: StreamMediaInfo,
    val player: StreamPlayerInfo,
    val technical: StreamTechnicalInfoView,
    val state: String,
    val viewOffsetMs: Long,
    val progressPercent: Double,
    val startedAtMs: Long,
    val lastSeenAtMs: Long,
    val pausedDurationSec: Int,
)

data class StreamUserInfo(
    val id: String,
    val username: String? = null,
    val displayName: String? = null,
    val avatarUrl: String? = null,
)

data class StreamMediaInfo(
    val ratingKey: String,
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

data class StreamPlayerInfo(
    val name: String? = null,
    val platform: String? = null,
    val product: String? = null,
    val machineId: String? = null,
    val ipAddress: String? = null,
    val location: String? = null,
)

data class StreamTechnicalInfoView(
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

data class LinkedUserProfileItem(
    val userId: String,
    val serverId: String,
    val serverName: String? = null,
    val serverType: String? = null,
    val externalUserId: String,
    val username: String,
    val displayName: String? = null,
    val isAdmin: Boolean,
    val avatarUrl: String? = null,
    val lastSeenAtMs: Long? = null,
)

data class UsersListResult(
    val users: List<UserSummaryItem>,
)

data class UserSummaryItem(
    val id: String,
    val accountId: String? = null,
    val serverId: String,
    val serverName: String? = null,
    val serverType: String? = null,
    val externalUserId: String,
    val username: String,
    val displayName: String? = null,
    val hasCustomDisplayName: Boolean = false,
    val isAdmin: Boolean,
    val avatarUrl: String? = null,
    val isStreaming: Boolean,
    val activeStreamCount: Int,
    val lastSeenAtMs: Long? = null,
    val totalPlays: Long,
    val totalWatchDurationSec: Long,
    val linkedProfiles: List<LinkedUserProfileItem> = emptyList(),
)

data class UserRecentPlayItem(
    val id: String,
    val serverId: String,
    val serverName: String? = null,
    val serverType: String? = null,
    val ratingKey: String,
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
    val mediaAvailable: Boolean? = null,
)

data class UserUsageStatItem(
    val name: String,
    val playCount: Long,
    val watchDurationSec: Long,
)

data class UserDetailResult(
    val user: UserSummaryItem,
    val activeStreams: List<ActiveStreamItem>,
    val totalPlays: Long,
    val totalWatchDurationSec: Long,
    val recentPlays: List<UserRecentPlayItem>,
    val topClients: List<UserUsageStatItem>,
    val topPlatforms: List<UserUsageStatItem>,
    val decisionBreakdown: DecisionBreakdown,
    val libraryBreakdown: List<LibraryBreakdown>,
)
