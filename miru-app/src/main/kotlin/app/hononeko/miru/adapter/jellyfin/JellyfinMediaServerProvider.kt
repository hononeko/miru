package app.hononeko.miru.adapter.jellyfin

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
import app.hononeko.miru.config.JellyfinConfig
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.MediaServerRecord
import arrow.core.Either
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.emptyFlow
import org.slf4j.LoggerFactory

private val jellyfinProviderLogger =
    LoggerFactory.getLogger("app.hononeko.miru.adapter.jellyfin.JellyfinMediaServerProvider")

/** Converts 1.x [JellyfinConfig] into provider-neutral [ServerRuntimeOptions]. */
fun JellyfinConfig.toRuntimeOptions(): ServerRuntimeOptions =
    ServerRuntimeOptions(
        pollIntervalSeconds = pollIntervalSeconds,
        requestTimeoutSeconds = requestTimeoutSeconds,
        websocketEnabled = websocketEnabled,
        defaultClientIdentifier = clientIdentifier,
        staticConfig =
            if (isConfigured) {
                StaticServerConfig(
                    baseUrl = baseUrl,
                    secret = apiKey,
                    clientIdentifier = clientIdentifier,
                )
            } else {
                null
            },
    )

/**
 * [MediaServerProvider] implementation for Jellyfin Media Server.
 */
class JellyfinMediaServerProvider(
    private val httpClientEngineFactory: (() -> HttpClientEngine)? = null,
    private val wsClientFactory: (() -> HttpClient)? = null,
    private val revokeApiKey: suspend (baseUrl: String, apiKey: String, deviceId: String) -> Either<MiruError, Unit> = {
        _,
        _,
        _,
        ->
        Either.Left(MiruError.UpstreamUnavailable(JellyfinMediaServerAdapter.PROVIDER_NAME, "Revocation client is not configured"))
    },
    private val defaultDeviceId: String = "miru",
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
    ): String {
        val base = "$externalUrl/web/#/details?id=${MediaServerExternalUrl.encodeComponent(ratingKey)}"
        val trimmedMachineId = machineId.trim()
        return if (trimmedMachineId.isNotEmpty()) {
            "$base&serverId=${MediaServerExternalUrl.encodeComponent(trimmedMachineId)}"
        } else {
            base
        }
    }

    override fun openConnection(
        config: ServerInstanceConnectionConfig,
        pipelineScope: CoroutineScope,
    ): OpenedServerConnection {
        val runtimeConfig =
            JellyfinConfig(
                baseUrl = config.baseUrl,
                apiKey = config.secret,
                pollIntervalSeconds = config.pollIntervalSeconds,
                requestTimeoutSeconds = config.requestTimeoutSeconds,
                websocketEnabled = config.websocketEnabled,
                clientIdentifier = config.clientIdentifier ?: defaultDeviceId,
            )
        val restEngine = httpClientEngineFactory?.invoke() ?: sharedHttpEngine?.engine
        val restClient =
            createJellyfinHttpClient(
                engine = restEngine,
                requestTimeoutMs = config.requestTimeoutSeconds * MILLIS_PER_SECOND,
                allowedOrigins = jellyfinAllowedRestOrigins(runtimeConfig.baseUrl),
            )
        val wsClient =
            if (runtimeConfig.websocketEnabled) {
                wsClientFactory?.invoke()
                    ?: createJellyfinWebSocketClient(
                        engine = sharedHttpEngine?.engine,
                        allowedOrigins = webSocketAllowedOrigins(runtimeConfig.baseUrl),
                    )
            } else {
                null
            }
        val listener =
            wsClient?.let {
                JellyfinNotificationListener(
                    connector = KtorJellyfinNotificationConnector(httpClient = it, config = runtimeConfig),
                    scope = pipelineScope,
                    secretToRedact = runtimeConfig.apiKey,
                )
            }
        val concreteAdapter =
            JellyfinMediaServerAdapter(
                config = runtimeConfig,
                httpClient = restClient,
                eventSource = listener?.events ?: emptyFlow(),
            )
        return OpenedServerConnection(
            adapter = concreteAdapter,
            notificationSource = listener,
            onClose = {
                Either.catch { wsClient?.close() }.onLeft { err ->
                    jellyfinProviderLogger.debug("Failed to close Jellyfin WebSocket client: {}", err.message)
                }
                Either.catch { restClient.close() }.onLeft { err ->
                    jellyfinProviderLogger.debug("Failed to close Jellyfin HTTP client: {}", err.message)
                }
            },
        )
    }

    override suspend fun revokeCredentials(
        record: MediaServerRecord,
        plainSecret: String?,
    ): CredentialRevocationResult {
        if (plainSecret.isNullOrBlank()) {
            return CredentialRevocationResult(
                revoked = false,
                notice =
                    "Stored credentials were cleared locally, but the API key could not be decrypted to revoke remotely. " +
                        "Delete the \"Miru\" key manually under Jellyfin Dashboard -> API Keys.",
            )
        }
        val deviceId = record.clientIdentifier?.takeIf { it.isNotBlank() } ?: defaultDeviceId
        return revokeApiKey(record.baseUrl, plainSecret, deviceId).fold(
            ifLeft = { err ->
                jellyfinProviderLogger.warn(
                    "Best-effort Jellyfin API key revocation failed for server '{}' ({}): {}",
                    record.name,
                    record.id,
                    redactJellyfinSecrets(err.message, plainSecret),
                )
                CredentialRevocationResult(
                    revoked = false,
                    notice =
                        "Disconnected locally, but could not revoke the API key on Jellyfin. " +
                            "Delete the \"Miru\" key manually under Jellyfin Dashboard -> API Keys.",
                )
            },
            ifRight = {
                CredentialRevocationResult(
                    revoked = true,
                    notice = "The Miru API key was revoked on Jellyfin.",
                )
            },
        )
    }

    companion object {
        val DESCRIPTOR: MediaServerProviderDescriptor = MediaServerProviderCatalog.JELLYFIN_DESCRIPTOR
        val DISPLAY_NAME: String = DESCRIPTOR.displayName
        val SORT_ORDER: Int = DESCRIPTOR.sortOrder
        val CAPABILITIES: MediaServerCapabilities = DESCRIPTOR.capabilities
        private const val MILLIS_PER_SECOND = 1_000L
    }
}
