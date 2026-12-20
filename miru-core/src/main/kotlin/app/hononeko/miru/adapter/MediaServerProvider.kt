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
 * Granularity of native historical watch-history export exposed by a [MediaServerAdapter].
 *
 * - [NONE]: provider does not support native watch-history export.
 * - [PER_PLAY_LOG]: provider exposes a timestamped log of individual plays (e.g., Plex, Silo).
 * - [LAST_PLAYED_ONLY]: provider exposes only the single most-recent play date per item (e.g., stock Jellyfin).
 */
enum class HistoryExportMode {
    NONE,
    PER_PLAY_LOG,
    LAST_PLAYED_ONLY,
}

/**
 * Declares which optional features and media types a [MediaServerProvider] supports so runtime
 * orchestration, sync workers, guardrails, access checks, and the frontend UI can adapt cleanly
 * without provider-specific switches or noisy errors for unsupported operations.
 */
data class MediaServerCapabilities(
    val supportsLibraries: Boolean = true,
    val supportsLibraryAccess: Boolean = true,
    val supportsUserRoster: Boolean = true,
    val supportsTermination: Boolean = true,
    val supportsRealtime: Boolean = true,
    val supportsDeepLinks: Boolean = true,
    val supportsMediaChildren: Boolean = true,
    val historyExportMode: HistoryExportMode = HistoryExportMode.NONE,
    val supportedMediaTypes: Set<MediaType> = FULL_MEDIA_TYPES,
) {
    companion object {
        val FULL_MEDIA_TYPES: Set<MediaType> =
            setOf(
                MediaType.MOVIE,
                MediaType.EPISODE,
                MediaType.SEASON,
                MediaType.SHOW,
                MediaType.ARTIST,
                MediaType.ALBUM,
                MediaType.TRACK,
                MediaType.CLIP,
                MediaType.LIVE_TV,
            )

        val VOD_MEDIA_TYPES: Set<MediaType> =
            setOf(
                MediaType.MOVIE,
                MediaType.EPISODE,
                MediaType.SEASON,
                MediaType.SHOW,
                MediaType.CLIP,
            )

        /** Default full-featured capability set for VOD servers and test stubs. */
        val FULL: MediaServerCapabilities = MediaServerCapabilities()
    }
}

/**
 * Canonical catalog of built-in media server provider types.
 *
 * Used as the single shared default for configuration parsing before provider instances are wired;
 * at runtime [app.hononeko.miru.adapter.runtime.MediaServerRegistry] derives supported types and
 * ordering directly from its registered [MediaServerProvider] instances.
 */
object MediaServerProviderCatalog {
    const val PLEX = "plex"
    const val JELLYFIN = "jellyfin"
    const val SILO = "silo"

    val BUILT_IN_SERVER_TYPES: Set<String> = linkedSetOf(PLEX, JELLYFIN, SILO)
}

/**
 * Plugin contract implemented by each media server backend (e.g. Plex, Jellyfin, Silo) so
 * [ServerInstanceRuntime], [MediaServerRegistry], and management/status services remain
 * provider-agnostic.
 */
interface MediaServerProvider {
    /** Stable lowercase provider identifier (e.g. `"plex"`, `"jellyfin"`, `"silo"`). */
    val serverType: String

    /** Human-readable provider display name (e.g. `"Plex"`, `"Jellyfin"`, `"Silo"`). */
    val displayName: String

    /**
     * Declared capabilities for this media server backend. Specialized providers (e.g. Live TV or
     * music-only servers) override this to disable unsupported features and narrow media types.
     */
    val capabilities: MediaServerCapabilities
        get() = MediaServerCapabilities.FULL

    /**
     * Deterministic display order priority used by [app.hononeko.miru.adapter.runtime.MediaServerRegistry].
     * Lower values appear first.
     */
    val sortOrder: Int
        get() = DEFAULT_SORT_ORDER

    /**
     * Builds a browser-reachable deep-link URL to open a media item directly in this provider's
     * web UI, given a validated normalized [externalUrl] (without trailing slash), optional
     * [machineId], and trimmed non-blank [ratingKey]. Returns `null` when deep links are
     * unsupported or required server identity fields are missing.
     */
    fun buildMediaItemUrl(
        externalUrl: String,
        machineId: String,
        ratingKey: String,
    ): String? = null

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

    companion object {
        const val DEFAULT_SORT_ORDER = 100
    }
}
