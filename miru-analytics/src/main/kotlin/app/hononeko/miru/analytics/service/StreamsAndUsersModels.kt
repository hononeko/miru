package app.hononeko.miru.analytics.service

import app.hononeko.miru.identity.UserSummaryItem


data class ActiveStreamsSummary(
    val totalStreams: Int = 0,
    val directPlay: Int = 0,
    val directStream: Int = 0,
    val transcode: Int = 0,
    val hwTranscode: Int = 0,
    val totalBandwidthKbps: Int = 0,
    val lanBandwidthKbps: Int = 0,
    val wanBandwidthKbps: Int = 0,
) {
    companion object {
        val EMPTY = ActiveStreamsSummary()
    }
}

data class ActiveStreamsResult(
    val streams: List<ActiveStreamItem>,
    val totalCount: Int,
    val serverName: String? = null,
    val summary: ActiveStreamsSummary = ActiveStreamsSummary.EMPTY,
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
    val currentPausedDurationSec: Int = 0,
)

data class StreamUserInfo(
    val id: String,
    val username: String? = null,
    val displayName: String? = null,
    val avatarUrl: String? = null,
    val anonymous: Boolean = false,
)

data class StreamMediaInfo(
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

data class UsersListResult(
    val users: List<UserSummaryItem>,
)

data class UpdateUserTrackingResult(
    val userId: String,
    val serverId: String,
    val trackingIgnored: Boolean,
    val discardedStreamCount: Int,
)

data class UserRecentPlayItem(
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
