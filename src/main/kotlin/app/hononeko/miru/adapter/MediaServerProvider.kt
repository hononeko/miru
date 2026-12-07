package app.hononeko.miru.adapter

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.MediaServerRecord
import arrow.core.Either
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Provider-neutral contract for a real-time notification listener (e.g. WebSocket) attached to a
 * media server connection.
 */
interface MediaServerNotificationSource {
    val events: SharedFlow<MediaServerEvent>
    val reconnected: Flow<Unit>
    val connectionState: StateFlow<ConnectionState>

    /** Interrupts any active backoff sleep so the listener retries immediately after health recovery. */
    fun wakeUp()

    /** Starts the notification loop idempotently. */
    fun start(): Job

    /** Cancels and joins the notification loop, transitioning state to [ConnectionState.Stopped]. */
    suspend fun stop()
}

/**
 * Provider-neutral connection parameters passed to [MediaServerProvider.openConnection] when
 * constructing a live adapter and optional notification source for a server instance.
 */
data class ServerInstanceConnectionConfig(
    val baseUrl: String,
    val secret: String,
    val pollIntervalSeconds: Int,
    val websocketEnabled: Boolean,
    val clientIdentifier: String? = null,
    val requestTimeoutSeconds: Int = ServerRuntimeOptions.DEFAULT_REQUEST_TIMEOUT_SECONDS,
) {
    override fun toString(): String =
        "ServerInstanceConnectionConfig(baseUrl=$baseUrl, secret=***, " +
            "pollIntervalSeconds=$pollIntervalSeconds, requestTimeoutSeconds=$requestTimeoutSeconds, " +
            "websocketEnabled=$websocketEnabled, clientIdentifier=$clientIdentifier)"
}

/**
 * Declarative environment-configured server credentials (`MEDIA_SERVER_<KEY>_*`).
 */
data class StaticServerConfig(
    val baseUrl: String,
    val secret: String,
    val clientIdentifier: String? = null,
    val envKey: String? = null,
    val name: String? = null,
    val slug: String? = null,
    val externalUrl: String? = null,
    val pollIntervalOverrideSeconds: Int? = null,
    val requestTimeoutOverrideSeconds: Int? = null,
    val websocketEnabledOverride: Boolean? = null,
) {
    override fun toString(): String =
        "StaticServerConfig(envKey=$envKey, baseUrl=$baseUrl, secret=***, " +
            "name=$name, slug=$slug, externalUrl=$externalUrl, clientIdentifier=$clientIdentifier, " +
            "pollIntervalOverrideSeconds=$pollIntervalOverrideSeconds, " +
            "requestTimeoutOverrideSeconds=$requestTimeoutOverrideSeconds, " +
            "websocketEnabledOverride=$websocketEnabledOverride)"
}

/**
 * Static runtime options for a [ServerInstanceRuntime] instance.
 */
data class ServerRuntimeOptions(
    val pollIntervalSeconds: Int = DEFAULT_POLL_INTERVAL_SECONDS,
    val requestTimeoutSeconds: Int = DEFAULT_REQUEST_TIMEOUT_SECONDS,
    val websocketEnabled: Boolean = true,
    val defaultClientIdentifier: String? = null,
    val staticConfig: StaticServerConfig? = null,
    val reservedSlugs: Set<String> = emptySet(),
) {
    companion object {
        const val DEFAULT_POLL_INTERVAL_SECONDS = 15
        const val DEFAULT_REQUEST_TIMEOUT_SECONDS = 15
    }
}

/**
 * Resources opened for a single active server connection, closed together by [ServerInstanceRuntime]
 * on reload, disconnect, or shutdown.
 */
class OpenedServerConnection(
    val adapter: MediaServerAdapter,
    val notificationSource: MediaServerNotificationSource? = null,
    val onClose: () -> Unit = {},
)

/**
 * Outcome of best-effort remote credential revocation when disconnecting a stored media server.
 */
data class CredentialRevocationResult(
    val revoked: Boolean,
    val notice: String? = null,
)

/**
 * Decrypts persisted encrypted server credentials without coupling `adapter/` to `auth/`.
 */
fun interface SecretDecryptor {
    fun decrypt(
        encrypted: String,
        recordId: String,
    ): Either<MiruError, String>
}

/**
 * Plugin contract implemented by each media server backend (e.g. Plex, Jellyfin) so
 * [ServerInstanceRuntime], [MediaServerRegistry], and management/status services remain
 * provider-agnostic.
 */
interface MediaServerProvider {
    /** Stable lowercase provider identifier (e.g. `"plex"`, `"jellyfin"`). */
    val serverType: String

    /** Human-readable provider display name (e.g. `"Plex"`, `"Jellyfin"`). */
    val displayName: String

    /**
     * Opens a live [MediaServerAdapter] and optional [MediaServerNotificationSource] bound to
     * [pipelineScope] for the given [config].
     */
    fun openConnection(
        config: ServerInstanceConnectionConfig,
        pipelineScope: CoroutineScope,
    ): OpenedServerConnection

    /**
     * Best-effort remote credential revocation invoked after local credentials are cleared on disconnect.
     * Implementations must never log or echo [plainSecret] in [CredentialRevocationResult.notice].
     */
    suspend fun revokeCredentials(
        record: MediaServerRecord,
        plainSecret: String?,
    ): CredentialRevocationResult = CredentialRevocationResult(revoked = false, notice = null)
}
