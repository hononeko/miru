package app.hononeko.miru.http

import app.hononeko.miru.adapter.CredentialSource
import kotlinx.serialization.Serializable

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
)

@Serializable
data class AdminServersResponse(
    val servers: List<AdminServerStatusDto>,
    val maxServers: Int = 10,
    val activeCount: Int = 0,
    val encryptionKeyConfigured: Boolean = false,
)

@Serializable
data class UpdateMediaServerRequest(
    val externalUrl: String? = null,
    val slug: String? = null,
    val name: String? = null,
)

@Serializable
data class ConnectMediaServerRequest(
    val serverType: String,
    val baseUrl: String,
    val token: String,
    val externalUrl: String? = null,
    val slug: String? = null,
    val name: String? = null,
) {
    override fun toString(): String =
        "ConnectMediaServerRequest(serverType=$serverType, baseUrl=$baseUrl, token=***, " +
            "externalUrl=$externalUrl, slug=$slug, name=$name)"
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
