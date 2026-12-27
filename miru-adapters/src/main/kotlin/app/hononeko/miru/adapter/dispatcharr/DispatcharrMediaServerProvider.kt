package app.hononeko.miru.adapter.dispatcharr

import app.hononeko.miru.adapter.CredentialRevocationResult
import app.hononeko.miru.adapter.LocalOwnerPolicy
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaServerCategory
import app.hononeko.miru.adapter.MediaServerProvider
import app.hononeko.miru.adapter.MediaServerProviderCatalog
import app.hononeko.miru.adapter.MediaServerProviderDescriptor
import app.hononeko.miru.adapter.OpenedServerConnection
import app.hononeko.miru.adapter.ServerAuthMethod
import app.hononeko.miru.adapter.ServerInstanceConnectionConfig
import app.hononeko.miru.adapter.http.SharedMediaServerHttpEngine
import app.hononeko.miru.adapter.http.webSocketAllowedOrigins
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.persistence.model.MediaServerRecord
import arrow.core.Either
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.emptyFlow
import org.slf4j.LoggerFactory

private val dispatcharrProviderLogger =
    LoggerFactory.getLogger("app.hononeko.miru.adapter.dispatcharr.DispatcharrMediaServerProvider")

/**
 * Feature-gated [MediaServerProvider] for Dispatcharr Live TV / VOD proxy servers
 * (`ENABLE_LIVE_TV=true`), supporting Personal API Key (`X-API-Key`, periodic polling) and
 * Username/Password (JWT with automatic refresh + real-time `/ws/` WebSocket updates).
 */
class DispatcharrMediaServerProvider(
    private val httpClientEngineFactory: (() -> HttpClientEngine)? = null,
    private val wsClientFactory: (() -> HttpClient)? = null,
    private val sharedHttpEngine: SharedMediaServerHttpEngine? = null,
) : MediaServerProvider {
    override val serverType: String = DESCRIPTOR.serverType
    override val displayName: String = DESCRIPTOR.displayName
    override val category: MediaServerCategory = DESCRIPTOR.category
    override val requiredFeature: MiruFeature? = DESCRIPTOR.requiredFeature
    override val supportedAuthMethods: Set<ServerAuthMethod> = DESCRIPTOR.supportedAuthMethods
    override val capabilities: MediaServerCapabilities = DESCRIPTOR.capabilities
    override val sortOrder: Int = DESCRIPTOR.sortOrder
    override val supportsTautulliCompat: Boolean = DESCRIPTOR.supportsTautulliCompat
    override val localOwnerPolicy: LocalOwnerPolicy? = DESCRIPTOR.localOwnerPolicy

    override fun openConnection(
        config: ServerInstanceConnectionConfig,
        pipelineScope: CoroutineScope,
    ): OpenedServerConnection {
        val allowedOrigins = dispatcharrAllowedOrigins(config.baseUrl)
        val restEngine = httpClientEngineFactory?.invoke() ?: sharedHttpEngine?.engine
        val restClient =
            createDispatcharrHttpClient(
                engine = restEngine,
                requestTimeoutMs = config.requestTimeoutSeconds * MILLIS_PER_SECOND,
                allowedOrigins = allowedOrigins,
            )
        val authSession =
            DispatcharrAuthSession(
                baseUrl = config.baseUrl,
                credentials = config.credentials,
                httpClient = restClient,
            )
        val wsClient =
            if (authSession.isJwtAuth && config.websocketEnabled) {
                wsClientFactory?.invoke()
                    ?: createDispatcharrWebSocketClient(
                        engine = sharedHttpEngine?.engine,
                        allowedOrigins = webSocketAllowedOrigins(config.baseUrl),
                    )
            } else {
                null
            }
        val listener =
            wsClient?.let {
                DispatcharrNotificationListener(
                    connector = KtorDispatcharrNotificationConnector(httpClient = it, authSession = authSession),
                    scope = pipelineScope,
                    sanitizer = authSession::sanitize,
                )
            }
        val adapter =
            DispatcharrMediaServerAdapter(
                authSession = authSession,
                stableMachineId = config.persistedMachineId,
                eventSource = listener?.events ?: emptyFlow(),
            )
        return OpenedServerConnection(
            adapter = adapter,
            notificationSource = listener,
            onClose = {
                Either.catch { wsClient?.close() }.onLeft { err ->
                    dispatcharrProviderLogger.debug("Failed to close Dispatcharr WebSocket client: {}", err.message)
                }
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
        val DESCRIPTOR: MediaServerProviderDescriptor = MediaServerProviderCatalog.DISPATCHARR_DESCRIPTOR
        val DISPLAY_NAME: String = DESCRIPTOR.displayName
        val SORT_ORDER: Int = DESCRIPTOR.sortOrder
        val CAPABILITIES: MediaServerCapabilities = DESCRIPTOR.capabilities
        private const val MILLIS_PER_SECOND = 1_000L
    }
}
