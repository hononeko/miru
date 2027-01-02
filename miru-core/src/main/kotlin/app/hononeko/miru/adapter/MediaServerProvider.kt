package app.hononeko.miru.adapter

import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.MediaServerRecord
import arrow.core.Either
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale

/** High-level media server category used for onboarding grouping and feature-flag gating. */
enum class MediaServerCategory {
    VIDEO,
    MUSIC,
    LIVE_TV,
}

/** Authentication mechanism supported by a [MediaServerProvider]. */
enum class ServerAuthMethod {
    TOKEN,
    USERNAME_PASSWORD,
}

/**
 * Typed credentials passed to a [MediaServerProvider] connection. Secret values are always
 * redacted in [toString].
 */
sealed interface ServerCredentials {
    val authMethod: ServerAuthMethod

    data class Token(
        val token: String,
    ) : ServerCredentials {
        override val authMethod: ServerAuthMethod = ServerAuthMethod.TOKEN

        override fun toString(): String = "ServerCredentials.Token(token=***)"
    }

    data class UsernamePassword(
        val username: String,
        val password: String,
    ) : ServerCredentials {
        override val authMethod: ServerAuthMethod = ServerAuthMethod.USERNAME_PASSWORD

        override fun toString(): String = "ServerCredentials.UsernamePassword(username=$username, password=***)"
    }

    /** Raw secret component (token or password); persisted via [ServerCredentialsCodec] inside `media_servers.encrypted_token`. */
    fun secretValue(): String =
        when (this) {
            is Token -> token
            is UsernamePassword -> password
        }

    fun usernameOrNull(): String? =
        when (this) {
            is Token -> null
            is UsernamePassword -> username
        }
}

/**
 * Provider-neutral contract for a real-time notification listener (e.g. WebSocket or SSE) attached
 * to a media server connection.
 */
interface MediaServerNotificationSource {
    val events: SharedFlow<MediaServerEvent>
    val reconnected: Flow<Unit>
    val connectionState: StateFlow<ConnectionState>

    /** True when the realtime transport is authenticated via a runtime-managed companion credential. */
    val usesManagedCompanionCredential: Boolean
        get() = false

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
    val credentials: ServerCredentials,
    val pollIntervalSeconds: Int,
    val websocketEnabled: Boolean,
    val clientIdentifier: String? = null,
    val requestTimeoutSeconds: Int = ServerRuntimeOptions.DEFAULT_REQUEST_TIMEOUT_SECONDS,
    val persistedMachineId: String? = null,
) {
    /** Raw secret value derived from [credentials] for legacy token-only adapters. */
    val secret: String
        get() = credentials.secretValue()

    constructor(
        baseUrl: String,
        secret: String,
        pollIntervalSeconds: Int,
        websocketEnabled: Boolean,
        clientIdentifier: String? = null,
        requestTimeoutSeconds: Int = ServerRuntimeOptions.DEFAULT_REQUEST_TIMEOUT_SECONDS,
        persistedMachineId: String? = null,
    ) : this(
        baseUrl = baseUrl,
        credentials = ServerCredentials.Token(secret),
        pollIntervalSeconds = pollIntervalSeconds,
        websocketEnabled = websocketEnabled,
        clientIdentifier = clientIdentifier,
        requestTimeoutSeconds = requestTimeoutSeconds,
        persistedMachineId = persistedMachineId,
    )

    override fun toString(): String =
        "ServerInstanceConnectionConfig(baseUrl=$baseUrl, secret=***, credentials=$credentials, " +
            "pollIntervalSeconds=$pollIntervalSeconds, requestTimeoutSeconds=$requestTimeoutSeconds, " +
            "websocketEnabled=$websocketEnabled, clientIdentifier=$clientIdentifier, " +
            "persistedMachineId=$persistedMachineId)"
}

/**
 * Declarative environment-configured server credentials (`MEDIA_SERVER_<KEY>_*`).
 */
data class StaticServerConfig(
    val baseUrl: String,
    val credentials: ServerCredentials,
    val clientIdentifier: String? = null,
    val envKey: String? = null,
    val name: String? = null,
    val slug: String? = null,
    val externalUrl: String? = null,
    val pollIntervalOverrideSeconds: Int? = null,
    val requestTimeoutOverrideSeconds: Int? = null,
    val websocketEnabledOverride: Boolean? = null,
    val allowSelfLinking: Boolean = false,
) {
    /** Raw secret value derived from [credentials] for legacy token-only callers. */
    val secret: String
        get() = credentials.secretValue()

    constructor(
        baseUrl: String,
        secret: String,
        clientIdentifier: String? = null,
        envKey: String? = null,
        name: String? = null,
        slug: String? = null,
        externalUrl: String? = null,
        pollIntervalOverrideSeconds: Int? = null,
        requestTimeoutOverrideSeconds: Int? = null,
        websocketEnabledOverride: Boolean? = null,
        allowSelfLinking: Boolean = false,
    ) : this(
        baseUrl = baseUrl,
        credentials = ServerCredentials.Token(secret),
        clientIdentifier = clientIdentifier,
        envKey = envKey,
        name = name,
        slug = slug,
        externalUrl = externalUrl,
        pollIntervalOverrideSeconds = pollIntervalOverrideSeconds,
        requestTimeoutOverrideSeconds = requestTimeoutOverrideSeconds,
        websocketEnabledOverride = websocketEnabledOverride,
        allowSelfLinking = allowSelfLinking,
    )

    override fun toString(): String =
        "StaticServerConfig(envKey=$envKey, baseUrl=$baseUrl, secret=***, credentials=$credentials, " +
            "name=$name, slug=$slug, externalUrl=$externalUrl, clientIdentifier=$clientIdentifier, " +
            "pollIntervalOverrideSeconds=$pollIntervalOverrideSeconds, " +
            "requestTimeoutOverrideSeconds=$requestTimeoutOverrideSeconds, " +
            "websocketEnabledOverride=$websocketEnabledOverride, allowSelfLinking=$allowSelfLinking)"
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
 *
 * Note: [supportsMediaRequests] and [supportsReportedIssues] default to `false` (including on
 * [FULL]) because only servers exposing native request/issue APIs (such as Silo) implement the
 * [MediaRequestsCapability] / [MediaIssuesCapability] facets.
 */
data class MediaServerCapabilities(
    val supportsLibraries: Boolean = true,
    val supportsLibraryAccess: Boolean = true,
    val supportsUserRoster: Boolean = true,
    val supportsTermination: Boolean = true,
    val supportsRealtime: Boolean = true,
    val supportsDeepLinks: Boolean = true,
    val supportsMediaChildren: Boolean = true,
    val supportsMediaDetails: Boolean = true,
    val supportsPlaybackProgress: Boolean = true,
    val supportsUserIdentity: Boolean = true,
    val serverSideImageScaling: Boolean = true,
    /** Whether [LibraryCatalogCapability.fetchLibraryCount] is cheap (metadata-only) rather than a full catalog walk. */
    val hasFastSectionCounts: Boolean = true,
    val historyExportMode: HistoryExportMode = HistoryExportMode.NONE,
    val supportedMediaTypes: Set<MediaType> = FULL_MEDIA_TYPES,
    val supportsMediaRequests: Boolean = false,
    val supportsReportedIssues: Boolean = false,
) {
    /**
     * Derives facet-backed capability booleans directly from the optional capability facets
     * exposed by [adapter], ensuring [MediaServerAdapter.capabilities] never drifts from the
     * adapter's live facets.
     */
    fun derivedFromFacets(adapter: MediaServerAdapter): MediaServerCapabilities {
        val hasLibraries = adapter.libraryCatalog != null
        val hasUsers = adapter.userRoster != null
        val hasTermination = adapter.sessionControl != null
        val hasMediaDetails = adapter.mediaDetails != null
        val hasImageScaling = adapter.imageScaling != null
        val hasRealtime = adapter.realtimeEvents != null
        val hasHistoryExport = adapter.historyExport != null
        val hasMediaRequests = adapter.mediaRequests != null
        val hasReportedIssues = adapter.mediaIssues != null
        return copy(
            supportsLibraries = hasLibraries,
            supportsLibraryAccess = supportsLibraryAccess && hasLibraries,
            supportsUserRoster = hasUsers,
            supportsTermination = hasTermination,
            supportsRealtime = hasRealtime,
            supportsMediaChildren = supportsMediaChildren && hasMediaDetails,
            supportsMediaDetails = hasMediaDetails,
            serverSideImageScaling = hasImageScaling,
            historyExportMode = if (hasHistoryExport) historyExportMode else HistoryExportMode.NONE,
            supportsMediaRequests = hasMediaRequests,
            supportsReportedIssues = hasReportedIssues,
        )
    }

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

        val MUSIC_MEDIA_TYPES: Set<MediaType> =
            setOf(
                MediaType.ARTIST,
                MediaType.ALBUM,
                MediaType.TRACK,
            )

        val LIVE_TV_MEDIA_TYPES: Set<MediaType> =
            setOf(
                MediaType.LIVE_TV,
            )

        /** Default full-featured capability set for VOD servers and test stubs. */
        val FULL: MediaServerCapabilities = MediaServerCapabilities()
    }
}

/**
 * Canonical catalog of built-in and feature-gated media server provider types.
 *
 * Used as the single shared reference for configuration parsing and feature-flag gating before
 * provider instances are wired; at runtime [app.hononeko.miru.adapter.runtime.MediaServerRegistry]
 * derives active types and ordering directly from its registered [MediaServerProvider] instances.
 */
object MediaServerProviderCatalog {
    const val PLEX = "plex"
    const val JELLYFIN = "jellyfin"
    const val SILO = "silo"
    const val NAVIDROME = "navidrome"
    const val OPENSUBSONIC = "opensubsonic"
    const val DISPATCHARR = "dispatcharr"

    private const val PLEX_TRANSCODE_PATH = "/photo/:/transcode"
    private val JELLYFIN_IMAGE_PATH_REGEX =
        Regex("^/(?:Items|Users)/[A-Za-z0-9_-]+/Images/[A-Za-z0-9_-]+(?:/[0-9]+)?$")
    private val SILO_SIGNED_PROFILE_AVATAR_PATH_REGEX =
        Regex("""^/api/v2/profile-avatars/[A-Za-z0-9._-]+\?(?:exp=\d+&sig=[A-Za-z0-9._~-]+|sig=[A-Za-z0-9._~-]+&exp=\d+)$""")
    private val DISPATCHARR_LOGO_PATH_REGEX = Regex("""^/api/channels/logos/\d+/cache/?$""")

    val PLEX_DESCRIPTOR: MediaServerProviderDescriptor =
        MediaServerProviderDescriptor(
            serverType = PLEX,
            displayName = "Plex",
            category = MediaServerCategory.VIDEO,
            requiredFeature = null,
            sortOrder = 0,
            supportedAuthMethods = linkedSetOf(ServerAuthMethod.TOKEN),
            capabilities = MediaServerCapabilities.FULL.copy(historyExportMode = HistoryExportMode.PER_PLAY_LOG),
            supportsTautulliCompat = true,
            supportsSelfLinking = true,
            localOwnerPolicy =
                LocalOwnerPolicy(
                    placeholderExternalId = "1",
                    ignoredCandidateExternalIds = setOf("0", "1"),
                ),
            relativeAvatarExactPaths = setOf(PLEX_TRANSCODE_PATH),
            relativeAvatarPathPrefixes =
                listOf(
                    "$PLEX_TRANSCODE_PATH/",
                    "/library/metadata/",
                    "/library/sections/",
                    "/:/resources/",
                    "/users/",
                ),
            fidelityNoticeProvider = {
                "Imports dated plays from Plex history; codecs and transcode causes are not recorded by Plex."
            },
            orderingHintsProvider = { context ->
                buildList {
                    add(
                        "If you already use Tautulli or Tracearr for this Plex server, import their history first to preserve " +
                            "full codec and transcode telemetry.",
                    )
                    context.defaultMultiServerHintOrNull()?.let(::add)
                }
            },
        )

    val JELLYFIN_DESCRIPTOR: MediaServerProviderDescriptor =
        MediaServerProviderDescriptor(
            serverType = JELLYFIN,
            displayName = "Jellyfin",
            category = MediaServerCategory.VIDEO,
            requiredFeature = null,
            sortOrder = 1,
            supportedAuthMethods = linkedSetOf(ServerAuthMethod.TOKEN),
            capabilities = MediaServerCapabilities.FULL.copy(historyExportMode = HistoryExportMode.LAST_PLAYED_ONLY),
            supportsSelfLinking = true,
            relativeAvatarPathPatterns = listOf(JELLYFIN_IMAGE_PATH_REGEX),
            historyUserIdNormalizer = MediaServerProviderDescriptor::compactLowercaseUuid,
            fidelityNoticeProvider = {
                "Stock Jellyfin only keeps each item's most recent play date. Earlier rewatches and items marked " +
                    "watched without a date are skipped."
            },
        )

    val SILO_DESCRIPTOR: MediaServerProviderDescriptor =
        MediaServerProviderDescriptor(
            serverType = SILO,
            displayName = "Silo",
            category = MediaServerCategory.VIDEO,
            requiredFeature = null,
            sortOrder = 2,
            supportedAuthMethods = linkedSetOf(ServerAuthMethod.TOKEN),
            capabilities =
                MediaServerCapabilities.FULL.copy(
                    supportsMediaChildren = false,
                    serverSideImageScaling = false,
                    hasFastSectionCounts = false,
                    historyExportMode = HistoryExportMode.PER_PLAY_LOG,
                    supportedMediaTypes = MediaServerCapabilities.VOD_MEDIA_TYPES + MediaType.TRACK + MediaType.LIVE_TV,
                    supportsMediaRequests = true,
                    supportsReportedIssues = true,
                ),
            supportsSelfLinking = true,
            relativeAvatarPathPrefixes = listOf("/avatars/", "/api/v2/item-posters/", "/api/v2/profile-avatars/"),
            relativeAvatarPathPatterns = listOf(SILO_SIGNED_PROFILE_AVATAR_PATH_REGEX),
            fidelityNoticeProvider = {
                "Imports plays streamed on Silo with full codec and transcode telemetry. History imported into Silo " +
                    "from Plex or Jellyfin stays in Silo's profile store and should be imported directly from the original server."
            },
            orderingHintsProvider = { context ->
                buildList {
                    context.defaultMultiServerHintOrNull()?.let(::add)
                    if (context.multiServerContext && context.hasUnlinkedUsers) {
                        add(
                            "Silo sub-profiles do not carry an email address for automatic linking — link them manually in People " +
                                "before importing.",
                        )
                    }
                }
            },
        )

    val NAVIDROME_DESCRIPTOR: MediaServerProviderDescriptor =
        MediaServerProviderDescriptor(
            serverType = NAVIDROME,
            displayName = "Navidrome",
            category = MediaServerCategory.MUSIC,
            requiredFeature = MiruFeature.MUSIC,
            sortOrder = 10,
            supportedAuthMethods = linkedSetOf(ServerAuthMethod.USERNAME_PASSWORD, ServerAuthMethod.TOKEN),
            capabilities =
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
                ),
            relativeAvatarPathPrefixes = listOf("/rest/getCoverArt/"),
        )

    val OPENSUBSONIC_DESCRIPTOR: MediaServerProviderDescriptor =
        MediaServerProviderDescriptor(
            serverType = OPENSUBSONIC,
            displayName = "OpenSubsonic",
            category = MediaServerCategory.MUSIC,
            requiredFeature = MiruFeature.MUSIC,
            sortOrder = 11,
            supportedAuthMethods = linkedSetOf(ServerAuthMethod.TOKEN, ServerAuthMethod.USERNAME_PASSWORD),
            capabilities =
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
                ),
            relativeAvatarPathPrefixes = listOf("/rest/getCoverArt/"),
        )

    val DISPATCHARR_DESCRIPTOR: MediaServerProviderDescriptor =
        MediaServerProviderDescriptor(
            serverType = DISPATCHARR,
            displayName = "Dispatcharr",
            category = MediaServerCategory.LIVE_TV,
            requiredFeature = MiruFeature.LIVE_TV,
            sortOrder = 20,
            supportedAuthMethods = linkedSetOf(ServerAuthMethod.TOKEN, ServerAuthMethod.USERNAME_PASSWORD),
            capabilities =
                MediaServerCapabilities(
                    supportsLibraries = false,
                    supportsLibraryAccess = false,
                    supportsUserRoster = true,
                    supportsTermination = true,
                    supportsRealtime = true,
                    supportsDeepLinks = false,
                    supportsMediaChildren = false,
                    supportsMediaDetails = false,
                    supportsPlaybackProgress = true,
                    supportsUserIdentity = true,
                    serverSideImageScaling = false,
                    historyExportMode = HistoryExportMode.NONE,
                    supportedMediaTypes = MediaServerCapabilities.LIVE_TV_MEDIA_TYPES + MediaType.MOVIE + MediaType.EPISODE,
                ),
            relativeAvatarPathPatterns = listOf(DISPATCHARR_LOGO_PATH_REGEX),
        )

    /** Single canonical ordered list of all known media server provider descriptors. */
    val DESCRIPTORS: List<MediaServerProviderDescriptor> =
        listOf(
            PLEX_DESCRIPTOR,
            JELLYFIN_DESCRIPTOR,
            SILO_DESCRIPTOR,
            NAVIDROME_DESCRIPTOR,
            OPENSUBSONIC_DESCRIPTOR,
            DISPATCHARR_DESCRIPTOR,
        )

    private val DESCRIPTORS_BY_TYPE: Map<String, MediaServerProviderDescriptor> =
        DESCRIPTORS.associateByTo(LinkedHashMap()) { it.serverType }

    /** Always-enabled built-in video server types. */
    val BUILT_IN_SERVER_TYPES: Set<String> =
        DESCRIPTORS.filter { it.isBuiltIn }.mapTo(linkedSetOf()) { it.serverType }

    /** Complete catalog including feature-gated music and Live TV server types. */
    val ALL_SERVER_TYPES: Set<String> =
        DESCRIPTORS.mapTo(linkedSetOf()) { it.serverType }

    fun descriptorFor(serverType: String?): MediaServerProviderDescriptor? =
        serverType?.trim()?.lowercase(Locale.ROOT)?.let(DESCRIPTORS_BY_TYPE::get)

    fun isKnownServerType(serverType: String): Boolean = descriptorFor(serverType) != null

    fun requiredFeatureFor(serverType: String): MiruFeature? = descriptorFor(serverType)?.requiredFeature

    fun categoryFor(serverType: String): MediaServerCategory =
        descriptorFor(serverType)?.category ?: MediaServerCategory.VIDEO

    fun supportedAuthMethodsFor(serverType: String): Set<ServerAuthMethod> =
        descriptorFor(serverType)?.supportedAuthMethods ?: setOf(ServerAuthMethod.TOKEN)

    fun displayNameFor(serverType: String): String =
        descriptorFor(serverType)?.displayName
            ?: serverType.trim().replaceFirstChar { it.uppercase(Locale.ROOT) }

    fun supportsTautulliCompat(serverType: String): Boolean =
        descriptorFor(serverType)?.supportsTautulliCompat == true

    fun supportsSelfLinking(serverType: String): Boolean =
        descriptorFor(serverType)?.supportsSelfLinking == true

    fun localOwnerPolicyFor(serverType: String?): LocalOwnerPolicy? =
        descriptorFor(serverType)?.localOwnerPolicy

    fun isAllowedRelativeAvatarPath(
        path: String,
        serverType: String? = null,
    ): Boolean {
        val descriptor = descriptorFor(serverType)
        return if (descriptor != null) {
            descriptor.isAllowedRelativeAvatarPath(path)
        } else {
            DESCRIPTORS.any { it.isAllowedRelativeAvatarPath(path) }
        }
    }

    fun normalizeHistoryUserId(
        serverType: String?,
        externalUserId: String,
    ): String = descriptorFor(serverType)?.normalizeHistoryUserId(externalUserId) ?: externalUserId.trim()

    fun historyFidelityNoticeFor(
        serverType: String?,
        mode: HistoryExportMode,
    ): String =
        descriptorFor(serverType)?.historyFidelityNotice(mode)
            ?: MediaServerProviderDescriptor.defaultHistoryFidelityNotice(mode)

    fun historyOrderingHintsFor(
        serverType: String?,
        context: HistoryImportContext,
    ): List<String> =
        descriptorFor(serverType)?.historyOrderingHints(context)
            ?: listOfNotNull(context.defaultMultiServerHintOrNull())

    fun enabledServerTypes(enabledFeatures: Set<MiruFeature>): Set<String> =
        DESCRIPTORS
            .filter { descriptor -> descriptor.requiredFeature == null || descriptor.requiredFeature in enabledFeatures }
            .mapTo(linkedSetOf()) { it.serverType }

    /**
     * Conservative fallback capabilities used for historical/preserved DB records whose provider
     * is currently disabled or unregistered, preventing disabled non-video servers from claiming
     * [MediaServerCapabilities.FULL].
     */
    fun fallbackCapabilitiesFor(serverType: String): MediaServerCapabilities {
        val descriptor = descriptorFor(serverType)
        val mediaTypes =
            descriptor?.capabilities?.supportedMediaTypes
                ?: when (categoryFor(serverType)) {
                    MediaServerCategory.MUSIC -> MediaServerCapabilities.MUSIC_MEDIA_TYPES
                    MediaServerCategory.LIVE_TV -> MediaServerCapabilities.LIVE_TV_MEDIA_TYPES
                    MediaServerCategory.VIDEO -> MediaServerCapabilities.FULL_MEDIA_TYPES
                }
        return MediaServerCapabilities(
            supportsLibraries = false,
            // Preserve each known provider's library-access & user-identity semantics for archived/historical
            // lookups, while failing closed (supportsLibraryAccess = true, supportsUserIdentity = false) for
            // unknown server types.
            supportsLibraryAccess = descriptor?.capabilities?.supportsLibraryAccess ?: true,
            supportsUserRoster = false,
            supportsTermination = false,
            supportsRealtime = false,
            supportsDeepLinks = false,
            supportsMediaChildren = false,
            supportsMediaDetails = false,
            supportsPlaybackProgress = false,
            supportsUserIdentity = descriptor?.capabilities?.supportsUserIdentity ?: false,
            serverSideImageScaling = false,
            hasFastSectionCounts = false,
            historyExportMode = HistoryExportMode.NONE,
            supportedMediaTypes = mediaTypes,
            supportsMediaRequests = false,
            supportsReportedIssues = false,
        )
    }
}

/**
 * Plugin contract implemented by each media server backend (e.g. Plex, Jellyfin, Silo, Navidrome,
 * OpenSubsonic) so [ServerInstanceRuntime], [MediaServerRegistry], and management/status services
 * remain provider-agnostic.
 */
interface MediaServerProvider {
    /** Stable lowercase provider identifier (e.g. `"plex"`, `"jellyfin"`, `"silo"`). */
    val serverType: String

    /** Human-readable provider display name (e.g. `"Plex"`, `"Jellyfin"`, `"Silo"`). */
    val displayName: String

    /** Provider category used to group providers in onboarding UI. */
    val category: MediaServerCategory
        get() = MediaServerCategory.VIDEO

    /** Optional feature flag required to enable this provider, or `null` for always-on providers. */
    val requiredFeature: MiruFeature?
        get() = null

    /** Authentication modes accepted by this provider (ordered by preference). */
    val supportedAuthMethods: Set<ServerAuthMethod>
        get() = setOf(ServerAuthMethod.TOKEN)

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

    /** Whether this provider is eligible for Miru's opt-in Tautulli compatibility API endpoints. */
    val supportsTautulliCompat: Boolean
        get() = MediaServerProviderCatalog.supportsTautulliCompat(serverType)

    /** Whether this provider supports opt-in passwordless self-service media account linking. */
    val supportsSelfLinking: Boolean
        get() = MediaServerProviderCatalog.supportsSelfLinking(serverType)

    /** Optional local-owner placeholder deduplication/exemption policy (e.g., Plex account ID `"1"`). */
    val localOwnerPolicy: LocalOwnerPolicy?
        get() = MediaServerProviderCatalog.localOwnerPolicyFor(serverType)

    /** Returns `true` when [path] is an allowlisted relative server image/avatar path for this provider. */
    fun isAllowedRelativeAvatarPath(path: String): Boolean =
        MediaServerProviderCatalog.isAllowedRelativeAvatarPath(path = path, serverType = serverType)

    /** Normalizes an external user ID for native watch-history matching (e.g. compact UUIDs on Jellyfin). */
    fun normalizeHistoryUserId(externalUserId: String): String =
        MediaServerProviderCatalog.normalizeHistoryUserId(serverType = serverType, externalUserId = externalUserId)

    /** Human-readable fidelity notice shown in native watch-history import preflight. */
    fun historyFidelityNotice(mode: HistoryExportMode = capabilities.historyExportMode): String =
        MediaServerProviderCatalog.historyFidelityNoticeFor(serverType = serverType, mode = mode)

    /** Provider-specific ordering hints shown in native watch-history import preflight. */
    fun historyOrderingHints(context: HistoryImportContext): List<String> =
        MediaServerProviderCatalog.historyOrderingHintsFor(serverType = serverType, context = context)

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

    /**
     * Auth-method-aware entrypoint invoked on disconnect so multi-auth providers can distinguish
     * token revocation from username/password disconnects. Defaults to delegating to [revokeCredentials].
     */
    suspend fun revokeStoredCredentials(
        record: MediaServerRecord,
        credentials: ServerCredentials?,
    ): CredentialRevocationResult = revokeCredentials(record, credentials?.secretValue())

    companion object {
        const val DEFAULT_SORT_ORDER = 100
    }
}
