package app.hononeko.miru.auth.selflink

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.MediaServerRecord
import arrow.core.Either
import kotlinx.serialization.Serializable

/** Passwordless verification flow type presented to viewers during self-service media account linking. */
@Serializable
enum class SelfLinkFlowType {
    QUICK_CONNECT,
    PLEX_PIN_OAUTH,
    SILO_DEVICE_LOGIN,
}

/** Input passed to [SelfLinkVerificationProvider.start] to initiate a passwordless proof-of-control flow. */
data class SelfLinkProviderStartRequest(
    val server: MediaServerRecord,
    val accountId: String,
    val username: String,
    val deviceName: String,
)

/**
 * Opaque provider-owned verification session carrier kept exclusively in server memory during an
 * active self-link attempt. Implementations MUST redact all secrets, codes, and tokens in [toString].
 */
interface SelfLinkProviderSession {
    val serverId: String
    val serverType: String
}

/** Initial verification challenge returned by [SelfLinkVerificationProvider.start]. */
data class SelfLinkProviderStartResult(
    val session: SelfLinkProviderSession,
    val code: String? = null,
    val authUrl: String? = null,
    val verificationUrl: String? = null,
    val expiresAtMs: Long? = null,
    val pollIntervalSeconds: Int = DEFAULT_POLL_INTERVAL_SECONDS,
) {
    override fun toString(): String =
        "SelfLinkProviderStartResult(session=$session, code=${if (code != null) "***" else "null"}, " +
            "authUrl=${if (authUrl != null) "***" else "null"}, " +
            "verificationUrl=${if (verificationUrl != null) "***" else "null"}, expiresAtMs=$expiresAtMs, " +
            "pollIntervalSeconds=$pollIntervalSeconds)"

    companion object {
        const val DEFAULT_POLL_INTERVAL_SECONDS = 2
    }
}

/** Result of polling an active [SelfLinkProviderSession] via [SelfLinkVerificationProvider.poll]. */
sealed interface SelfLinkProviderPollOutcome {
    data class Pending(
        val expiresAtMs: Long? = null,
        val pollIntervalSeconds: Int? = null,
        val opened: Boolean = false,
    ) : SelfLinkProviderPollOutcome

    data class Verified(
        val externalUserIds: List<String>,
        val pinProtectedProfilesExcluded: Boolean = false,
    ) : SelfLinkProviderPollOutcome

    data class Expired(
        val message: String? = null,
    ) : SelfLinkProviderPollOutcome

    data class Denied(
        val message: String? = null,
    ) : SelfLinkProviderPollOutcome

    data class Canceled(
        val message: String? = null,
    ) : SelfLinkProviderPollOutcome

    data class Failed(
        val message: String,
    ) : SelfLinkProviderPollOutcome
}

/**
 * Provider-agnostic SPI for passwordless self-service media account verification (e.g., Jellyfin
 * Quick Connect, Plex PIN OAuth, or Silo Device Login).
 *
 * Implementations MUST never persist or return upstream user tokens and MUST revoke/logout any
 * temporary upstream session immediately after extracting the verified external user ID(s).
 */
interface SelfLinkVerificationProvider {
    val serverType: String
    val flowType: SelfLinkFlowType

    fun isAvailable(): Boolean = true

    /**
     * Optional non-blocking capability check run when an admin opts a server into self-linking.
     * Returns a user-facing warning message if upstream prerequisites appear disabled or unreachable,
     * or `null` when ready.
     */
    suspend fun checkCapabilityWarning(server: MediaServerRecord): String? = null

    suspend fun start(request: SelfLinkProviderStartRequest): Either<MiruError, SelfLinkProviderStartResult>

    suspend fun poll(session: SelfLinkProviderSession): Either<MiruError, SelfLinkProviderPollOutcome>

    suspend fun cancelBestEffort(session: SelfLinkProviderSession) {}
}
