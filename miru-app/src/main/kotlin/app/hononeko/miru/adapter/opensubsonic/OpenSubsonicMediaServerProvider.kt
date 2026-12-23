package app.hononeko.miru.adapter.opensubsonic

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
 * (`ENABLE_MUSIC_SERVERS=true`).
 */
class OpenSubsonicMediaServerProvider(
    private val httpClientEngineFactory: (() -> HttpClientEngine)? = null,
    private val sharedHttpEngine: SharedMediaServerHttpEngine? = null,
) : MediaServerProvider {
    override val serverType: String = MediaServerProviderCatalog.OPENSUBSONIC
    override val displayName: String = DISPLAY_NAME
    override val category: MediaServerCategory = MediaServerCategory.MUSIC
    override val requiredFeature: MiruFeature = MiruFeature.MUSIC_SERVERS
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
        const val DISPLAY_NAME = "OpenSubsonic"
        const val SORT_ORDER = 11
        val CAPABILITIES: MediaServerCapabilities =
            MediaServerCapabilities(
                supportsLibraries = true,
                supportsLibraryAccess = true,
                supportsUserRoster = true,
                supportsTermination = false,
                supportsRealtime = false,
                supportsDeepLinks = false,
                supportsMediaChildren = true,
                supportsMediaDetails = true,
                supportsPlaybackProgress = false,
                supportsUserIdentity = true,
                historyExportMode = HistoryExportMode.NONE,
                supportedMediaTypes = MediaServerCapabilities.MUSIC_MEDIA_TYPES,
            )
        private const val MILLIS_PER_SECOND = 1_000L
    }
}
