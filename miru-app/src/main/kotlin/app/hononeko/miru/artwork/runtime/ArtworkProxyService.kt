package app.hononeko.miru.artwork.runtime

import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.artwork.ArtworkKind
import app.hononeko.miru.artwork.ArtworkProxy
import app.hononeko.miru.artwork.BoundedArtworkCache
import app.hononeko.miru.artwork.CachedArtwork
import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.artwork.ImageOutputFormat
import app.hononeko.miru.artwork.ImageTranscoder
import app.hononeko.miru.artwork.NoOpImageTranscoder
import app.hononeko.miru.artwork.SystemDnsResolver
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.service.MediaSectionAccessChecker
import arrow.core.Either
import io.ktor.client.HttpClient
import kotlinx.coroutines.CoroutineScope

private const val DEFAULT_CONTENT_TYPE = "application/octet-stream"

/**
 * Runtime tuning options for [ArtworkProxyService] singleflight execution and source-original reuse.
 */
data class ArtworkProxyRuntimeOptions(
    val singleflightScope: CoroutineScope? = null,
    val originalCache: BoundedArtworkCache = MediaArtworkProxy.defaultOriginalCache(),
)

/**
 * Thin facade coordinating [MediaArtworkProxy], [AvatarProxy], [AvatarUrlPolicy], and
 * [ArtworkSingleflight] for media artwork and user avatar proxying.
 *
 * Implements [AutoCloseable] so the app-owned supervised singleflight scope and source-original
 * cache are cleanly shut down when the runtime stops.
 */
class ArtworkProxyService(
    adapterResolver: ServerAdapterResolver,
    userRepository: UserRepository,
    externalAvatarClient: HttpClient? = null,
    cache: BoundedArtworkCache = BoundedArtworkCache(),
    allowedAvatarHosts: Set<String> = DEFAULT_ALLOWED_AVATAR_HOSTS,
    libraryRepository: LibraryRepository? = null,
    sectionAccessChecker: MediaSectionAccessChecker =
        MediaSectionAccessChecker(libraryRepository = libraryRepository, adapterResolver = adapterResolver),
    dnsResolver: DnsResolver = SystemDnsResolver,
    externalAvatarFetcher: ExternalAvatarFetcher =
        externalAvatarClient?.let(::HttpClientExternalAvatarFetcher) ?: PinnedHttpsAvatarFetcher(),
    authAccountRepository: AuthAccountRepository? = null,
    private val imageTranscoder: ImageTranscoder = NoOpImageTranscoder,
    tieredCache: TieredArtworkCache = TieredArtworkCache(l1 = cache),
    mediaServerRepository: MediaServerRepository? = null,
    runtimeOptions: ArtworkProxyRuntimeOptions = ArtworkProxyRuntimeOptions(),
) : ArtworkProxy,
    AutoCloseable {
    val isLocalTranscodingEnabled: Boolean
        get() = imageTranscoder.isAvailable

    private val singleflight =
        ArtworkSingleflight(
            tieredCache = tieredCache,
            scope = runtimeOptions.singleflightScope,
        )

    private val avatarUrlPolicy =
        AvatarUrlPolicy(
            adapterResolver = adapterResolver,
            allowedAvatarHosts = allowedAvatarHosts,
        )

    private val mediaArtworkProxy =
        MediaArtworkProxy(
            adapterResolver = adapterResolver,
            libraryRepository = libraryRepository,
            sectionAccessChecker = sectionAccessChecker,
            mediaServerRepository = mediaServerRepository,
            imageTranscoder = imageTranscoder,
            tieredCache = tieredCache,
            singleflight = singleflight,
            originalCache = runtimeOptions.originalCache,
        )

    private val avatarProxy =
        AvatarProxy(
            adapterResolver = adapterResolver,
            userRepository = userRepository,
            authAccountRepository = authAccountRepository,
            dnsResolver = dnsResolver,
            externalAvatarFetcher = externalAvatarFetcher,
            imageTranscoder = imageTranscoder,
            tieredCache = tieredCache,
            singleflight = singleflight,
            urlPolicy = avatarUrlPolicy,
        )

    internal val isSingleflightScopeActive: Boolean
        get() = singleflight.isScopeActive

    constructor(
        adapter: MediaServerAdapter,
        userRepository: UserRepository,
        externalAvatarClient: HttpClient? = null,
        cache: BoundedArtworkCache = BoundedArtworkCache(),
        allowedAvatarHosts: Set<String> = DEFAULT_ALLOWED_AVATAR_HOSTS,
        plexBaseUrlProvider: () -> String? = { null },
        libraryRepository: LibraryRepository? = null,
        sectionAccessChecker: MediaSectionAccessChecker =
            MediaSectionAccessChecker(libraryRepository = libraryRepository, adapter = adapter),
        dnsResolver: DnsResolver = SystemDnsResolver,
        externalAvatarFetcher: ExternalAvatarFetcher =
            externalAvatarClient?.let(::HttpClientExternalAvatarFetcher) ?: PinnedHttpsAvatarFetcher(),
        authAccountRepository: AuthAccountRepository? = null,
        imageTranscoder: ImageTranscoder = NoOpImageTranscoder,
        tieredCache: TieredArtworkCache = TieredArtworkCache(l1 = cache),
    ) : this(
        adapterResolver = ServerAdapterResolver.single(adapter = adapter, baseUrlProvider = plexBaseUrlProvider),
        userRepository = userRepository,
        externalAvatarClient = externalAvatarClient,
        cache = cache,
        allowedAvatarHosts = allowedAvatarHosts,
        libraryRepository = libraryRepository,
        sectionAccessChecker = sectionAccessChecker,
        dnsResolver = dnsResolver,
        externalAvatarFetcher = externalAvatarFetcher,
        authAccountRepository = authAccountRepository,
        imageTranscoder = imageTranscoder,
        tieredCache = tieredCache,
    )

    constructor(
        adapter: MediaServerAdapter,
        userRepository: UserRepository,
        externalAvatarClient: HttpClient? = null,
        cache: BoundedArtworkCache = BoundedArtworkCache(),
        allowedAvatarHosts: Set<String> = DEFAULT_ALLOWED_AVATAR_HOSTS,
        plexBaseUrl: String?,
        libraryRepository: LibraryRepository? = null,
        dnsResolver: DnsResolver = SystemDnsResolver,
        externalAvatarFetcher: ExternalAvatarFetcher =
            externalAvatarClient?.let(::HttpClientExternalAvatarFetcher) ?: PinnedHttpsAvatarFetcher(),
    ) : this(
        adapter = adapter,
        userRepository = userRepository,
        externalAvatarClient = externalAvatarClient,
        cache = cache,
        allowedAvatarHosts = allowedAvatarHosts,
        plexBaseUrlProvider = { plexBaseUrl },
        libraryRepository = libraryRepository,
        dnsResolver = dnsResolver,
        externalAvatarFetcher = externalAvatarFetcher,
    )

    override suspend fun getMediaArtwork(
        principal: MiruPrincipal,
        ratingKey: String,
        kind: ArtworkKind,
        width: Int?,
        height: Int?,
        serverId: String?,
        preferredFormat: ImageOutputFormat?,
        version: String?,
    ): Either<MiruError, CachedArtwork> =
        mediaArtworkProxy.getMediaArtwork(
            principal = principal,
            ratingKey = ratingKey,
            kind = kind,
            width = width,
            height = height,
            serverId = serverId,
            preferredFormat = preferredFormat,
            version = version,
        )

    override suspend fun getUserAvatar(
        principal: MiruPrincipal,
        userId: String,
        preferredFormat: ImageOutputFormat?,
    ): Either<MiruError, CachedArtwork> =
        avatarProxy.getUserAvatar(
            principal = principal,
            userId = userId,
            preferredFormat = preferredFormat,
        )

    override suspend fun fetchMediaUserAvatarFromSource(
        user: UserRecord,
        preferredMaxBytes: Int,
    ): Either<MiruError, CachedArtwork> =
        avatarProxy.fetchMediaUserAvatarFromSource(
            user = user,
            preferredMaxBytes = preferredMaxBytes,
        )

    internal fun validateAvatarTarget(
        rawUrl: String,
        serverType: String? = null,
    ): Either<MiruError.ValidationError, AvatarTarget> =
        avatarUrlPolicy.validateAvatarTarget(rawUrl = rawUrl, serverType = serverType)

    override fun close() {
        singleflight.close()
        mediaArtworkProxy.clearOriginals()
    }

    companion object {
        val CANONICAL_DIMENSION_BUCKETS: List<Int> = listOf(160, 320, 640, 960, 1280)

        /**
         * Snaps a validated requested artwork dimension upward to the nearest canonical bucket in
         * [CANONICAL_DIMENSION_BUCKETS], clamping above the largest bucket and preserving `null`
         * when omitted.
         */
        fun bucketDimension(requested: Int?): Int? {
            if (requested == null) return null
            return CANONICAL_DIMENSION_BUCKETS.firstOrNull { it >= requested } ?: CANONICAL_DIMENSION_BUCKETS.last()
        }

        internal fun sanitizeImageContentType(raw: String?): String {
            val candidate =
                raw
                    ?.trim()
                    ?.substringBefore(';')
                    ?.trim()
                    ?.lowercase()
                    ?.takeIf { it.isNotEmpty() && !it.contains('\r') && !it.contains('\n') }
                    ?: return DEFAULT_CONTENT_TYPE
            return if (candidate in ArtworkProxy.SAFE_RASTER_IMAGE_CONTENT_TYPES) {
                candidate
            } else {
                DEFAULT_CONTENT_TYPE
            }
        }

        fun matchesIfNoneMatch(
            headerValue: String?,
            etag: String,
        ): Boolean = ArtworkProxy.matchesIfNoneMatch(headerValue, etag)
    }
}
