package app.hononeko.miru.adapter.silo

import app.hononeko.miru.adapter.CredentialRevocationResult
import app.hononeko.miru.adapter.HistoryExportMode
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaServerExternalUrl
import app.hononeko.miru.adapter.MediaServerProvider
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.OpenedServerConnection
import app.hononeko.miru.adapter.ServerInstanceConnectionConfig
import app.hononeko.miru.adapter.http.SharedMediaServerHttpEngine
import app.hononeko.miru.adapter.http.webSocketAllowedOrigins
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
    override val serverType: String = SiloMediaServerAdapter.PROVIDER_NAME
    override val displayName: String = DISPLAY_NAME
    override val capabilities: MediaServerCapabilities = CAPABILITIES
    override val sortOrder: Int = SORT_ORDER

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
                        allowedOrigins =
                            siloAllowedRestOrigins(runtimeConfig.baseUrl) +
                                webSocketAllowedOrigins(runtimeConfig.baseUrl),
                    )
            } else {
                null
            }
        val listener =
            wsClient?.let {
                SiloNotificationListener(
                    connector = KtorSiloNotificationConnector(httpClient = it, config = runtimeConfig),
                    scope = pipelineScope,
                    secretToRedact = runtimeConfig.apiKey,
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
        const val DISPLAY_NAME = "Silo"
        const val SORT_ORDER = 2
        val CAPABILITIES: MediaServerCapabilities =
            MediaServerCapabilities.FULL.copy(
                supportsMediaChildren = false,
                historyExportMode = HistoryExportMode.PER_PLAY_LOG,
                supportedMediaTypes = MediaServerCapabilities.VOD_MEDIA_TYPES + MediaType.TRACK + MediaType.LIVE_TV,
            )
        private const val MILLIS_PER_SECOND = 1_000L
    }
}
