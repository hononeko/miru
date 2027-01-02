package app.hononeko.miru.adapter

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

const val SILO_PROVIDER_NAME: String = "silo"
const val SILO_DEVICE_LOGIN_DEFAULT_PLATFORM: String = "web"
const val SILO_DEVICE_LOGIN_CLIENT_PURPOSE: String = "device_login"
const val SILO_DEVICE_LOGIN_MAX_DEVICE_NAME_LENGTH: Int = 120

/**
 * Capability document returned by Silo's `GET /api/v2/auth/device/capability` endpoint.
 */
data class SiloDeviceLoginCapability(
    val state: String,
    val cancel: Boolean = false,
    val openedSignal: Boolean = false,
    val sessionBinding: Boolean = false,
    val remotePlaybackHandoff: Boolean = false,
    val jellyfinQuickConnect: Boolean = false,
    val protocolVersions: List<Int> = emptyList(),
    val preapprove: Boolean = false,
) {
    val isAvailable: Boolean
        get() = state.equals(STATE_AVAILABLE, ignoreCase = true)

    companion object {
        const val STATE_AVAILABLE: String = "available"
        const val STATE_NOT_CONFIGURED: String = "not_configured"

        val NOT_CONFIGURED: SiloDeviceLoginCapability =
            SiloDeviceLoginCapability(state = STATE_NOT_CONFIGURED)
    }
}

/**
 * Cryptographic session binding pair for Silo API v2 device login (`session_binding == true`).
 *
 * Silo verifies [bindingSecret] by base64url-decoding it back to raw bytes and comparing
 * `base64urlNoPad(SHA-256(rawSecret))` against [binding].
 */
data class SiloDeviceSessionBinding(
    val binding: String,
    val bindingSecret: String,
) {
    override fun toString(): String = "SiloDeviceSessionBinding(binding=$binding, bindingSecret=***)"

    companion object {
        const val RAW_SECRET_BYTE_LENGTH: Int = 32
        private val DEFAULT_SECURE_RANDOM: SecureRandom = SecureRandom()
        private val BASE64_URL_NO_PAD: Base64.Encoder = Base64.getUrlEncoder().withoutPadding()

        /** Generates a fresh 256-bit random session binding pair. */
        fun generate(secureRandom: SecureRandom = DEFAULT_SECURE_RANDOM): SiloDeviceSessionBinding {
            val rawSecret = ByteArray(RAW_SECRET_BYTE_LENGTH)
            secureRandom.nextBytes(rawSecret)
            return fromRawSecret(rawSecret)
        }

        /**
         * Derives a [SiloDeviceSessionBinding] deterministically from [rawBytes] (must be 32 bytes).
         * Hashes the raw secret bytes with SHA-256 rather than the ASCII base64url string.
         */
        fun fromRawSecret(rawBytes: ByteArray): SiloDeviceSessionBinding {
            require(rawBytes.size == RAW_SECRET_BYTE_LENGTH) {
                "Silo device session binding raw secret must be exactly $RAW_SECRET_BYTE_LENGTH bytes"
            }
            val bindingSecret = BASE64_URL_NO_PAD.encodeToString(rawBytes)
            val digest = MessageDigest.getInstance("SHA-256").digest(rawBytes)
            val binding = BASE64_URL_NO_PAD.encodeToString(digest)
            return SiloDeviceSessionBinding(
                binding = binding,
                bindingSecret = bindingSecret,
            )
        }
    }
}

/**
 * Result returned by Silo's `POST /api/v2/auth/device/start` endpoint.
 */
data class SiloDeviceLoginStartResult(
    val deviceCode: String,
    val userCode: String,
    val verificationUri: String?,
    val verificationUriComplete: String?,
    val expiresAtMs: Long?,
    val pollIntervalSeconds: Int?,
    val matchCode: String? = null,
) {
    override fun toString(): String =
        "SiloDeviceLoginStartResult(" +
            "deviceCode=***, " +
            "userCode=***, " +
            "verificationUri=$verificationUri, " +
            "verificationUriComplete=${if (verificationUriComplete != null) "***" else "null"}, " +
            "expiresAtMs=$expiresAtMs, " +
            "pollIntervalSeconds=$pollIntervalSeconds, " +
            "matchCode=${if (matchCode != null) "***" else "null"})"
}

/**
 * Account metadata returned by Silo's device login approval payload or `GET /api/v2/account/me`.
 */
data class SiloDeviceAccountInfo(
    val id: String,
    val username: String,
    val email: String? = null,
    val passwordChangeRequired: Boolean = false,
    val role: String? = null,
)

/**
 * Profile metadata returned by Silo's `GET /api/v2/profiles` endpoint.
 */
data class SiloDeviceProfileInfo(
    val id: String,
    val name: String,
    val hasPin: Boolean = false,
    val isPrimary: Boolean = false,
    val isChild: Boolean = false,
    val avatarUrl: String? = null,
)

/**
 * Typed outcome of polling `POST /api/v2/auth/device/poll`.
 */
sealed interface SiloDeviceLoginPollOutcome {
    data class Pending(
        val opened: Boolean = false,
        val pollAfterSeconds: Int? = null,
        val expiresAtMs: Long? = null,
    ) : SiloDeviceLoginPollOutcome

    data class Approved(
        val accessToken: String,
        val user: SiloDeviceAccountInfo?,
        val profileId: String?,
        val refreshToken: String? = null,
        val profileToken: String? = null,
        val sessionExpiresAtMs: Long? = null,
    ) : SiloDeviceLoginPollOutcome {
        override fun toString(): String =
            "Approved(" +
                "accessToken=***, " +
                "user=$user, " +
                "profileId=$profileId, " +
                "refreshToken=${if (refreshToken != null) "***" else "null"}, " +
                "profileToken=${if (profileToken != null) "***" else "null"}, " +
                "sessionExpiresAtMs=$sessionExpiresAtMs)"
    }

    data object Denied : SiloDeviceLoginPollOutcome

    data object Canceled : SiloDeviceLoginPollOutcome

    data object Expired : SiloDeviceLoginPollOutcome

    data object Consumed : SiloDeviceLoginPollOutcome
}

/**
 * Typed outcome of `GET /api/v2/profiles` for an authenticated Silo device login session.
 */
sealed interface SiloProfilesOutcome {
    data class Loaded(
        val profiles: List<SiloDeviceProfileInfo>,
    ) : SiloProfilesOutcome

    data object PasswordChangeRequired : SiloProfilesOutcome
}

/**
 * Port for Silo API v2 device login, account verification, profile inspection, and session cleanup.
 */
interface SiloDeviceLoginClientPort {
    suspend fun getCapability(baseUrl: String): Either<MiruError, SiloDeviceLoginCapability>

    suspend fun startDeviceLogin(
        baseUrl: String,
        deviceName: String,
        devicePlatform: String = SILO_DEVICE_LOGIN_DEFAULT_PLATFORM,
        binding: String? = null,
    ): Either<MiruError, SiloDeviceLoginStartResult>

    suspend fun pollDeviceLogin(
        baseUrl: String,
        deviceCode: String,
        bindingSecret: String? = null,
    ): Either<MiruError, SiloDeviceLoginPollOutcome>

    suspend fun getCurrentAccount(
        baseUrl: String,
        accessToken: String,
    ): Either<MiruError, SiloDeviceAccountInfo>

    suspend fun listProfiles(
        baseUrl: String,
        accessToken: String,
    ): Either<MiruError, SiloProfilesOutcome>

    suspend fun logoutBestEffort(
        baseUrl: String,
        accessToken: String,
    )

    suspend fun cancelBestEffort(
        baseUrl: String,
        deviceCode: String,
    )
}
