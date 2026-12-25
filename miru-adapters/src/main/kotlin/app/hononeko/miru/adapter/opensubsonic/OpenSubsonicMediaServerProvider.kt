package app.hononeko.miru.adapter.opensubsonic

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
import app.hononeko.miru.adapter.subsonic.SubsonicAuthSigner
import app.hononeko.miru.adapter.subsonic.createSubsonicHttpClient
import app.hononeko.miru.adapter.subsonic.subsonicAllowedRestOrigins
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.persistence.model.MediaServerRecord
import arrow.core.Either
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.CoroutineScope
import org.slf4j.LoggerFactory

private val openSubsonicProviderLogger =
    LoggerFactory.getLogger("app.hononeko.miru.adapter.opensubsonic.OpenSubsonicMediaServerProvider")

/**
 * Feature-gated [MediaServerProvider] for generic OpenSubsonic / Subsonic 1.16.1 music servers
 * (`ENABLE_MUSIC=true`).
 */
class OpenSubsonicMediaServerProvider(
    private val httpClientEngineFactory: (() -> HttpClientEngine)? = null,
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
        val restEngine = httpClientEngineFactory?.invoke() ?: sharedHttpEngine?.engine
        val restClient =
            createSubsonicHttpClient(
                engine = restEngine,
                requestTimeoutMs = config.requestTimeoutSeconds * MILLIS_PER_SECOND,
                allowedOrigins = subsonicAllowedRestOrigins(config.baseUrl),
            )
        val adapter =
            OpenSubsonicMediaServerAdapter(
                baseUrl = config.baseUrl,
                credentials = config.credentials,
                httpClient = restClient,
                clientName = config.clientIdentifier ?: SubsonicAuthSigner.DEFAULT_CLIENT_NAME,
                stableMachineId = config.persistedMachineId,
            )
        return OpenedServerConnection(
            adapter = adapter,
            notificationSource = null,
            onClose = {
                Either.catch { restClient.close() }.onLeft { err ->
                    openSubsonicProviderLogger.debug("Failed to close OpenSubsonic HTTP client: {}", err.message)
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
                "OpenSubsonic credentials were removed from Miru. If you used an API key or dedicated user " +
                    "account, revoke or rotate it in your music server's admin panel.",
        )

    companion object {
        val DESCRIPTOR: MediaServerProviderDescriptor = MediaServerProviderCatalog.OPENSUBSONIC_DESCRIPTOR
        val DISPLAY_NAME: String = DESCRIPTOR.displayName
        val SORT_ORDER: Int = DESCRIPTOR.sortOrder
        val CAPABILITIES: MediaServerCapabilities = DESCRIPTOR.capabilities
        private const val MILLIS_PER_SECOND = 1_000L
    }
}
