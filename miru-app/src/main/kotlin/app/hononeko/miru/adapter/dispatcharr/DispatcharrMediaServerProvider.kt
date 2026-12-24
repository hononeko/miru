package app.hononeko.miru.adapter.dispatcharr

import app.hononeko.miru.adapter.CredentialRevocationResult
import app.hononeko.miru.adapter.HistoryExportMode
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaServerCategory
import app.hononeko.miru.adapter.MediaServerProvider
import app.hononeko.miru.adapter.MediaServerProviderCatalog
import app.hononeko.miru.adapter.OpenedServerConnection
import app.hononeko.miru.adapter.ServerAuthMethod
import app.hononeko.miru.adapter.ServerInstanceConnectionConfig
import app.hononeko.miru.adapter.http.SharedMediaServerHttpEngine
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.persistence.model.MediaServerRecord
import arrow.core.Either
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.CoroutineScope
import org.slf4j.LoggerFactory

private val dispatcharrProviderLogger =
    LoggerFactory.getLogger("app.hononeko.miru.adapter.dispatcharr.DispatcharrMediaServerProvider")

/**
 * Feature-gated [MediaServerProvider] for Dispatcharr Live TV proxy servers (`ENABLE_LIVE_TV=true`),
 * supporting Personal API Key (`X-API-Key`) and Username/Password (JWT with automatic refresh).
 */
class DispatcharrMediaServerProvider(
    private val httpClientEngineFactory: (() -> HttpClientEngine)? = null,
    private val sharedHttpEngine: SharedMediaServerHttpEngine? = null,
) : MediaServerProvider {
    override val serverType: String = MediaServerProviderCatalog.DISPATCHARR
    override val displayName: String = DISPLAY_NAME
    override val category: MediaServerCategory = MediaServerCategory.LIVE_TV
    override val requiredFeature: MiruFeature = MiruFeature.LIVE_TV
    override val supportedAuthMethods: Set<ServerAuthMethod> =
        linkedSetOf(ServerAuthMethod.TOKEN, ServerAuthMethod.USERNAME_PASSWORD)
    override val capabilities: MediaServerCapabilities = CAPABILITIES
    override val sortOrder: Int = SORT_ORDER

    override fun openConnection(
        config: ServerInstanceConnectionConfig,
        pipelineScope: CoroutineScope,
    ): OpenedServerConnection {
        val restEngine = httpClientEngineFactory?.invoke() ?: sharedHttpEngine?.engine
        val restClient =
            createDispatcharrHttpClient(
                engine = restEngine,
                requestTimeoutMs = config.requestTimeoutSeconds * MILLIS_PER_SECOND,
                allowedOrigins = dispatcharrAllowedOrigins(config.baseUrl),
            )
        val adapter =
            DispatcharrMediaServerAdapter(
                baseUrl = config.baseUrl,
                credentials = config.credentials,
                httpClient = restClient,
            )
        return OpenedServerConnection(
            adapter = adapter,
            notificationSource = null,
            onClose = {
                Either.catch { restClient.close() }.onLeft { err ->
                    dispatcharrProviderLogger.debug("Failed to close Dispatcharr HTTP client: {}", err.message)
                }
            },
        )
    }

    override suspend fun revokeCredentials(
        record: MediaServerRecord,
        plainSecret: String?,
    ): CredentialRevocationResult =
        CredentialRevocationResult(
            revoked = false,
            notice =
                "Dispatcharr credentials were removed from Miru. Revoke the Personal API Key or rotate " +
                    "the Dispatcharr account password directly in Dispatcharr if needed.",
        )

    companion object {
        const val DISPLAY_NAME = "Dispatcharr"
        const val SORT_ORDER = 20
        private const val MILLIS_PER_SECOND = 1_000L

        val CAPABILITIES: MediaServerCapabilities =
            MediaServerCapabilities(
                supportsLibraries = false,
                supportsLibraryAccess = false,
                supportsUserRoster = false,
                supportsTermination = false,
                supportsRealtime = false,
                supportsDeepLinks = false,
                supportsMediaChildren = false,
                supportsMediaDetails = false,
                supportsPlaybackProgress = false,
                supportsUserIdentity = false,
                historyExportMode = HistoryExportMode.NONE,
                supportedMediaTypes = MediaServerCapabilities.LIVE_TV_MEDIA_TYPES,
            )
    }
}
