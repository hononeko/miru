package app.hononeko.miru.identity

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
    val sharedLibraries: List<String>? = null,
    val trackingIgnored: Boolean = false,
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
    val sharedLibraries: List<String>? = null,
    val linkedProfiles: List<LinkedUserProfileItem> = emptyList(),
    val trackingIgnored: Boolean = false,
)
