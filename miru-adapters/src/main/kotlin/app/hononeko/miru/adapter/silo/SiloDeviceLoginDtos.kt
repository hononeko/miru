package app.hononeko.miru.adapter.silo

import app.hononeko.miru.adapter.SILO_DEVICE_LOGIN_CLIENT_PURPOSE
import app.hononeko.miru.adapter.SILO_DEVICE_LOGIN_DEFAULT_PLATFORM
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
internal data class SiloDeviceLoginCapabilityDto(
    val state: String? = null,
    @SerialName("remote_playback_handoff") val remotePlaybackHandoff: Boolean = false,
    @SerialName("jellyfin_quick_connect") val jellyfinQuickConnect: Boolean = false,
    @SerialName("protocol_versions") val protocolVersions: List<Int>? = null,
    val cancel: Boolean = false,
    @SerialName("opened_signal") val openedSignal: Boolean = false,
    @SerialName("session_binding") val sessionBinding: Boolean = false,
    val preapprove: Boolean = false,
)

@Serializable
internal data class SiloDeviceLoginStartRequestDto(
    @SerialName("device_name") val deviceName: String,
    @SerialName("device_platform") val devicePlatform: String = SILO_DEVICE_LOGIN_DEFAULT_PLATFORM,
    @SerialName("client_purpose") val clientPurpose: String = SILO_DEVICE_LOGIN_CLIENT_PURPOSE,
    val temporary: Boolean = false,
    val binding: String? = null,
)

@Serializable
internal data class SiloDeviceLoginStartResponseDto(
    @SerialName("device_code") val deviceCode: String? = null,
    @SerialName("user_code") val userCode: String? = null,
    @SerialName("match_code") val matchCode: String? = null,
    @SerialName("verification_uri") val verificationUri: String? = null,
    @SerialName("verification_uri_complete") val verificationUriComplete: String? = null,
    @SerialName("expires_at") val expiresAt: String? = null,
    @SerialName("expires_in") val expiresIn: Long? = null,
    val interval: Int? = null,
    @SerialName("device_name") val deviceName: String? = null,
    @SerialName("device_platform") val devicePlatform: String? = null,
    @SerialName("client_purpose") val clientPurpose: String? = null,
    val temporary: Boolean? = null,
) {
    override fun toString(): String =
        "SiloDeviceLoginStartResponseDto(" +
            "deviceCode=***, " +
            "userCode=***, " +
            "matchCode=${if (matchCode != null) "***" else "null"}, " +
            "verificationUri=$verificationUri, " +
            "verificationUriComplete=${if (verificationUriComplete != null) "***" else "null"}, " +
            "expiresAt=$expiresAt, " +
            "expiresIn=$expiresIn, " +
            "interval=$interval)"
}

@Serializable
internal data class SiloDeviceLoginPollRequestDto(
    @SerialName("device_code") val deviceCode: String,
    @SerialName("binding_secret") val bindingSecret: String? = null,
) {
    override fun toString(): String =
        "SiloDeviceLoginPollRequestDto(" +
            "deviceCode=***, " +
            "bindingSecret=${if (bindingSecret != null) "***" else "null"})"
}

@Serializable
internal data class SiloDeviceLoginUserDto(
    val id: String? = null,
    val username: String? = null,
    val email: String? = null,
    val role: String? = null,
    @SerialName("password_change_required") val passwordChangeRequired: Boolean = false,
)

@Serializable
internal data class SiloDeviceLoginTokensDto(
    @SerialName("access_token") val accessToken: String? = null,
    @SerialName("refresh_token") val refreshToken: String? = null,
    @SerialName("expires_in") val expiresIn: Long? = null,
    val user: SiloDeviceLoginUserDto? = null,
) {
    override fun toString(): String =
        "SiloDeviceLoginTokensDto(" +
            "accessToken=***, " +
            "refreshToken=${if (refreshToken != null) "***" else "null"}, " +
            "expiresIn=$expiresIn, " +
            "user=$user)"
}

@Serializable
internal data class SiloDeviceLoginPollResponseDto(
    val status: String? = null,
    @SerialName("poll_after") val pollAfter: Int? = null,
    val opened: Boolean? = null,
    @SerialName("expires_at") val expiresAt: String? = null,
    val tokens: SiloDeviceLoginTokensDto? = null,
    @SerialName("profile_id") val profileId: String? = null,
    @SerialName("profile_token") val profileToken: String? = null,
    val temporary: Boolean? = null,
    @SerialName("session_expires_at") val sessionExpiresAt: String? = null,
) {
    override fun toString(): String =
        "SiloDeviceLoginPollResponseDto(" +
            "status=$status, " +
            "pollAfter=$pollAfter, " +
            "opened=$opened, " +
            "expiresAt=$expiresAt, " +
            "tokens=$tokens, " +
            "profileId=$profileId, " +
            "profileToken=${if (profileToken != null) "***" else "null"}, " +
            "temporary=$temporary, " +
            "sessionExpiresAt=$sessionExpiresAt)"
}

@Serializable
internal data class SiloDeviceLoginCancelRequestDto(
    @SerialName("device_code") val deviceCode: String,
) {
    override fun toString(): String = "SiloDeviceLoginCancelRequestDto(deviceCode=***)"
}

@Serializable
internal data class SiloDeviceProfileDto(
    val id: String? = null,
    val name: String? = null,
    @SerialName("has_pin") val hasPin: Boolean = false,
    @SerialName("is_primary") val isPrimary: Boolean = false,
    @SerialName("is_child") val isChild: Boolean = false,
    @SerialName("avatar_url") val avatarUrl: String? = null,
)

@Serializable
internal data class SiloDeviceProfileCollectionDto(
    val items: List<SiloDeviceProfileDto>? = null,
)

@Serializable
internal data class SiloDeviceProblemErrorDto(
    val location: String? = null,
    val code: String? = null,
    val detail: String? = null,
)

@Serializable
internal data class SiloDeviceProblemDto(
    val type: String? = null,
    val code: String? = null,
    val title: String? = null,
    val detail: String? = null,
    val errors: List<SiloDeviceProblemErrorDto>? = null,
)
