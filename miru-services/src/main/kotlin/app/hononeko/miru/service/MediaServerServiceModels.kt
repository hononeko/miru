package app.hononeko.miru.service

import app.hononeko.miru.adapter.CredentialSource
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaServerCategory
import app.hononeko.miru.adapter.ServerAuthMethod

data class MediaServerSummary(
    val id: String,
    val slug: String? = null,
    val name: String,
    val serverType: String,
    val configured: Boolean,
    val reachable: Boolean,
    val websocketEnabled: Boolean,
    val websocketState: String,
    val externalUrl: String? = null,
    val capabilities: MediaServerCapabilities = MediaServerCapabilities.FULL,
)

data class MediaServersListResult(
    val servers: List<MediaServerSummary>,
)

data class ServerDataSummary(
    val plays: Long,
    val users: Long,
    val libraries: Long,
)

data class MediaServerProviderDescriptor(
    val serverType: String,
    val displayName: String,
    val category: MediaServerCategory,
    val sortOrder: Int,
    val authMethods: List<ServerAuthMethod>,
    val capabilities: MediaServerCapabilities = MediaServerCapabilities.FULL,
    val supportsSelfLinking: Boolean = false,
)

data class AdminServerStatus(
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
    val dataSummary: ServerDataSummary? = null,
    val tautulliBasePath: String? = null,
    val capabilities: MediaServerCapabilities = MediaServerCapabilities.FULL,
    val excludedLibraryCount: Int = 0,
    val version: String? = null,
    val platform: String? = null,
    val allowSelfLinking: Boolean = false,
    val supportsSelfLinking: Boolean = false,
    val selfLinkingWarning: String? = null,
)

data class AdminServersListResult(
    val servers: List<AdminServerStatus>,
    val maxServers: Int = 10,
    val activeCount: Int = 0,
    val encryptionKeyConfigured: Boolean = false,
    val availableProviders: List<MediaServerProviderDescriptor> = emptyList(),
)

data class DiscoveredServerLibrary(
    val sectionKey: String,
    val title: String,
    val sectionType: String,
    val itemCount: Int? = null,
)

data class ProbeMediaServerCommand(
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
        "ProbeMediaServerCommand(serverType=$serverType, baseUrl=$baseUrl, authMethod=$authMethod, " +
            "token=${if (token != null) "***" else "null"}, username=$username, " +
            "password=${if (password != null) "***" else "null"}, " +
            "externalUrl=$externalUrl, slug=$slug, name=$name)"
}

data class ProbeMediaServerResult(
    val serverName: String,
    val serverType: String,
    val machineId: String,
    val baseUrl: String,
    val supportsLibraries: Boolean,
    val librariesFetchUnavailable: Boolean,
    val libraries: List<DiscoveredServerLibrary>,
    val existingExcludedSectionKeys: List<String> = emptyList(),
)

data class ConnectMediaServerCommand(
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
        "ConnectMediaServerCommand(serverType=$serverType, baseUrl=$baseUrl, authMethod=$authMethod, " +
            "token=${if (token != null) "***" else "null"}, username=$username, " +
            "password=${if (password != null) "***" else "null"}, " +
            "externalUrl=$externalUrl, slug=$slug, name=$name, excludedCount=${excludedSectionKeys?.size})"
}

data class ConnectMediaServerResult(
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

data class DisconnectServerResult(
    val serverId: String,
    val serverName: String,
    val serverType: String,
    val disconnected: Boolean,
    val closedSessions: Int,
    val credentialRevoked: Boolean,
    val revocationNotice: String? = null,
)

data class RemoveServerResult(
    val serverId: String,
    val serverName: String,
    val serverType: String,
    val removed: Boolean,
    val deletedPlays: Long,
    val deletedUsers: Long,
    val deletedLibraries: Long,
)
