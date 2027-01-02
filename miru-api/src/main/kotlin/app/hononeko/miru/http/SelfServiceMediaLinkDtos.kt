package app.hononeko.miru.http

import app.hononeko.miru.auth.MediaUserLinkSource
import app.hononeko.miru.auth.selflink.SelfLinkFlowType
import app.hononeko.miru.service.SelfLinkAttemptStatus
import app.hononeko.miru.service.SelfLinkCandidate
import app.hononeko.miru.service.SelfLinkConfirmResult
import app.hononeko.miru.service.SelfLinkOptionsResult
import app.hononeko.miru.service.SelfLinkPollResult
import app.hononeko.miru.service.SelfLinkServerOption
import app.hononeko.miru.service.SelfLinkStartResult
import kotlinx.serialization.Serializable

@Serializable
data class SelfLinkServerOptionDto(
    val serverId: String,
    val serverSlug: String? = null,
    val serverName: String,
    val serverType: String,
    val flowType: SelfLinkFlowType,
)

@Serializable
data class SelfLinkOptionsResponse(
    val selfLinkLocked: Boolean,
    val servers: List<SelfLinkServerOptionDto>,
)

@Serializable
data class StartSelfLinkRequest(
    val serverId: String,
)

@Serializable
data class StartSelfLinkResponse(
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
        "StartSelfLinkResponse(attemptId=$attemptId, serverId=$serverId, serverName=$serverName, " +
            "serverType=$serverType, flowType=$flowType, code=${if (code != null) "***" else "null"}, " +
            "authUrl=${if (authUrl != null) "***" else "null"}, " +
            "verificationUrl=${if (verificationUrl != null) "***" else "null"}, " +
            "expiresAtMs=$expiresAtMs, pollIntervalSeconds=$pollIntervalSeconds)"
}

@Serializable
data class SelfLinkCandidateDto(
    val mediaUserId: String,
    val serverId: String,
    val username: String,
    val displayName: String? = null,
)

@Serializable
data class PollSelfLinkResponse(
    val attemptId: String,
    val status: SelfLinkAttemptStatus,
    val expiresAtMs: Long,
    val pollIntervalSeconds: Int? = null,
    val message: String? = null,
    val candidate: SelfLinkCandidateDto? = null,
    val candidates: List<SelfLinkCandidateDto> = emptyList(),
    val pinProtectedProfilesExcluded: Boolean = false,
)

@Serializable
data class ConfirmSelfLinkRequest(
    val mediaUserId: String? = null,
)

@Serializable
data class ConfirmSelfLinkResponse(
    val attemptId: String,
    val status: SelfLinkAttemptStatus,
    val serverId: String,
    val mediaUserId: String,
    val username: String,
    val displayName: String? = null,
    val linkSource: MediaUserLinkSource,
)

fun SelfLinkServerOption.toDto(): SelfLinkServerOptionDto =
    SelfLinkServerOptionDto(
        serverId = serverId,
        serverSlug = serverSlug,
        serverName = serverName,
        serverType = serverType,
        flowType = flowType,
    )

fun SelfLinkOptionsResult.toResponse(): SelfLinkOptionsResponse =
    SelfLinkOptionsResponse(
        selfLinkLocked = selfLinkLocked,
        servers = servers.map { it.toDto() },
    )

fun SelfLinkStartResult.toResponse(): StartSelfLinkResponse =
    StartSelfLinkResponse(
        attemptId = attemptId,
        serverId = serverId,
        serverName = serverName,
        serverType = serverType,
        flowType = flowType,
        code = code,
        authUrl = authUrl,
        verificationUrl = verificationUrl,
        expiresAtMs = expiresAtMs,
        pollIntervalSeconds = pollIntervalSeconds,
    )

fun SelfLinkCandidate.toDto(): SelfLinkCandidateDto =
    SelfLinkCandidateDto(
        mediaUserId = mediaUserId,
        serverId = serverId,
        username = username,
        displayName = displayName,
    )

fun SelfLinkPollResult.toResponse(): PollSelfLinkResponse =
    PollSelfLinkResponse(
        attemptId = attemptId,
        status = status,
        expiresAtMs = expiresAtMs,
        pollIntervalSeconds = pollIntervalSeconds,
        message = message,
        candidate = candidate?.toDto(),
        candidates = candidates.map { it.toDto() },
        pinProtectedProfilesExcluded = pinProtectedProfilesExcluded,
    )

fun SelfLinkConfirmResult.toResponse(): ConfirmSelfLinkResponse =
    ConfirmSelfLinkResponse(
        attemptId = attemptId,
        status = status,
        serverId = serverId,
        mediaUserId = mediaUserId,
        username = username,
        displayName = displayName,
        linkSource = linkSource,
    )
