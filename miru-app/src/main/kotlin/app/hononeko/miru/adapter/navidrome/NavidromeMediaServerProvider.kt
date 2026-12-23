package app.hononeko.miru.adapter.navidrome

import app.hononeko.miru.adapter.CredentialRevocationResult
import app.hononeko.miru.adapter.HistoryExportMode
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaServerCategory
import app.hononeko.miru.adapter.MediaServerExternalUrl
import app.hononeko.miru.adapter.MediaServerProvider
import app.hononeko.miru.adapter.MediaServerProviderCatalog
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.OpenedServerConnection
import app.hononeko.miru.adapter.ServerAuthMethod
import app.hononeko.miru.adapter.ServerInstanceConnectionConfig
import app.hononeko.miru.adapter.http.SharedMediaServerHttpEngine
import app.hononeko.miru.adapter.subsonic.SubsonicAuthSigner
import app.hononeko.miru.adapter.subsonic.SubsonicHttpClient
import app.hononeko.miru.adapter.subsonic.SubsonicMapper
import app.hononeko.miru.adapter.subsonic.SubsonicOperations
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.persistence.model.MediaServerRecord
import arrow.core.Either
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.emptyFlow
import org.slf4j.LoggerFactory

private val navidromeProviderLogger =
    LoggerFactory.getLogger("app.hononeko.miru.adapter.navidrome.NavidromeMediaServerProvider")

/**
 * Feature-gated [MediaServerProvider] for dedicated Navidrome music servers
 * (`ENABLE_MUSIC_SERVERS=true`), supporting native REST API + `/api/events` SSE in
 * [ServerAuthMethod.USERNAME_PASSWORD] mode and OpenSubsonic API key polling in
 * [ServerAuthMethod.TOKEN] mode.
 */
class NavidromeMediaServerProvider(
    private val httpClientEngineFactory: (() -> HttpClientEngine)? = null,
    private val sseClientFactory: (() -> HttpClient)? = null,
    private val sharedHttpEngine: SharedMediaServerHttpEngine? = null,
) : MediaServerProvider {
    override val serverType: String = MediaServerProviderCatalog.NAVIDROME
    override val displayName: String = DISPLAY_NAME
    override val category: MediaServerCategory = MediaServerCategory.MUSIC
    override val requiredFeature: MiruFeature = MiruFeature.MUSIC_SERVERS
    override val supportedAuthMethods: Set<ServerAuthMethod> =
        linkedSetOf(ServerAuthMethod.USERNAME_PASSWORD, ServerAuthMethod.TOKEN)
    override val capabilities: MediaServerCapabilities = CAPABILITIES
    override val sortOrder: Int = SORT_ORDER

    override fun buildMediaItemUrl(
        externalUrl: String,
        machineId: String,
        ratingKey: String,
    ): String? {
        val parsed = SubsonicMapper.parseKey(ratingKey) ?: return null
        val encodedId = MediaServerExternalUrl.encodeComponent(parsed.second)
        return when (parsed.first) {
            MediaType.ALBUM -> "$externalUrl/app/#/album/$encodedId/show"
            MediaType.ARTIST -> "$externalUrl/app/#/artist/$encodedId/show"
            else -> null
        }
    }

    override fun openConnection(
        config: ServerInstanceConnectionConfig,
        pipelineScope: CoroutineScope,
    ): OpenedServerConnection {
        val allowedOrigins = navidromeAllowedRestOrigins(config.baseUrl)
        val restEngine = httpClientEngineFactory?.invoke() ?: sharedHttpEngine?.engine
        val restClient =
            createNavidromeHttpClient(
                engine = restEngine,
                requestTimeoutMs = config.requestTimeoutSeconds * MILLIS_PER_SECOND,
                allowedOrigins = allowedOrigins,
            )
        val clientName = config.clientIdentifier ?: SubsonicAuthSigner.DEFAULT_CLIENT_NAME
        val authSession =
            NavidromeAuthSession(
                baseUrl = config.baseUrl,
                credentials = config.credentials,
                httpClient = restClient,
                clientName = clientName,
            )
        val sseClient =
            if (authSession.isNativeEnabled && config.websocketEnabled) {
                sseClientFactory?.invoke()
                    ?: createNavidromeSseClient(
                        engine = httpClientEngineFactory?.invoke() ?: sharedHttpEngine?.engine,
                        allowedOrigins = allowedOrigins,
                    )
            } else {
                null
            }
        val subsonicClient =
            SubsonicHttpClient(
                providerName = MediaServerProviderCatalog.NAVIDROME,
                baseUrl = authSession.normalizedBaseUrl,
                credentials = config.credentials,
                httpClient = restClient,
                clientName = clientName,
                authParamsOverride = { authSession.subsonicAuthParams() },
            )
        val subsonicOps =
            SubsonicOperations(
                client = subsonicClient,
                defaultDisplayName = DISPLAY_NAME,
                authenticatedUsername = config.credentials.usernameOrNull(),
                defaultCoverArtIdResolver = NavidromeMediaServerAdapter::defaultNavidromeCoverArtId,
            )
        val listener =
            sseClient?.let {
                NavidromeNotificationListener(
                    connector = KtorNavidromeSseConnector(httpClient = it, authSession = authSession),
                    scope = pipelineScope,
                    sanitizer = authSession::sanitize,
                    defaultSectionIdProvider = { subsonicOps.defaultSingleSectionKey },
                )
            }
        val adapter =
            NavidromeMediaServerAdapter(
                authSession = authSession,
                subsonicOps = subsonicOps,
                eventSource = listener?.events ?: emptyFlow(),
            )
        return OpenedServerConnection(
            adapter = adapter,
            notificationSource = listener,
            onClose = {
                Either.catch { sseClient?.close() }.onLeft { err ->
                    navidromeProviderLogger.debug("Failed to close Navidrome SSE client: {}", err.message)
                }
                Either.catch { restClient.close() }.onLeft { err ->
                    navidromeProviderLogger.debug("Failed to close Navidrome HTTP client: {}", err.message)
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
                "Navidrome credentials were removed from Miru. To revoke access on Navidrome, " +
                    "rotate the user's password or delete the API key in Navidrome settings.",
        )

    companion object {
        const val DISPLAY_NAME = "Navidrome"
        const val SORT_ORDER = 10
        val CAPABILITIES: MediaServerCapabilities =
            MediaServerCapabilities(
                supportsLibraries = true,
                supportsLibraryAccess = true,
                supportsUserRoster = true,
                supportsTermination = false,
                supportsRealtime = true,
                supportsDeepLinks = true,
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
