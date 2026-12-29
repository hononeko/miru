package app.hononeko.miru.artwork.runtime

import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.artwork.ArtworkKind
import app.hononeko.miru.artwork.ArtworkProxy
import app.hononeko.miru.artwork.BoundedArtworkCache
import app.hononeko.miru.artwork.CachedArtwork
import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.artwork.ImageOutputFormat
import app.hononeko.miru.artwork.ImageTranscoder
import app.hononeko.miru.artwork.IpAddressSafety
import app.hononeko.miru.artwork.NoOpImageTranscoder
import app.hononeko.miru.artwork.RequestPosterProxy
import app.hononeko.miru.artwork.SystemDnsResolver
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.config.ArtworkCacheConfig
import app.hononeko.miru.domain.OutboundIpPolicy
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamFailureReason
import app.hononeko.miru.domain.normalizeTmdbPosterPath
import app.hononeko.miru.domain.resolveTmdbPosterSizeSegment
import app.hononeko.miru.domain.shortArtworkVersionHash
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.access.MediaSectionAccessChecker
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import io.ktor.client.HttpClient
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import kotlinx.coroutines.CoroutineScope

private const val DEFAULT_CONTENT_TYPE = "application/octet-stream"
private const val TMDB_IMAGE_HOST = "image.tmdb.org"
private const val TMDB_IMAGE_PROVIDER = "tmdb_image"
private const val TMDB_POSTER_MAX_BYTES = 4 * 1024 * 1024
private const val TMDB_MAX_REQUEST_WIDTH = 2_000
private const val TMDB_REDIRECT_MIN = 300
private const val TMDB_REDIRECT_MAX = 399
private const val TMDB_POSTER_TRANSCODE_QUALITY = 80
private const val TMDB_WIDTH_SMALL = 185
private const val TMDB_WIDTH_MEDIUM = 342
private const val TMDB_WIDTH_LARGE = 500

/**
 * Runtime tuning options for [ArtworkProxyService] singleflight execution and source-original reuse.
 */
data class ArtworkProxyRuntimeOptions(
    val singleflightScope: CoroutineScope? = null,
    val originalCache: BoundedArtworkCache = MediaArtworkProxy.defaultOriginalCache(),
) {
    companion object {
        fun fromConfig(
            config: ArtworkCacheConfig,
            singleflightScope: CoroutineScope? = null,
        ): ArtworkProxyRuntimeOptions =
            ArtworkProxyRuntimeOptions(
                singleflightScope = singleflightScope,
                originalCache = MediaArtworkProxy.defaultOriginalCache(maxMegabytes = config.maxMegabytes),
            )
    }
}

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
    private val dnsResolver: DnsResolver = SystemDnsResolver,
    private val externalAvatarFetcher: ExternalAvatarFetcher =
        externalAvatarClient?.let(::HttpClientExternalAvatarFetcher) ?: OkHttpHttpsAvatarFetcher(),
    authAccountRepository: AuthAccountRepository? = null,
    private val imageTranscoder: ImageTranscoder = NoOpImageTranscoder,
    private val tieredCache: TieredArtworkCache = TieredArtworkCache(l1 = cache),
    mediaServerRepository: MediaServerRepository? = null,
    runtimeOptions: ArtworkProxyRuntimeOptions = ArtworkProxyRuntimeOptions(),
    private val tmdbPosterFetcher: ExternalAvatarFetcher? = null,
) : ArtworkProxy,
    RequestPosterProxy,
    AutoCloseable {
    private val tmdbFetcherLock = Any()
    @Volatile
    private var ownedTmdbPosterFetcher: OkHttpHttpsAvatarFetcher? = null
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

    internal val originalCacheMaxBytes: Long
        get() = mediaArtworkProxy.originalCacheMaxBytes

    internal val originalCacheEntryCount: Int
        get() = mediaArtworkProxy.originalCacheEntryCount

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

    override suspend fun getExternalPoster(
        posterPath: String,
        width: Int?,
        preferredFormat: ImageOutputFormat?,
    ): Either<MiruError, CachedArtwork> =
        either {
            val normalizedPoster =
                normalizeTmdbPosterPath(posterPath)
                    ?: raise(
                        MiruError.ValidationError(
                            message = "Invalid TMDB poster path",
                            fieldErrors = mapOf("posterPath" to "must be a valid TMDB image filename"),
                        ),
                    )
            ensure(width == null || width in 1..TMDB_MAX_REQUEST_WIDTH) {
                MiruError.ValidationError(
                    message = "Invalid artwork dimensions",
                    fieldErrors = mapOf("w" to "must be between 1 and $TMDB_MAX_REQUEST_WIDTH"),
                )
            }
            val sizeSegment = resolveTmdbPosterSizeSegment(width)
            val localFormat = preferredFormat?.takeIf { imageTranscoder.isAvailable }
            val formatSuffix = localFormat?.let { ":f=${it.cacheKeyToken}" }.orEmpty()
            val cacheKey = "tmdb-poster:$sizeSegment:${shortArtworkVersionHash(normalizedPoster)}$formatSuffix"
            singleflight.coalesceCached(
                key = cacheKey,
                notFoundResource = "Request poster",
                notFoundId = normalizedPoster,
            ) {
                fetchAndCacheTmdbPoster(
                    normalizedPoster = normalizedPoster,
                    sizeSegment = sizeSegment,
                    cacheKey = cacheKey,
                    localFormat = localFormat,
                )
            }.bind()
        }

    private suspend fun fetchAndCacheTmdbPoster(
        normalizedPoster: String,
        sizeSegment: String,
        cacheKey: String,
        localFormat: ImageOutputFormat?,
    ): Either<MiruError, CachedArtwork> =
        either {
            val pinnedAddresses =
                IpAddressSafety
                    .resolveAndValidatePublicIps(host = TMDB_IMAGE_HOST, dnsResolver = dnsResolver)
                    .bind()
            val url = "https://$TMDB_IMAGE_HOST/t/p/$sizeSegment$normalizedPoster"
            val response = resolveTmdbPosterFetcher().get(url = url, pinnedAddresses = pinnedAddresses).bind()
            val statusCode = response.statusCode
            if (statusCode == HttpStatusCode.NotFound.value) {
                raise(MiruError.NotFound(resource = "Request poster", id = normalizedPoster))
            }
            if (statusCode in TMDB_REDIRECT_MIN..TMDB_REDIRECT_MAX) {
                raise(
                    MiruError.UpstreamUnavailable(
                        provider = TMDB_IMAGE_PROVIDER,
                        message = "TMDB image CDN attempted redirect (HTTP $statusCode)",
                        httpStatusCode = statusCode,
                    ),
                )
            }
            ensure(HttpStatusCode.fromValue(statusCode).isSuccess()) {
                MiruError.UpstreamUnavailable(
                    provider = TMDB_IMAGE_PROVIDER,
                    message = "TMDB image CDN returned HTTP $statusCode",
                    httpStatusCode = statusCode,
                )
            }
            val declaredLength = response.contentLength
            ensure(declaredLength == null || declaredLength <= TMDB_POSTER_MAX_BYTES) {
                MiruError.UpstreamUnavailable(
                    provider = TMDB_IMAGE_PROVIDER,
                    message = "TMDB poster payload exceeds maximum size",
                    reason = UpstreamFailureReason.PAYLOAD_TOO_LARGE,
                )
            }
            ensure(ArtworkProxy.isSafeRasterImageContentType(response.contentType)) {
                MiruError.UpstreamUnavailable(
                    provider = TMDB_IMAGE_PROVIDER,
                    message = "TMDB image CDN returned an unsupported content type",
                    reason = UpstreamFailureReason.INVALID_RESPONSE,
                )
            }
            val bytes = response.bytes
            ensure(bytes.isNotEmpty()) {
                MiruError.UpstreamUnavailable(
                    provider = TMDB_IMAGE_PROVIDER,
                    message = "TMDB image CDN returned an empty payload",
                    reason = UpstreamFailureReason.INVALID_RESPONSE,
                )
            }
            ensure(bytes.size <= TMDB_POSTER_MAX_BYTES) {
                MiruError.UpstreamUnavailable(
                    provider = TMDB_IMAGE_PROVIDER,
                    message = "TMDB poster payload exceeds maximum size",
                    reason = UpstreamFailureReason.PAYLOAD_TOO_LARGE,
                )
            }
            val safeContentType = sanitizeImageContentType(response.contentType)
            val maxWidth =
                when (sizeSegment) {
                    "w185" -> TMDB_WIDTH_SMALL
                    "w500" -> TMDB_WIDTH_LARGE
                    else -> TMDB_WIDTH_MEDIUM
                }
            val (finalBytes, finalContentType) =
                if (localFormat != null) {
                    imageTranscoder
                        .transcode(
                            input = bytes,
                            maxWidth = maxWidth,
                            maxHeight = null,
                            format = localFormat,
                            quality = TMDB_POSTER_TRANSCODE_QUALITY,
                        ).fold(
                            ifLeft = { bytes to safeContentType },
                            ifRight = { transcoded -> transcoded.bytes to transcoded.contentType },
                        )
                } else {
                    bytes to safeContentType
                }
            tieredCache.put(key = cacheKey, bytes = finalBytes, contentType = finalContentType)
        }

    private fun resolveTmdbPosterFetcher(): ExternalAvatarFetcher {
        tmdbPosterFetcher?.let { return it }
        ownedTmdbPosterFetcher?.let { return it }
        return synchronized(tmdbFetcherLock) {
            ownedTmdbPosterFetcher ?: OkHttpHttpsAvatarFetcher(
                maxBytes = TMDB_POSTER_MAX_BYTES,
                policy = OutboundIpPolicy.PUBLIC_ONLY,
                provider = TMDB_IMAGE_PROVIDER,
                targetLabel = "TMDB image CDN",
                payloadLabel = "TMDB poster payload",
            ).also { ownedTmdbPosterFetcher = it }
        }
    }

    internal fun validateAvatarTarget(
        rawUrl: String,
        serverType: String? = null,
    ): Either<MiruError.ValidationError, AvatarTarget> =
        avatarUrlPolicy.validateAvatarTarget(rawUrl = rawUrl, serverType = serverType)

    override fun close() {
        (externalAvatarFetcher as? AutoCloseable)?.close()
        (tmdbPosterFetcher as? AutoCloseable)?.close()
        synchronized(tmdbFetcherLock) {
            ownedTmdbPosterFetcher?.close()
            ownedTmdbPosterFetcher = null
        }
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
