package app.hononeko.miru.adapter

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either

data class PlexPinStart(
    val pinId: Long,
    val code: String,
    val authUrl: String,
    val expiresAtMs: Long,
) {
    override fun toString(): String = "PlexPinStart(pinId=$pinId, code=***, authUrl=***, expiresAtMs=$expiresAtMs)"
}

sealed interface PlexPinPollResult {
    data class Pending(
        val expiresAtMs: Long,
    ) : PlexPinPollResult

    data class Authorized(
        val authToken: String,
    ) : PlexPinPollResult {
        override fun toString(): String = "Authorized(authToken=***)"
    }

    data object Expired : PlexPinPollResult
}

data class DiscoveredPlexConnection(
    val uri: String,
    val protocol: String,
    val local: Boolean,
    val relay: Boolean,
    val ipv6: Boolean,
)

data class DiscoveredPlexServer(
    val name: String,
    val machineId: String,
    val productVersion: String?,
    val platform: String?,
    val owned: Boolean,
    val presence: Boolean,
    val accessToken: String?,
    val connections: List<DiscoveredPlexConnection>,
) {
    override fun toString(): String =
        "DiscoveredPlexServer(name=$name, machineId=$machineId, productVersion=$productVersion, platform=$platform, " +
            "owned=$owned, presence=$presence, accessToken=${if (accessToken != null) "***" else "null"}, " +
            "connections=${connections.size})"
}

data class PlexVerifiedUser(
    val id: Long,
    val username: String? = null,
    val title: String? = null,
    val email: String? = null,
) {
    override fun toString(): String =
        "PlexVerifiedUser(id=$id, username=$username, title=$title, email=${if (email != null) "***" else "null"})"
}

/**
 * Port for Plex.tv PIN OAuth, user identity verification, and server resource discovery.
 */
interface PlexOAuthClientPort {
    suspend fun createPin(
        clientIdentifier: String,
        deviceName: String? = null,
    ): Either<MiruError, PlexPinStart>

    suspend fun pollPin(
        pinId: Long,
        code: String,
        clientIdentifier: String,
        deviceName: String? = null,
    ): Either<MiruError, PlexPinPollResult>

    suspend fun fetchUser(
        authToken: String,
        clientIdentifier: String,
        deviceName: String? = null,
    ): Either<MiruError, PlexVerifiedUser>

    suspend fun fetchResources(
        authToken: String,
        clientIdentifier: String,
    ): Either<MiruError, List<DiscoveredPlexServer>>

    suspend fun verifyServerIdentity(baseUrl: String): Either<MiruError, String>
}
