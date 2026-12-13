package app.hononeko.miru.http

import app.hononeko.miru.adapter.CredentialSource
import app.hononeko.miru.service.JellyfinQuickConnectPollResult
import app.hononeko.miru.service.JellyfinQuickConnectStartResult
import app.hononeko.miru.service.JellyfinQuickConnectState
import kotlinx.serialization.Serializable

@Serializable
enum class JellyfinQuickConnectStatus {
    PENDING,
    LIBRARIES_READY,
    AUTHORIZED,
    EXPIRED,
    NOT_ADMIN,
    FAILED,
}

@Serializable
data class JellyfinQuickConnectStartRequest(
    val baseUrl: String,
    val externalUrl: String? = null,
    val slug: String? = null,
    val deferSave: Boolean = false,
)

@Serializable
data class JellyfinQuickConnectCompleteRequest(
    val excludedSectionKeys: List<String>? = null,
)

@Serializable
data class JellyfinQuickConnectStartResponse(
    val attemptId: String,
    val code: String,
    val serverName: String,
    val serverVersion: String? = null,
    val expiresAtMs: Long,
) {
    override fun toString(): String =
        "JellyfinQuickConnectStartResponse(attemptId=$attemptId, code=***, serverName=$serverName, " +
            "serverVersion=$serverVersion, expiresAtMs=$expiresAtMs)"
}

@Serializable
data class JellyfinQuickConnectPollResponse(
    val attemptId: String,
    val status: JellyfinQuickConnectStatus,
    val expiresAtMs: Long,
    val message: String? = null,
    val serverId: String? = null,
    val slug: String? = null,
    val serverName: String? = null,
    val serverVersion: String? = null,
    val machineId: String? = null,
    val baseUrl: String? = null,
    val hotReloaded: Boolean? = null,
    val credentialSource: CredentialSource? = null,
    val excludedLibraryCount: Int? = null,
    val supportsLibraries: Boolean? = null,
    val librariesFetchUnavailable: Boolean? = null,
    val libraries: List<DiscoveredServerLibraryDto>? = null,
    val existingExcludedSectionKeys: List<String>? = null,
)

fun JellyfinQuickConnectState.toDto(): JellyfinQuickConnectStatus =
    when (this) {
        JellyfinQuickConnectState.PENDING -> JellyfinQuickConnectStatus.PENDING
        JellyfinQuickConnectState.LIBRARIES_READY -> JellyfinQuickConnectStatus.LIBRARIES_READY
        JellyfinQuickConnectState.AUTHORIZED -> JellyfinQuickConnectStatus.AUTHORIZED
        JellyfinQuickConnectState.EXPIRED -> JellyfinQuickConnectStatus.EXPIRED
        JellyfinQuickConnectState.NOT_ADMIN -> JellyfinQuickConnectStatus.NOT_ADMIN
        JellyfinQuickConnectState.FAILED -> JellyfinQuickConnectStatus.FAILED
    }

fun JellyfinQuickConnectStartResult.toResponse(): JellyfinQuickConnectStartResponse =
    JellyfinQuickConnectStartResponse(
        attemptId = attemptId,
        code = code,
        serverName = serverName,
        serverVersion = serverVersion,
        expiresAtMs = expiresAtMs,
    )

fun JellyfinQuickConnectPollResult.toResponse(): JellyfinQuickConnectPollResponse =
    JellyfinQuickConnectPollResponse(
        attemptId = attemptId,
        status = status.toDto(),
        expiresAtMs = expiresAtMs,
        message = message,
        serverId = serverId,
        slug = slug,
        serverName = serverName,
        serverVersion = serverVersion,
        machineId = machineId,
        baseUrl = baseUrl,
        hotReloaded = hotReloaded,
        credentialSource = credentialSource,
        excludedLibraryCount = excludedLibraryCount,
        supportsLibraries = supportsLibraries,
        librariesFetchUnavailable = librariesFetchUnavailable,
        libraries = libraries?.map { it.toDto() },
        existingExcludedSectionKeys = existingExcludedSectionKeys,
    )
