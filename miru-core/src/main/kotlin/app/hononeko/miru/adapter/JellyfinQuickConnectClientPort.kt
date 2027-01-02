package app.hononeko.miru.adapter

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either

const val JELLYFIN_PROVIDER_NAME: String = "jellyfin"
const val JELLYFIN_MIRU_APP_NAME: String = "Miru"

data class JellyfinPublicServerInfo(
    val id: String,
    val serverName: String,
    val version: String?,
)

data class JellyfinQuickConnectInitiateResult(
    val secret: String,
    val code: String,
    val dateAddedMs: Long?,
) {
    override fun toString(): String =
        "JellyfinQuickConnectInitiateResult(secret=***, code=***, dateAddedMs=$dateAddedMs)"
}

sealed interface JellyfinQuickConnectPollOutcome {
    data object Pending : JellyfinQuickConnectPollOutcome

    data object Authenticated : JellyfinQuickConnectPollOutcome

    data object Expired : JellyfinQuickConnectPollOutcome
}

data class JellyfinQuickConnectAuthSession(
    val accessToken: String,
    val userId: String?,
    val userName: String?,
    val isAdministrator: Boolean,
) {
    override fun toString(): String =
        "JellyfinQuickConnectAuthSession(accessToken=***, userId=$userId, userName=$userName, isAdministrator=$isAdministrator)"
}

data class JellyfinCreatedAuthKey(
    val accessToken: String,
    val appName: String,
    /** Null when Jellyfin sends no timestamp Miru can read; only used to order keys */
    val dateCreatedMs: Long?,
) {
    override fun toString(): String =
        "JellyfinCreatedAuthKey(accessToken=***, appName=$appName, dateCreatedMs=$dateCreatedMs)"
}

/**
 * Port for Jellyfin Quick Connect onboarding endpoints.
 */
interface JellyfinQuickConnectClientPort {
    suspend fun fetchPublicSystemInfo(baseUrl: String): Either<MiruError, JellyfinPublicServerInfo>

    suspend fun isQuickConnectEnabled(baseUrl: String): Either<MiruError, Boolean>

    suspend fun initiateQuickConnect(
        baseUrl: String,
        deviceId: String,
        deviceName: String = JELLYFIN_MIRU_APP_NAME,
    ): Either<MiruError, JellyfinQuickConnectInitiateResult>

    suspend fun checkQuickConnect(
        baseUrl: String,
        secret: String,
        deviceId: String,
        deviceName: String = JELLYFIN_MIRU_APP_NAME,
    ): Either<MiruError, JellyfinQuickConnectPollOutcome>

    suspend fun authenticateWithQuickConnect(
        baseUrl: String,
        secret: String,
        deviceId: String,
        deviceName: String = JELLYFIN_MIRU_APP_NAME,
    ): Either<MiruError, JellyfinQuickConnectAuthSession>

    suspend fun createApiKey(
        baseUrl: String,
        accessToken: String,
        deviceId: String,
        appName: String = JELLYFIN_MIRU_APP_NAME,
    ): Either<MiruError, Unit>

    suspend fun listApiKeys(
        baseUrl: String,
        accessToken: String,
        deviceId: String,
    ): Either<MiruError, List<JellyfinCreatedAuthKey>>

    suspend fun logoutSessionBestEffort(
        baseUrl: String,
        accessToken: String,
        deviceId: String,
        deviceName: String = JELLYFIN_MIRU_APP_NAME,
    )

    suspend fun deleteApiKeyBestEffort(
        baseUrl: String,
        workingApiKey: String,
        keyToDelete: String,
        deviceId: String,
    )
}
