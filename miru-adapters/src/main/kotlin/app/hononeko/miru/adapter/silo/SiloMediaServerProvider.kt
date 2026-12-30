package app.hononeko.miru.adapter.silo

import app.hononeko.miru.adapter.CredentialRevocationResult
import app.hononeko.miru.adapter.LocalOwnerPolicy
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaServerCategory
import app.hononeko.miru.adapter.MediaServerExternalUrl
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

private val siloProviderLogger =
    LoggerFactory.getLogger("app.hononeko.miru.adapter.silo.SiloMediaServerProvider")

/**
 * [MediaServerProvider] implementation for Silo Media Server (`/api/v2`).
 */
class SiloMediaServerProvider(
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

    override fun buildMediaItemUrl(
        externalUrl: String,
        machineId: String,
        ratingKey: String,
    ): String = "$externalUrl/item/${MediaServerExternalUrl.encodeComponent(ratingKey)}"

    override fun openConnection(
        config: ServerInstanceConnectionConfig,
        pipelineScope: CoroutineScope,
    ): OpenedServerConnection {
        val runtimeConfig =
            SiloConfig(
                baseUrl = config.baseUrl,
                apiKey = config.secret,
                pollIntervalSeconds = config.pollIntervalSeconds,
                requestTimeoutSeconds = config.requestTimeoutSeconds,
                websocketEnabled = config.websocketEnabled,
                clientIdentifier = config.clientIdentifier,
            )
        val restEngine = httpClientEngineFactory?.invoke() ?: sharedHttpEngine?.engine
        val restClient =
            createSiloHttpClient(
                engine = restEngine,
                requestTimeoutMs = config.requestTimeoutSeconds * MILLIS_PER_SECOND,
                allowedOrigins = siloAllowedRestOrigins(runtimeConfig.baseUrl),
            )
        val wsClient =
            if (runtimeConfig.websocketEnabled) {
                wsClientFactory?.invoke()
                    ?: createSiloWebSocketClient(
                        engine = sharedHttpEngine?.engine,
                        allowedOrigins = webSocketAllowedOrigins(runtimeConfig.baseUrl),
                    )
            } else {
                null
            }
        val listener =
            wsClient?.let {
                val realtimeKeyManager =
                    SiloRealtimeKeyManager(
                        httpClient = restClient,
                        config = runtimeConfig,
                    )
                SiloNotificationListener(
                    connector =
                        KtorSiloNotificationConnector(
                            httpClient = it,
                            config = runtimeConfig,
                            ticketHttpClient = restClient,
                            realtimeKeyManager = realtimeKeyManager,
                        ),
                    scope = pipelineScope,
                    secretToRedact = runtimeConfig.apiKey,
                    realtimeKeyManager = realtimeKeyManager,
                )
            }
        val concreteAdapter =
            SiloMediaServerAdapter(
                config = runtimeConfig,
                httpClient = restClient,
                eventSource = listener?.events ?: emptyFlow(),
            )
        return OpenedServerConnection(
            adapter = concreteAdapter,
            notificationSource = listener,
            onClose = {
                concreteAdapter.close()
                Either.catch { wsClient?.close() }.onLeft { err ->
                    siloProviderLogger.debug("Failed to close Silo WebSocket client: {}", err.message)
                }
                Either.catch { restClient.close() }.onLeft { err ->
                    siloProviderLogger.debug("Failed to close Silo HTTP client: {}", err.message)
                }
            },
        )
    }

    // Silo scoped API keys cannot manage/delete API keys via /api/v2/admin/api-keys.
    override suspend fun revokeCredentials(
        record: MediaServerRecord,
        plainSecret: String?,
    ): CredentialRevocationResult =
        CredentialRevocationResult(
            revoked = false,
            notice =
                "Silo credentials were removed from Miru. To revoke the API key on Silo, " +
                    "delete it under Admin -> API Keys in your Silo dashboard.",
        )

    companion object {
        val DESCRIPTOR: MediaServerProviderDescriptor = MediaServerProviderCatalog.SILO_DESCRIPTOR
        val DISPLAY_NAME: String = DESCRIPTOR.displayName
        val SORT_ORDER: Int = DESCRIPTOR.sortOrder
        val CAPABILITIES: MediaServerCapabilities = DESCRIPTOR.capabilities
        private const val MILLIS_PER_SECOND = 1_000L
    }
}
