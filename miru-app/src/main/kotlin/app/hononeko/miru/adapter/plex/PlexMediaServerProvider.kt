package app.hononeko.miru.adapter.plex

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
import app.hononeko.miru.adapter.ServerRuntimeOptions
import app.hononeko.miru.adapter.http.SharedMediaServerHttpEngine
import app.hononeko.miru.adapter.StaticServerConfig
import app.hononeko.miru.adapter.http.webSocketAllowedOrigins
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.config.PlexConfig
import app.hononeko.miru.persistence.model.MediaServerRecord
import arrow.core.Either
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.emptyFlow
import org.slf4j.LoggerFactory
import java.net.URI

private val plexProviderLogger = LoggerFactory.getLogger("app.hononeko.miru.adapter.plex.PlexMediaServerProvider")

/** Converts 1.x [PlexConfig] into provider-neutral [ServerRuntimeOptions]. */
fun PlexConfig.toRuntimeOptions(): ServerRuntimeOptions =
    ServerRuntimeOptions(
        pollIntervalSeconds = pollIntervalSeconds,
        requestTimeoutSeconds = requestTimeoutSeconds,
        websocketEnabled = websocketEnabled,
        defaultClientIdentifier = clientIdentifier,
        staticConfig =
            if (isStaticConfigured) {
                StaticServerConfig(
                    baseUrl = baseUrl,
                    secret = token,
                    clientIdentifier = clientIdentifier,
                )
            } else {
                null
            },
    )

/**
 * [MediaServerProvider] implementation for Plex Media Server.
 */
class PlexMediaServerProvider(
    private val httpClientEngineFactory: (() -> HttpClientEngine)? = null,
    private val wsClientFactory: (() -> HttpClient)? = null,
    private val plexTvBaseUrl: String? = PlexConfig.DEFAULT_PLEX_TV_BASE_URL,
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
    ): String? {
        val trimmedMachineId = machineId.trim()
        if (trimmedMachineId.isEmpty()) return null
        val host = runCatching { URI(externalUrl).host }.getOrNull()
        val encodedMachineId = MediaServerExternalUrl.encodeComponent(trimmedMachineId)
        val encodedRatingKey = MediaServerExternalUrl.encodeComponent(ratingKey)
        val detailsSuffix = "server/$encodedMachineId/details?key=%2Flibrary%2Fmetadata%2F$encodedRatingKey"
        return if (host.equals("app.plex.tv", ignoreCase = true)) {
            "https://app.plex.tv/desktop/#!/$detailsSuffix"
        } else {
            "$externalUrl/web/index.html#!/$detailsSuffix"
        }
    }

    override fun openConnection(
        config: ServerInstanceConnectionConfig,
        pipelineScope: CoroutineScope,
    ): OpenedServerConnection {
        val runtimePlexConfig =
            PlexConfig(
                baseUrl = config.baseUrl,
                token = config.secret,
                pollIntervalSeconds = config.pollIntervalSeconds,
                requestTimeoutSeconds = config.requestTimeoutSeconds,
                websocketEnabled = config.websocketEnabled,
                clientIdentifier = config.clientIdentifier,
                plexTvBaseUrl = plexTvBaseUrl ?: PlexConfig.DEFAULT_PLEX_TV_BASE_URL,
            )
        val restEngine = httpClientEngineFactory?.invoke() ?: sharedHttpEngine?.engine
        val restClient =
            createPlexHttpClient(
                engine = restEngine,
                requestTimeoutMs = config.requestTimeoutSeconds * MILLIS_PER_SECOND,
                allowedOrigins = plexAllowedRestOrigins(runtimePlexConfig.baseUrl, plexTvBaseUrl),
            )
        val wsClient =
            if (runtimePlexConfig.websocketEnabled) {
                wsClientFactory?.invoke()
                    ?: createPlexWebSocketClient(
                        engine = sharedHttpEngine?.engine,
                        allowedOrigins = webSocketAllowedOrigins(runtimePlexConfig.baseUrl),
                    )
            } else {
                null
            }
        val listener =
            wsClient?.let {
                PlexNotificationListener(
                    connector = KtorPlexNotificationConnector(httpClient = it, config = runtimePlexConfig),
                    scope = pipelineScope,
                    secretToRedact = config.secret,
                )
            }
        val concreteAdapter =
            PlexMediaServerAdapter(
                config = runtimePlexConfig,
                httpClient = restClient,
                plexTvBaseUrl = plexTvBaseUrl,
                eventSource = listener?.events ?: emptyFlow(),
            )
        return OpenedServerConnection(
            adapter = concreteAdapter,
            notificationSource = listener,
            onClose = {
                Either.catch { wsClient?.close() }.onLeft { err ->
                    plexProviderLogger.debug("Failed to close Plex WebSocket client: {}", err.message)
                }
                Either.catch { restClient.close() }.onLeft { err ->
                    plexProviderLogger.debug("Failed to close Plex HTTP client: {}", err.message)
                }
            },
        )
    }

    // Plex's official documentation (developer.plex.tv) does not expose a single-token revocation endpoint.
    override suspend fun revokeCredentials(
        record: MediaServerRecord,
        plainSecret: String?,
    ): CredentialRevocationResult =
        CredentialRevocationResult(
            revoked = false,
            notice =
                "Plex credentials were removed from Miru. To revoke Miru's access on your Plex account, " +
                    "remove Miru under Settings -> Authorized Devices at https://app.plex.tv.",
        )

    companion object {
        val DESCRIPTOR: MediaServerProviderDescriptor = MediaServerProviderCatalog.PLEX_DESCRIPTOR
        const val PROVIDER_NAME = MediaServerProviderCatalog.PLEX
        val DISPLAY_NAME: String = DESCRIPTOR.displayName
        val SORT_ORDER: Int = DESCRIPTOR.sortOrder
        val CAPABILITIES: MediaServerCapabilities = DESCRIPTOR.capabilities
        private const val MILLIS_PER_SECOND = 1_000L
    }
}
