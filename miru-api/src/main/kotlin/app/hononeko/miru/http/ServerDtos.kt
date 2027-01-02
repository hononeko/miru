package app.hononeko.miru.http

import app.hononeko.miru.adapter.CredentialSource
import app.hononeko.miru.adapter.HistoryExportMode
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.service.AdminServerLibrariesResult
import app.hononeko.miru.service.AdminServerLibraryEntry
import app.hononeko.miru.service.AdminServerStatus
import app.hononeko.miru.service.AdminServersListResult
import app.hononeko.miru.service.ConnectMediaServerCommand
import app.hononeko.miru.service.ConnectMediaServerResult
import app.hononeko.miru.service.DisconnectServerResult
import app.hononeko.miru.service.DiscoveredServerLibrary
import app.hononeko.miru.service.MediaServerProviderDescriptor
import app.hononeko.miru.service.MediaServerSummary
import app.hononeko.miru.service.MediaServersListResult
import app.hononeko.miru.service.ProbeMediaServerCommand
import app.hononeko.miru.service.ProbeMediaServerResult
import app.hononeko.miru.service.RemoveServerResult
import app.hononeko.miru.service.ServerDataSummary
import app.hononeko.miru.service.UpdateExcludedLibrariesResult
import kotlinx.serialization.Serializable

@Serializable
data class MediaServerCapabilitiesDto(
    val supportsLibraries: Boolean = true,
    val supportsLibraryAccess: Boolean = true,
    val supportsUserRoster: Boolean = true,
    val supportsTermination: Boolean = true,
    val supportsRealtime: Boolean = true,
    val supportsDeepLinks: Boolean = true,
    val supportsMediaChildren: Boolean = true,
    val supportsMediaDetails: Boolean = true,
    val supportsPlaybackProgress: Boolean = true,
    val supportsUserIdentity: Boolean = true,
    val supportedMediaTypes: List<String> = emptyList(),
    val historyExportMode: String = HistoryExportMode.NONE.name,
    val supportsMediaRequests: Boolean = false,
    val supportsReportedIssues: Boolean = false,
)

@Serializable
data class MediaServerProviderDescriptorDto(
    val serverType: String,
    val displayName: String,
    val category: String,
    val sortOrder: Int,
    val authMethods: List<String>,
    val capabilities: MediaServerCapabilitiesDto = MediaServerCapabilities.FULL.toDto(),
    val supportsSelfLinking: Boolean = false,
)

@Serializable
data class MediaServerSummaryDto(
    val id: String,
    val slug: String? = null,
    val name: String,
    val serverType: String,
    val configured: Boolean,
    val reachable: Boolean,
    val websocketEnabled: Boolean,
    val websocketState: String,
    val externalUrl: String? = null,
    val capabilities: MediaServerCapabilitiesDto = MediaServerCapabilities.FULL.toDto(),
)

@Serializable
data class MediaServersResponse(
    val servers: List<MediaServerSummaryDto>,
)

@Serializable
data class ServerDataSummaryDto(
    val plays: Long,
    val users: Long,
    val libraries: Long,
)

@Serializable
data class AdminServerStatusDto(
    val id: String? = null,
    val slug: String? = null,
    val name: String,
    val serverType: String,
    val configured: Boolean,
    val credentialSource: CredentialSource,
    val authMethod: String? = null,
    val authUsername: String? = null,
    val envManaged: Boolean = false,
    val envKey: String? = null,
    val machineId: String? = null,
    val baseUrl: String? = null,
    val externalUrl: String? = null,
    val pollIntervalSeconds: Int? = null,
    val reachable: Boolean,
    val websocketEnabled: Boolean,
    val websocketState: String,
    val statusMessage: String? = null,
    val lastCheckedAtMs: Long? = null,
    val canDisconnect: Boolean = false,
    val canRemove: Boolean = false,
    val dataSummary: ServerDataSummaryDto? = null,
    val tautulliBasePath: String? = null,
    val capabilities: MediaServerCapabilitiesDto = MediaServerCapabilities.FULL.toDto(),
    val excludedLibraryCount: Int = 0,
    val version: String? = null,
    val platform: String? = null,
    val allowSelfLinking: Boolean = false,
    val supportsSelfLinking: Boolean = false,
    val selfLinkingWarning: String? = null,
)

@Serializable
data class AdminServersResponse(
    val servers: List<AdminServerStatusDto>,
    val maxServers: Int = 10,
    val activeCount: Int = 0,
    val encryptionKeyConfigured: Boolean = false,
    val availableProviders: List<MediaServerProviderDescriptorDto> = emptyList(),
)

@Serializable
data class UpdateMediaServerRequest(
    val externalUrl: PatchField<String?> = PatchField.Absent,
    val slug: PatchField<String> = PatchField.Absent,
    val name: PatchField<String> = PatchField.Absent,
    val allowSelfLinking: PatchField<Boolean> = PatchField.Absent,
)

@Serializable
data class DiscoveredServerLibraryDto(
    val sectionKey: String,
    val title: String,
    val sectionType: String,
    val itemCount: Int? = null,
)

@Serializable
data class ProbeMediaServerRequest(
    val serverType: String,
    val baseUrl: String,
    val token: String? = null,
    val authMethod: String? = null,
    val username: String? = null,
    val password: String? = null,
    val externalUrl: String? = null,
    val slug: String? = null,
    val name: String? = null,
) {
    override fun toString(): String =
        "ProbeMediaServerRequest(serverType=$serverType, baseUrl=$baseUrl, authMethod=$authMethod, " +
            "token=${if (token != null) "***" else "null"}, username=$username, " +
            "password=${if (password != null) "***" else "null"}, " +
            "externalUrl=$externalUrl, slug=$slug, name=$name)"
}

@Serializable
data class ProbeMediaServerResponse(
    val serverName: String,
    val serverType: String,
    val machineId: String,
    val baseUrl: String,
    val supportsLibraries: Boolean,
    val librariesFetchUnavailable: Boolean,
    val libraries: List<DiscoveredServerLibraryDto>,
    val existingExcludedSectionKeys: List<String> = emptyList(),
)

@Serializable
data class ConnectMediaServerRequest(
    val serverType: String,
    val baseUrl: String,
    val token: String? = null,
    val authMethod: String? = null,
    val username: String? = null,
    val password: String? = null,
    val externalUrl: String? = null,
    val slug: String? = null,
    val name: String? = null,
    val excludedSectionKeys: List<String>? = null,
) {
    override fun toString(): String =
        "ConnectMediaServerRequest(serverType=$serverType, baseUrl=$baseUrl, authMethod=$authMethod, " +
            "token=${if (token != null) "***" else "null"}, username=$username, " +
            "password=${if (password != null) "***" else "null"}, " +
            "externalUrl=$externalUrl, slug=$slug, name=$name, excludedCount=${excludedSectionKeys?.size})"
}

@Serializable
data class ConnectMediaServerResponse(
    val serverId: String,
    val slug: String,
    val serverName: String,
    val serverType: String,
    val machineId: String,
    val baseUrl: String,
    val externalUrl: String? = null,
    val hotReloaded: Boolean,
    val reachable: Boolean,
    val excludedLibraryCount: Int = 0,
)

@Serializable
data class DisconnectServerResponse(
    val serverId: String,
    val serverName: String,
    val serverType: String,
    val disconnected: Boolean,
    val closedSessions: Int,
    val credentialRevoked: Boolean,
    val revocationNotice: String? = null,
)

@Serializable
data class RemoveServerResponse(
    val serverId: String,
    val serverName: String,
    val serverType: String,
    val removed: Boolean,
    val deletedPlays: Long,
    val deletedUsers: Long,
    val deletedLibraries: Long,
)

@Serializable
data class AdminServerLibraryDto(
    val sectionKey: String,
    val title: String,
    val sectionType: String,
    val itemCount: Int,
    val childCount: Int,
    val leafCount: Int,
    val totalSizeBytes: Long,
    val lastSyncedAtMs: Long? = null,
    val synced: Boolean,
    val excluded: Boolean,
    val activeStreamCount: Int = 0,
    val bundleId: String? = null,
    val bundleName: String? = null,
    val bundleActiveMemberCount: Int? = null,
)

@Serializable
data class AdminServerLibrariesResponse(
    val serverId: String,
    val serverName: String,
    val serverType: String,
    val liveFetchUnavailable: Boolean,
    val libraries: List<AdminServerLibraryDto>,
)

@Serializable
data class UpdateExcludedLibrariesRequest(
    val excludedSectionKeys: List<String> = emptyList(),
)

@Serializable
data class UpdateExcludedLibrariesResponse(
    val serverId: String,
    val serverName: String,
    val serverType: String,
    val liveFetchUnavailable: Boolean,
    val libraries: List<AdminServerLibraryDto>,
    val discardedStreamCount: Int,
    val reEnabledSectionKeys: List<String>,
)

fun MediaServerCapabilities.toDto(): MediaServerCapabilitiesDto =
    MediaServerCapabilitiesDto(
        supportsLibraries = supportsLibraries,
        supportsLibraryAccess = supportsLibraryAccess,
        supportsUserRoster = supportsUserRoster,
        supportsTermination = supportsTermination,
        supportsRealtime = supportsRealtime,
        supportsDeepLinks = supportsDeepLinks,
        supportsMediaChildren = supportsMediaChildren,
        supportsMediaDetails = supportsMediaDetails,
        supportsPlaybackProgress = supportsPlaybackProgress,
        supportsUserIdentity = supportsUserIdentity,
        supportedMediaTypes = supportedMediaTypes.sortedBy { it.ordinal }.map { it.name.lowercase() },
        historyExportMode = historyExportMode.name,
        supportsMediaRequests = supportsMediaRequests,
        supportsReportedIssues = supportsReportedIssues,
    )

fun MediaServerProviderDescriptor.toDto(): MediaServerProviderDescriptorDto =
    MediaServerProviderDescriptorDto(
        serverType = serverType,
        displayName = displayName,
        category = category.name,
        sortOrder = sortOrder,
        authMethods = authMethods.map { it.name },
        capabilities = capabilities.toDto(),
        supportsSelfLinking = supportsSelfLinking,
    )

fun MediaServerSummary.toDto(): MediaServerSummaryDto =
    MediaServerSummaryDto(
        id = id,
        slug = slug,
        name = name,
        serverType = serverType,
        configured = configured,
        reachable = reachable,
        websocketEnabled = websocketEnabled,
        websocketState = websocketState,
        externalUrl = externalUrl,
        capabilities = capabilities.toDto(),
    )

fun MediaServersListResult.toResponse(): MediaServersResponse =
    MediaServersResponse(servers = servers.map { it.toDto() })

fun ServerDataSummary.toDto(): ServerDataSummaryDto =
    ServerDataSummaryDto(
        plays = plays,
        users = users,
        libraries = libraries,
    )

fun AdminServerStatus.toDto(): AdminServerStatusDto =
    AdminServerStatusDto(
        id = id,
        slug = slug,
        name = name,
        serverType = serverType,
        configured = configured,
        credentialSource = credentialSource,
        authMethod = authMethod,
        authUsername = authUsername,
        envManaged = envManaged,
        envKey = envKey,
        machineId = machineId,
        baseUrl = baseUrl,
        externalUrl = externalUrl,
        pollIntervalSeconds = pollIntervalSeconds,
        reachable = reachable,
        websocketEnabled = websocketEnabled,
        websocketState = websocketState,
        statusMessage = statusMessage,
        lastCheckedAtMs = lastCheckedAtMs,
        canDisconnect = canDisconnect,
        canRemove = canRemove,
        dataSummary = dataSummary?.toDto(),
        tautulliBasePath = tautulliBasePath,
        capabilities = capabilities.toDto(),
        excludedLibraryCount = excludedLibraryCount,
        version = version,
        platform = platform,
        allowSelfLinking = allowSelfLinking,
        supportsSelfLinking = supportsSelfLinking,
        selfLinkingWarning = selfLinkingWarning,
    )

fun AdminServersListResult.toResponse(): AdminServersResponse =
    AdminServersResponse(
        servers = servers.map { it.toDto() },
        maxServers = maxServers,
        activeCount = activeCount,
        encryptionKeyConfigured = encryptionKeyConfigured,
        availableProviders = availableProviders.map { it.toDto() },
    )

fun DiscoveredServerLibrary.toDto(): DiscoveredServerLibraryDto =
    DiscoveredServerLibraryDto(
        sectionKey = sectionKey,
        title = title,
        sectionType = sectionType,
        itemCount = itemCount,
    )

fun ProbeMediaServerRequest.toCommand(): ProbeMediaServerCommand =
    ProbeMediaServerCommand(
        serverType = serverType,
        baseUrl = baseUrl,
        token = token,
        authMethod = authMethod,
        username = username,
        password = password,
        externalUrl = externalUrl,
        slug = slug,
        name = name,
    )

fun ProbeMediaServerResult.toResponse(): ProbeMediaServerResponse =
    ProbeMediaServerResponse(
        serverName = serverName,
        serverType = serverType,
        machineId = machineId,
        baseUrl = baseUrl,
        supportsLibraries = supportsLibraries,
        librariesFetchUnavailable = librariesFetchUnavailable,
        libraries = libraries.map { it.toDto() },
        existingExcludedSectionKeys = existingExcludedSectionKeys,
    )

fun ConnectMediaServerRequest.toCommand(): ConnectMediaServerCommand =
    ConnectMediaServerCommand(
        serverType = serverType,
        baseUrl = baseUrl,
        token = token,
        authMethod = authMethod,
        username = username,
        password = password,
        externalUrl = externalUrl,
        slug = slug,
        name = name,
        excludedSectionKeys = excludedSectionKeys,
    )

fun ConnectMediaServerResult.toResponse(): ConnectMediaServerResponse =
    ConnectMediaServerResponse(
        serverId = serverId,
        slug = slug,
        serverName = serverName,
        serverType = serverType,
        machineId = machineId,
        baseUrl = baseUrl,
        externalUrl = externalUrl,
        hotReloaded = hotReloaded,
        reachable = reachable,
        excludedLibraryCount = excludedLibraryCount,
    )

fun DisconnectServerResult.toResponse(): DisconnectServerResponse =
    DisconnectServerResponse(
        serverId = serverId,
        serverName = serverName,
        serverType = serverType,
        disconnected = disconnected,
        closedSessions = closedSessions,
        credentialRevoked = credentialRevoked,
        revocationNotice = revocationNotice,
    )

fun RemoveServerResult.toResponse(): RemoveServerResponse =
    RemoveServerResponse(
        serverId = serverId,
        serverName = serverName,
        serverType = serverType,
        removed = removed,
        deletedPlays = deletedPlays,
        deletedUsers = deletedUsers,
        deletedLibraries = deletedLibraries,
    )

fun AdminServerLibraryEntry.toDto(): AdminServerLibraryDto =
    AdminServerLibraryDto(
        sectionKey = sectionKey,
        title = title,
        sectionType = sectionType,
        itemCount = itemCount,
        childCount = childCount,
        leafCount = leafCount,
        totalSizeBytes = totalSizeBytes,
        lastSyncedAtMs = lastSyncedAtMs,
        synced = synced,
        excluded = excluded,
        activeStreamCount = activeStreamCount,
        bundleId = bundleId,
        bundleName = bundleName,
        bundleActiveMemberCount = bundleActiveMemberCount,
    )

fun AdminServerLibrariesResult.toResponse(): AdminServerLibrariesResponse =
    AdminServerLibrariesResponse(
        serverId = serverId,
        serverName = serverName,
        serverType = serverType,
        liveFetchUnavailable = liveFetchUnavailable,
        libraries = libraries.map { it.toDto() },
    )

fun UpdateExcludedLibrariesResult.toResponse(): UpdateExcludedLibrariesResponse =
    UpdateExcludedLibrariesResponse(
        serverId = serverId,
        serverName = serverName,
        serverType = serverType,
        liveFetchUnavailable = liveFetchUnavailable,
        libraries = libraries.map { it.toDto() },
        discardedStreamCount = discardedStreamCount,
        reEnabledSectionKeys = reEnabledSectionKeys,
    )
