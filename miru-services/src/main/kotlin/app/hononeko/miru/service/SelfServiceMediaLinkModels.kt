package app.hononeko.miru.service

import app.hononeko.miru.auth.MediaUserLinkSource
import app.hononeko.miru.auth.selflink.SelfLinkFlowType
import kotlinx.serialization.Serializable

/** Lifecycle state of a passwordless self-service media account linking attempt. */
@Serializable
enum class SelfLinkAttemptStatus {
    PENDING,
    OPENED,
    CONFIRM_REQUIRED,
    LINKED,
    ALREADY_LINKED,
    NOT_FOUND,
    CONFLICT,
    EXPIRED,
    DENIED,
    CANCELED,
    FAILED,
}

/** Public-safe summary of a media server available to the current viewer for self-service linking. */
data class SelfLinkServerOption(
    val serverId: String,
    val serverSlug: String?,
    val serverName: String,
    val serverType: String,
    val flowType: SelfLinkFlowType,
)

/** Available self-service linking options for the authenticated viewer. */
data class SelfLinkOptionsResult(
    val selfLinkLocked: Boolean,
    val servers: List<SelfLinkServerOption>,
)

/** Verified media-server profile candidate eligible for explicit confirmation. */
data class SelfLinkCandidate(
    val mediaUserId: String,
    val serverId: String,
    val username: String,
    val displayName: String? = null,
)

/** Initial response from starting a self-service verification attempt. */
data class SelfLinkStartResult(
    val attemptId: String,
    val serverId: String,
    val serverName: String,
    val serverType: String,
    val flowType: SelfLinkFlowType,
    val code: String? = null,
    val authUrl: String? = null,
    val verificationUrl: String? = null,
    val expiresAtMs: Long,
    val pollIntervalSeconds: Int,
) {
    override fun toString(): String =
        "SelfLinkStartResult(attemptId=$attemptId, serverId=$serverId, serverName=$serverName, " +
            "serverType=$serverType, flowType=$flowType, code=${if (code != null) "***" else "null"}, " +
            "authUrl=${if (authUrl != null) "***" else "null"}, " +
            "verificationUrl=${if (verificationUrl != null) "***" else "null"}, " +
            "expiresAtMs=$expiresAtMs, pollIntervalSeconds=$pollIntervalSeconds)"
}

/** Current poll status of an active or finished self-service verification attempt. */
data class SelfLinkPollResult(
    val attemptId: String,
    val status: SelfLinkAttemptStatus,
    val expiresAtMs: Long,
    val pollIntervalSeconds: Int? = null,
    val message: String? = null,
    val candidate: SelfLinkCandidate? = null,
    val candidates: List<SelfLinkCandidate> = emptyList(),
    val pinProtectedProfilesExcluded: Boolean = false,
)

/** Result of confirming a verified self-service media account link. */
data class SelfLinkConfirmResult(
    val attemptId: String,
    val status: SelfLinkAttemptStatus,
    val serverId: String,
    val mediaUserId: String,
    val username: String,
    val displayName: String? = null,
    val linkSource: MediaUserLinkSource,
)
