package app.hononeko.miru.http

import app.hononeko.miru.adapter.CredentialSource
import app.hononeko.miru.service.PlexConnectionOption
import app.hononeko.miru.service.PlexDiscoveredLibrariesResult
import app.hononeko.miru.service.PlexDiscoveredServerItem
import app.hononeko.miru.service.PlexDiscoveredServersResult
import app.hononeko.miru.service.PlexOAuthPinState
import app.hononeko.miru.service.PlexOAuthPollResult
import app.hononeko.miru.service.PlexOAuthStartResult
import app.hononeko.miru.service.PlexSelectServerResult
import kotlinx.serialization.Serializable

@Serializable
enum class PlexOAuthPinStatus {
    PENDING,
    AUTHORIZED,
    EXPIRED,
}

@Serializable
data class PlexOAuthStartResponse(
    val pinId: Long,
    val authUrl: String,
    val expiresAtMs: Long,
)

@Serializable
data class PlexOAuthPollResponse(
    val pinId: Long,
    val status: PlexOAuthPinStatus,
    val expiresAtMs: Long,
)

@Serializable
data class PlexConnectionOptionDto(
    val uri: String,
    val protocol: String,
    val local: Boolean,
    val relay: Boolean,
    val ipv6: Boolean,
)

@Serializable
data class PlexDiscoveredServerDto(
    val name: String,
    val machineId: String,
    val productVersion: String? = null,
    val platform: String? = null,
    val owned: Boolean,
    val presence: Boolean,
    val connections: List<PlexConnectionOptionDto>,
)

@Serializable
data class PlexDiscoveredServersResponse(
    val pinId: Long,
    val servers: List<PlexDiscoveredServerDto>,
)

@Serializable
data class PlexProbeLibrariesRequest(
    val pinId: Long? = null,
    val machineId: String,
    val connectionUri: String,
    val externalUrl: String? = null,
    val slug: String? = null,
)

@Serializable
data class PlexDiscoveredLibrariesResponse(
    val pinId: Long,
    val machineId: String,
    val serverName: String,
    val baseUrl: String,
    val supportsLibraries: Boolean,
    val librariesFetchUnavailable: Boolean,
    val libraries: List<DiscoveredServerLibraryDto>,
    val existingExcludedSectionKeys: List<String> = emptyList(),
)

@Serializable
data class PlexSelectServerRequest(
    val pinId: Long? = null,
    val machineId: String,
    val connectionUri: String,
    val externalUrl: String? = null,
    val slug: String? = null,
    val excludedSectionKeys: List<String>? = null,
)

@Serializable
data class PlexSelectServerResponse(
    val serverId: String,
    val slug: String,
    val saved: Boolean,
    val hotReloaded: Boolean,
    val serverName: String,
    val machineId: String,
    val baseUrl: String,
    val credentialSource: CredentialSource,
    val excludedLibraryCount: Int = 0,
)

fun PlexOAuthPinState.toDto(): PlexOAuthPinStatus =
    when (this) {
        PlexOAuthPinState.PENDING -> PlexOAuthPinStatus.PENDING
        PlexOAuthPinState.AUTHORIZED -> PlexOAuthPinStatus.AUTHORIZED
        PlexOAuthPinState.EXPIRED -> PlexOAuthPinStatus.EXPIRED
    }

fun PlexOAuthStartResult.toResponse(): PlexOAuthStartResponse =
    PlexOAuthStartResponse(
        pinId = pinId,
        authUrl = authUrl,
        expiresAtMs = expiresAtMs,
    )

fun PlexOAuthPollResult.toResponse(): PlexOAuthPollResponse =
    PlexOAuthPollResponse(
        pinId = pinId,
        status = status.toDto(),
        expiresAtMs = expiresAtMs,
    )

fun PlexConnectionOption.toDto(): PlexConnectionOptionDto =
    PlexConnectionOptionDto(
        uri = uri,
        protocol = protocol,
        local = local,
        relay = relay,
        ipv6 = ipv6,
    )

fun PlexDiscoveredServerItem.toDto(): PlexDiscoveredServerDto =
    PlexDiscoveredServerDto(
        name = name,
        machineId = machineId,
        productVersion = productVersion,
        platform = platform,
        owned = owned,
        presence = presence,
        connections = connections.map { it.toDto() },
    )

fun PlexDiscoveredServersResult.toResponse(): PlexDiscoveredServersResponse =
    PlexDiscoveredServersResponse(
        pinId = pinId,
        servers = servers.map { it.toDto() },
    )

fun PlexDiscoveredLibrariesResult.toResponse(): PlexDiscoveredLibrariesResponse =
    PlexDiscoveredLibrariesResponse(
        pinId = pinId,
        machineId = machineId,
        serverName = serverName,
        baseUrl = baseUrl,
        supportsLibraries = supportsLibraries,
        librariesFetchUnavailable = librariesFetchUnavailable,
        libraries = libraries.map { it.toDto() },
        existingExcludedSectionKeys = existingExcludedSectionKeys,
    )

fun PlexSelectServerResult.toResponse(): PlexSelectServerResponse =
    PlexSelectServerResponse(
        serverId = serverId,
        slug = slug,
        saved = saved,
        hotReloaded = hotReloaded,
        serverName = serverName,
        machineId = machineId,
        baseUrl = baseUrl,
        credentialSource = credentialSource,
        excludedLibraryCount = excludedLibraryCount,
    )
