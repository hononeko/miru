package app.hononeko.miru.artwork.runtime

import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.ArtworkFetchOptions
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerProviderCatalog
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.MediaRatingKey
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.service.MediaSectionAccessChecker
import app.hononeko.miru.service.ViewerIdentityResolver
import app.hononeko.miru.service.resolveOptionalServerId
import arrow.core.Either
import arrow.core.getOrElse
import arrow.core.raise.either
import arrow.core.raise.ensure
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.java.Java
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.net.URI
import java.util.concurrent.ConcurrentHashMap
import app.hononeko.miru.artwork.ArtworkKind
import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.artwork.ArtworkProxy
import app.hononeko.miru.artwork.BoundedArtworkCache
import app.hononeko.miru.artwork.CachedArtwork
import app.hononeko.miru.artwork.ImageOutputFormat
import app.hononeko.miru.artwork.ImageTranscoder
import app.hononeko.miru.artwork.IpAddressSafety
import app.hononeko.miru.artwork.NoOpImageTranscoder
import app.hononeko.miru.artwork.SystemDnsResolver

private const val DEFAULT_AVATAR_REQUEST_TIMEOUT_MS = 10_000L
private const val DEFAULT_AVATAR_CONNECT_TIMEOUT_MS = 5_000L
private const val MAX_ARTWORK_DIMENSION = 2_000
private const val MAX_ARTWORK_BYTES = 8 * 1024 * 1024
private const val AVATAR_CACHE_KEY_HASH_LEN = 16

/**
 * Largest width and height requested from a media server when an avatar is too large to import as is.
 * Even an uncompressed 256x256 RGBA image (256 KiB) fits the stored avatar limit.
 */
private const val IMPORTED_AVATAR_MAX_DIMENSION = 256
private const val THUMBNAIL_QUALITY_THRESHOLD_PX = 320
private const val THUMBNAIL_TRANSCODE_QUALITY = 78
private const val ARTWORK_TRANSCODE_QUALITY = 82
private const val AVATAR_TRANSCODE_QUALITY = 80
private const val HTTP_DEFAULT_PORT = 80
private const val HTTPS_DEFAULT_PORT = 443
private const val REDIRECT_STATUS_MIN = 300
private const val REDIRECT_STATUS_MAX = 399
private const val MAX_AVATAR_REDIRECT_HOPS = 3
private val AVATAR_REDIRECT_STATUS_CODES =
    setOf(
        HttpStatusCode.MovedPermanently.value,
        HttpStatusCode.Found.value,
        HttpStatusCode.SeeOther.value,
        HttpStatusCode.TemporaryRedirect.value,
        HttpStatusCode.PermanentRedirect.value,
    )
private const val ASCII_SPACE = 0x20
private const val ASCII_DEL = 0x7F

private const val DEFAULT_CONTENT_TYPE = "application/octet-stream"

val DEFAULT_ALLOWED_AVATAR_HOSTS: Set<String> =
    setOf(
        "plex.tv",
        "gravatar.com",
        "secure.gravatar.com",
    )

private val GRAVATAR_PHOTON_HOSTS: Set<String> =
    setOf(
        "i0.wp.com",
        "i1.wp.com",
        "i2.wp.com",
        "i3.wp.com",
    )

private const val PHOTON_PLEX_AVATAR_PREFIX = "/plex.tv/avatars/"

fun createAvatarHttpClient(
    engine: HttpClientEngine = Java.create(),
    requestTimeoutMs: Long = DEFAULT_AVATAR_REQUEST_TIMEOUT_MS,
    connectTimeoutMs: Long = DEFAULT_AVATAR_CONNECT_TIMEOUT_MS,
): HttpClient =
    HttpClient(engine) {
        expectSuccess = false
        followRedirects = false
        install(HttpTimeout) {
            requestTimeoutMillis = requestTimeoutMs
            connectTimeoutMillis = connectTimeoutMs
        }
    }

sealed interface AvatarTarget {
    data class ServerPath(
        val path: String,
    ) : AvatarTarget

    data class ExternalHttpsUrl(
        val url: String,
    ) : AvatarTarget
}

/**
 * Proxies media artwork from the configured [MediaServerAdapter] and user avatars from either
 * the media server or an SSRF-allowlisted external HTTPS host, backed by [BoundedArtworkCache].
 */
class ArtworkProxyService(
    private val adapterResolver: ServerAdapterResolver,
    private val userRepository: UserRepository,
    externalAvatarClient: HttpClient? = null,
    private val cache: BoundedArtworkCache = BoundedArtworkCache(),
    allowedAvatarHosts: Set<String> = DEFAULT_ALLOWED_AVATAR_HOSTS,
    private val libraryRepository: LibraryRepository? = null,
    private val sectionAccessChecker: MediaSectionAccessChecker =
        MediaSectionAccessChecker(libraryRepository = libraryRepository, adapterResolver = adapterResolver),
    private val dnsResolver: DnsResolver = SystemDnsResolver,
    private val externalAvatarFetcher: ExternalAvatarFetcher =
        externalAvatarClient?.let(::HttpClientExternalAvatarFetcher) ?: PinnedHttpsAvatarFetcher(),
    private val authAccountRepository: AuthAccountRepository? = null,
    private val imageTranscoder: ImageTranscoder = NoOpImageTranscoder,
    private val tieredCache: TieredArtworkCache = TieredArtworkCache(l1 = cache),
    private val mediaServerRepository: MediaServerRepository? = null,
) : ArtworkProxy {
    val isLocalTranscodingEnabled: Boolean
        get() = imageTranscoder.isAvailable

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

    private val normalizedAllowedHosts: Set<String> =
        allowedAvatarHosts
            .map { it.trim().lowercase().trimEnd('.') }
            .filter { it.isNotEmpty() }
            .toSet()

    private val gravatarPhotonFallbackEnabled: Boolean =
        ("gravatar.com" in normalizedAllowedHosts || "secure.gravatar.com" in normalizedAllowedHosts) &&
            "plex.tv" in normalizedAllowedHosts

    private fun currentServerOrigins(): List<NormalizedOrigin> =
        adapterResolver
            .configuredBaseUrls()
            .mapNotNull { raw -> raw.trim().takeIf { it.isNotEmpty() }?.let(::parseOrigin) }
            .distinct()

    private val inFlight = ConcurrentHashMap<String, CompletableDeferred<Either<MiruError, CachedArtwork>>>()

    private suspend fun coalesceInFlight(
        key: String,
        notFoundResource: String,
        notFoundId: String,
        cacheNegativeNotFound: Boolean = true,
        fetch: suspend () -> Either<MiruError, CachedArtwork>,
    ): Either<MiruError, CachedArtwork> {
        while (true) {
            when (val cached = tieredCache.get(key)) {
                is TieredArtworkCache.LookupOutcome.Hit -> return Either.Right(cached.artwork)
                TieredArtworkCache.LookupOutcome.NegativeHit ->
                    return Either.Left(MiruError.NotFound(resource = notFoundResource, id = notFoundId))
                TieredArtworkCache.LookupOutcome.Miss -> Unit
            }
            val mine = CompletableDeferred<Either<MiruError, CachedArtwork>>()
            val running = inFlight.putIfAbsent(key, mine)
            if (running != null) {
                try {
                    return running.await()
                } catch (e: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    continue
                }
            }
            return try {
                val result = fetch()
                if (cacheNegativeNotFound && result is Either.Left && result.value is MiruError.NotFound) {
                    tieredCache.putNegative(key)
                }
                inFlight.remove(key, mine)
                mine.complete(result)
                result
            } catch (e: Throwable) {
                inFlight.remove(key, mine)
                mine.completeExceptionally(e)
                throw e
            } finally {
                inFlight.remove(key, mine)
            }
        }
    }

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
        either {
            val normalizedVersion = version?.trim()?.takeIf { it.isNotEmpty() }
            validateMediaArtworkRequest(
                ratingKey = ratingKey,
                width = width,
                height = height,
                version = normalizedVersion,
            ).bind()
            val bucketW = bucketDimension(width)
            val bucketH = bucketDimension(height)
            val normalizedServerId = mediaServerRepository.resolveOptionalServerId(serverId).bind()
            val localFormat = preferredFormat?.takeIf { imageTranscoder.isAvailable }
            sectionAccessChecker
                .requireAccessForRatingKey(principal = principal, ratingKey = ratingKey, serverId = normalizedServerId)
                .bind()

            // Fast warm-hit path before touching DB target resolution (RBAC already enforced above).
            if (normalizedServerId != null) {
                val primaryCacheKey =
                    buildMediaCacheKey(normalizedServerId, ratingKey, kind, bucketW, bucketH, preferredFormat, normalizedVersion)
                when (val l1 = tieredCache.getL1Only(primaryCacheKey)) {
                    is TieredArtworkCache.LookupOutcome.Hit -> return@either l1.artwork
                    TieredArtworkCache.LookupOutcome.NegativeHit ->
                        raise(MiruError.NotFound(resource = "Artwork", id = ratingKey))
                    TieredArtworkCache.LookupOutcome.Miss -> Unit
                }
            } else if (principal.isAdmin()) {
                val singleActiveServerId = adapterResolver.activeServerAdapters().singleOrNull()?.first?.trim()?.takeIf { it.isNotEmpty() }
                if (singleActiveServerId != null) {
                    val primaryCacheKey =
                        buildMediaCacheKey(singleActiveServerId, ratingKey, kind, bucketW, bucketH, preferredFormat, normalizedVersion)
                    when (val l1 = tieredCache.getL1Only(primaryCacheKey)) {
                        is TieredArtworkCache.LookupOutcome.Hit -> return@either l1.artwork
                        TieredArtworkCache.LookupOutcome.NegativeHit ->
                            raise(MiruError.NotFound(resource = "Artwork", id = ratingKey))
                        TieredArtworkCache.LookupOutcome.Miss -> Unit
                    }
                }
            }

            val targetServers = resolveArtworkTargets(ratingKey = ratingKey, requestedServerId = normalizedServerId).bind()
            val hasMultipleTargets = targetServers.size > 1
            if (normalizedServerId != null || (principal.isAdmin() && !hasMultipleTargets)) {
                val cachePrefix = normalizedServerId ?: targetServers.singleOrNull()?.first
                val primaryCacheKey =
                    buildMediaCacheKey(cachePrefix, ratingKey, kind, bucketW, bucketH, preferredFormat, normalizedVersion)
                when (val l1 = tieredCache.getL1Only(primaryCacheKey)) {
                    is TieredArtworkCache.LookupOutcome.Hit -> return@either l1.artwork
                    TieredArtworkCache.LookupOutcome.NegativeHit ->
                        raise(MiruError.NotFound(resource = "Artwork", id = ratingKey))
                    TieredArtworkCache.LookupOutcome.Miss -> Unit
                }
            }

            var lastError: MiruError? = null
            for ((resolvedServerId, targetAdapter) in targetServers) {
                if (normalizedServerId == null && !principal.isAdmin()) {
                    val perServerAccess =
                        sectionAccessChecker.requireAccessForRatingKey(
                            principal = principal,
                            ratingKey = ratingKey,
                            serverId = resolvedServerId,
                        )
                    if (perServerAccess is Either.Left) {
                        if (lastError == null) {
                            lastError = perServerAccess.value
                        }
                        continue
                    }
                }
                val cacheScope =
                    resolvedServerId
                        ?: if (hasMultipleTargets) "runtime:${System.identityHashCode(targetAdapter)}" else null
                val scopedCacheKey =
                    buildMediaCacheKey(cacheScope, ratingKey, kind, bucketW, bucketH, preferredFormat, normalizedVersion)
                val fetched =
                    coalesceInFlight(
                        key = scopedCacheKey,
                        notFoundResource = "Artwork",
                        notFoundId = ratingKey,
                    ) {
                        either {
                            val artworkPath =
                                targetAdapter.mediaArtworkPath(ratingKey, isBackdrop = kind == ArtworkKind.ART)
                                    ?: raise(MiruError.NotFound(resource = "Artwork", id = ratingKey))
                            val quality = mediaTranscodeQuality(bucketW, bucketH)
                            val artwork =
                                fetchUpstreamMediaArtwork(
                                    targetAdapter = targetAdapter,
                                    artworkPath = artworkPath,
                                    width = bucketW,
                                    height = bucketH,
                                    localFormat = localFormat,
                                    preferredFormat = preferredFormat,
                                    quality = quality,
                                ).bind()
                            val (finalBytes, finalContentType) =
                                maybeTranscodeArtwork(
                                    bytes = artwork.bytes,
                                    contentType = sanitizeImageContentType(artwork.contentType),
                                    maxWidth = bucketW,
                                    maxHeight = bucketH,
                                    format = localFormat,
                                    quality = quality,
                                )
                            tieredCache.put(key = scopedCacheKey, bytes = finalBytes, contentType = finalContentType)
                        }
                    }
                when (fetched) {
                    is Either.Right -> return@either fetched.value
                    is Either.Left -> lastError = fetched.value
                }
            }

            raise(
                lastError
                    ?: MiruError.NotFound(resource = "Artwork", id = ratingKey),
            )
        }

    private suspend fun fetchUpstreamMediaArtwork(
        targetAdapter: MediaServerAdapter,
        artworkPath: String,
        width: Int?,
        height: Int?,
        localFormat: ImageOutputFormat?,
        preferredFormat: ImageOutputFormat?,
        quality: Int,
    ): Either<MiruError, ArtworkData> =
        either {
            val raw =
                if (localFormat != null) {
                    val originalResult = targetAdapter.fetchArtwork(artworkPath, width = null, height = null)
                    val shouldRetryResized =
                        originalResult.isLeft { err ->
                            err is MiruError.UpstreamUnavailable && !isNonResizableUpstreamFailure(err)
                        } &&
                            (width != null || height != null)
                    if (shouldRetryResized) {
                        targetAdapter.fetchArtwork(artworkPath, width = width, height = height).bind()
                    } else {
                        originalResult.bind()
                    }
                } else {
                    fetchUpstreamWithOptionalWebp(
                        targetAdapter = targetAdapter,
                        artworkPath = artworkPath,
                        width = width,
                        height = height,
                        preferredFormat = preferredFormat,
                        quality = quality,
                    ).bind()
                }
            ensure(raw.bytes.isNotEmpty()) {
                MiruError.UpstreamUnavailable(
                    provider = targetAdapter.serverType,
                    message = "Upstream returned empty artwork payload",
                )
            }
            ensure(raw.bytes.size <= MAX_ARTWORK_BYTES) {
                MiruError.UpstreamUnavailable(
                    provider = targetAdapter.serverType,
                    message = "Upstream artwork payload exceeds maximum size",
                )
            }
            raw
        }

    private fun isNonResizableUpstreamFailure(error: MiruError.UpstreamUnavailable): Boolean =
        NON_RESIZABLE_UPSTREAM_STATUS_REGEX.containsMatchIn(error.message)

    private suspend fun fetchUpstreamWithOptionalWebp(
        targetAdapter: MediaServerAdapter,
        artworkPath: String,
        width: Int?,
        height: Int?,
        preferredFormat: ImageOutputFormat?,
        quality: Int,
    ): Either<MiruError, ArtworkData> =
        if (preferredFormat == ImageOutputFormat.WEBP) {
            targetAdapter.fetchArtwork(
                path = artworkPath,
                width = width,
                height = height,
                options = ArtworkFetchOptions(preferWebp = true, quality = quality),
            )
        } else {
            targetAdapter.fetchArtwork(artworkPath, width = width, height = height)
        }

    private suspend fun maybeTranscodeArtwork(
        bytes: ByteArray,
        contentType: String,
        maxWidth: Int?,
        maxHeight: Int?,
        format: ImageOutputFormat?,
        quality: Int,
    ): Pair<ByteArray, String> {
        if (format == null || !imageTranscoder.isAvailable) {
            return bytes to contentType
        }
        return imageTranscoder
            .transcode(
                input = bytes,
                maxWidth = maxWidth,
                maxHeight = maxHeight,
                format = format,
                quality = quality,
            ).fold(
                ifLeft = { bytes to contentType },
                ifRight = { transcoded -> transcoded.bytes to transcoded.contentType },
            )
    }

    private fun mediaTranscodeQuality(
        width: Int?,
        height: Int?,
    ): Int {
        val smallestConstraint = listOfNotNull(width, height).minOrNull()
        return if (smallestConstraint != null && smallestConstraint <= THUMBNAIL_QUALITY_THRESHOLD_PX) {
            THUMBNAIL_TRANSCODE_QUALITY
        } else {
            ARTWORK_TRANSCODE_QUALITY
        }
    }

    private suspend fun resolveArtworkTargets(
        ratingKey: String,
        requestedServerId: String?,
    ): Either<MiruError, List<Pair<String?, MediaServerAdapter>>> =
        either {
            if (requestedServerId != null) {
                val targetAdapter =
                    adapterResolver.adapterForServer(requestedServerId)
                        ?: raise(MiruError.NotFound(resource = "Media server", id = requestedServerId))
                return@either listOf(requestedServerId to targetAdapter)
            }

            val targets = mutableListOf<Pair<String?, MediaServerAdapter>>()
            val seenServerIds = hashSetOf<String>()
            val seenAdapters = java.util.Collections.newSetFromMap(java.util.IdentityHashMap<MediaServerAdapter, Boolean>())
            val dbServerIds =
                libraryRepository
                    ?.findSectionKeysByRatingKey(ratingKey)
                    ?.getOrNull()
                    .orEmpty()
                    .map { it.first }
                    .distinct()
            for (dbServerId in dbServerIds) {
                val candidateAdapter = adapterResolver.adapterForServer(dbServerId) ?: continue
                if (seenServerIds.add(dbServerId)) {
                    seenAdapters += candidateAdapter
                    targets += dbServerId to candidateAdapter
                }
            }
            adapterResolver.activeServerAdapters().forEach { (sid, candidateAdapter) ->
                val normalizedSid = sid?.trim()?.takeIf { it.isNotEmpty() }
                if (normalizedSid != null) {
                    if (seenServerIds.add(normalizedSid)) {
                        seenAdapters += candidateAdapter
                        targets += normalizedSid to candidateAdapter
                    }
                } else if (seenAdapters.add(candidateAdapter)) {
                    targets += null to candidateAdapter
                }
            }
            if (targets.isEmpty()) {
                raise(
                    MiruError.UpstreamUnavailable(
                        provider = "media_server",
                        message = "No active media server adapter is configured",
                    ),
                )
            }
            targets
        }

    private fun buildMediaCacheKey(
        serverId: String?,
        ratingKey: String,
        kind: ArtworkKind,
        width: Int?,
        height: Int?,
        format: ImageOutputFormat? = null,
        version: String? = null,
    ): String {
        val scope = serverId?.let { "$it:" }.orEmpty()
        val formatSuffix = format?.let { ":f=${it.cacheKeyToken}" }.orEmpty()
        val versionSuffix = version?.let { ":v=$it" }.orEmpty()
        return "media:$scope$ratingKey:${kind.pathSegment}:w=${width ?: 0}:h=${height ?: 0}$formatSuffix$versionSuffix"
    }

    override suspend fun getUserAvatar(
        principal: MiruPrincipal,
        userId: String,
        preferredFormat: ImageOutputFormat?,
    ): Either<MiruError, CachedArtwork> =
        either {
            val trimmedUserId = userId.trim()
            ensure(trimmedUserId.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "Invalid user id",
                    fieldErrors = mapOf("id" to "must not be blank"),
                )
            }
            // An account may always read its own avatar, even before it is linked to a media user.
            if (trimmedUserId != principal.accountId) {
                ViewerIdentityResolver.requireTargetViewerAccess(principal, trimmedUserId).bind()
            }

            // A media user id serves that server's own picture; an account id serves the unified Miru avatar.
            val directUser = userRepository.findById(trimmedUserId).bind()
            if (directUser != null) {
                return@either fetchMediaUserAvatar(
                    user = directUser,
                    requestId = trimmedUserId,
                    preferredFormat = preferredFormat,
                ).bind()
            }

            val accounts = authAccountRepository ?: raise(MiruError.NotFound(resource = "User", id = trimmedUserId))
            val account =
                accounts.findById(trimmedUserId).bind()
                    ?: raise(MiruError.NotFound(resource = "User", id = trimmedUserId))
            val avatarVersion = account.avatarUpdatedAtMs
            if (avatarVersion != null) {
                val accountAvatarKey = "account-avatar:${account.id}:$avatarVersion"
                return@either coalesceInFlight(
                    key = accountAvatarKey,
                    notFoundResource = "User avatar",
                    notFoundId = trimmedUserId,
                    cacheNegativeNotFound = false,
                ) {
                    either {
                        val storedAvatar =
                            accounts.findAvatarById(account.id).bind()
                                ?: raise(MiruError.NotFound(resource = "User avatar", id = trimmedUserId))
                        tieredCache.put(
                            key = accountAvatarKey,
                            bytes = storedAvatar.bytes,
                            contentType = sanitizeImageContentType(storedAvatar.contentType),
                        )
                    }
                }.bind()
            }
            val storedAvatar =
                accounts.findAvatarById(account.id).bind()
                    ?: raise(MiruError.NotFound(resource = "User avatar", id = trimmedUserId))
            val fallbackKey = "account-avatar:${account.id}:${storedAvatar.updatedAtMs}"
            when (val existing = tieredCache.get(fallbackKey)) {
                is TieredArtworkCache.LookupOutcome.Hit -> existing.artwork
                else ->
                    tieredCache.put(
                        key = fallbackKey,
                        bytes = storedAvatar.bytes,
                        contentType = sanitizeImageContentType(storedAvatar.contentType),
                    )
            }
        }

    /**
     * Fetches the upstream avatar from a media server user's [UserRecord.thumbUrl], for importing it
     * as an account's own avatar. Applies the same SSRF and DNS-pinning protections as [getUserAvatar].
     * When the picture is larger than [preferredMaxBytes], downscales locally via [imageTranscoder]
     * (works for Jellyfin, Plex, and external avatars alike), falling back to upstream scaling when
     * local transcoding is unavailable.
     */
    override suspend fun fetchMediaUserAvatarFromSource(
        user: UserRecord,
        preferredMaxBytes: Int,
    ): Either<MiruError, CachedArtwork> =
        either {
            val original = fetchMediaUserAvatar(user = user, requestId = user.id).bind()
            if (original.bytes.size <= preferredMaxBytes) return@either original

            if (imageTranscoder.isAvailable) {
                val localScaled =
                    imageTranscoder
                        .transcode(
                            input = original.bytes,
                            maxWidth = IMPORTED_AVATAR_MAX_DIMENSION,
                            maxHeight = IMPORTED_AVATAR_MAX_DIMENSION,
                            format = ImageOutputFormat.WEBP,
                            quality = AVATAR_TRANSCODE_QUALITY,
                        ).getOrNull()
                if (localScaled != null && localScaled.bytes.size < original.bytes.size) {
                    return@either CachedArtwork(
                        bytes = localScaled.bytes,
                        contentType = localScaled.contentType,
                        etag = "\"${BoundedArtworkCache.sha256Hex(localScaled.bytes).take(32)}\"",
                        cachedAtMs = original.cachedAtMs,
                        expiresAtMs = original.expiresAtMs,
                    )
                }
            }

            fetchMediaUserAvatar(user = user, requestId = user.id, maxDimension = IMPORTED_AVATAR_MAX_DIMENSION).fold(
                ifLeft = { original },
                ifRight = { scaled -> if (scaled.bytes.size < original.bytes.size) scaled else original },
            )
        }

    private suspend fun fetchMediaUserAvatar(
        user: UserRecord,
        requestId: String,
        maxDimension: Int? = null,
        preferredFormat: ImageOutputFormat? = null,
    ): Either<MiruError, CachedArtwork> =
        either {
            val rawThumbUrl =
                user.thumbUrl?.trim()?.takeIf { it.isNotEmpty() }
                    ?: raise(MiruError.NotFound(resource = "User avatar", id = requestId))

            val userServerType =
                adapterResolver.adapterForServer(user.serverId)?.serverType?.trim()?.takeIf { it.isNotEmpty() }
            val target = validateAvatarTarget(rawThumbUrl, serverType = userServerType).bind()

            val sizeScope = maxDimension?.let { ":max=$it" }.orEmpty()
            val formatScope = preferredFormat?.let { ":f=${it.cacheKeyToken}" }.orEmpty()
            val cacheKey =
                "avatar:${user.id}$sizeScope$formatScope:${BoundedArtworkCache.sha256Hex(rawThumbUrl).take(AVATAR_CACHE_KEY_HASH_LEN)}"
            coalesceInFlight(
                key = cacheKey,
                notFoundResource = "User avatar",
                notFoundId = requestId,
            ) {
                either {
                    if (maxDimension != null) {
                        // Only the user's media server can scale its picture, fetching one hosted elsewhere (plex.tv) itself
                        val source =
                            when (target) {
                                is AvatarTarget.ServerPath -> target.path
                                is AvatarTarget.ExternalHttpsUrl -> target.url
                            }
                        val targetAdapter = adapterForUser(user, requestId).bind()
                        val artwork = targetAdapter.fetchScaledImage(source, maxDimension).bind()
                        return@either cacheUpstreamAvatar(targetAdapter, artwork, cacheKey, preferredFormat = null).bind()
                    }

                    when (target) {
                        is AvatarTarget.ServerPath -> {
                            val targetAdapter = adapterForUser(user, requestId).bind()
                            val localFormat = preferredFormat?.takeIf { imageTranscoder.isAvailable }
                            val artwork =
                                if (localFormat == null && preferredFormat == ImageOutputFormat.WEBP) {
                                    targetAdapter.fetchArtwork(
                                        path = target.path,
                                        width = null,
                                        height = null,
                                        options = ArtworkFetchOptions(preferWebp = true, quality = AVATAR_TRANSCODE_QUALITY),
                                    ).bind()
                                } else {
                                    targetAdapter.fetchArtwork(target.path).bind()
                                }
                            cacheUpstreamAvatar(targetAdapter, artwork, cacheKey, preferredFormat = localFormat).bind()
                        }

                        is AvatarTarget.ExternalHttpsUrl -> {
                            fetchExternalAvatar(
                                url = target.url,
                                userId = requestId,
                                cacheKey = cacheKey,
                                preferredFormat = preferredFormat?.takeIf { imageTranscoder.isAvailable },
                            ).bind()
                        }
                    }
                }
            }.bind()
        }

    private suspend fun adapterForUser(
        user: UserRecord,
        requestId: String,
    ): Either<MiruError, MediaServerAdapter> =
        either {
            adapterResolver.adapterForServer(user.serverId)
                ?: raise(
                    MiruError.UpstreamUnavailable(
                        provider = "media_server",
                        message = "Media server adapter is not available for user '$requestId'",
                    ),
                )
        }

    private suspend fun cacheUpstreamAvatar(
        sourceAdapter: MediaServerAdapter,
        artwork: ArtworkData,
        cacheKey: String,
        preferredFormat: ImageOutputFormat?,
    ): Either<MiruError, CachedArtwork> =
        either {
            ensure(artwork.bytes.isNotEmpty()) {
                MiruError.UpstreamUnavailable(
                    provider = sourceAdapter.serverType,
                    message = "Upstream returned empty avatar payload",
                )
            }
            ensure(artwork.bytes.size <= MAX_ARTWORK_BYTES) {
                MiruError.UpstreamUnavailable(
                    provider = sourceAdapter.serverType,
                    message = "Upstream avatar payload exceeds maximum size",
                )
            }
            val (finalBytes, finalContentType) =
                maybeTranscodeArtwork(
                    bytes = artwork.bytes,
                    contentType = sanitizeImageContentType(artwork.contentType),
                    maxWidth = IMPORTED_AVATAR_MAX_DIMENSION,
                    maxHeight = IMPORTED_AVATAR_MAX_DIMENSION,
                    format = preferredFormat,
                    quality = AVATAR_TRANSCODE_QUALITY,
                )
            tieredCache.put(key = cacheKey, bytes = finalBytes, contentType = finalContentType)
        }

    internal fun validateAvatarTarget(
        rawUrl: String,
        serverType: String? = null,
    ): Either<MiruError.ValidationError, AvatarTarget> =
        either {
            val trimmed = rawUrl.trim()
            ensure(trimmed.isNotEmpty()) { invalidAvatarTargetError("Avatar URL must not be blank") }
            ensure(!containsUnsafeChars(trimmed)) { invalidAvatarTargetError("Avatar URL contains disallowed characters") }
            ensure(!containsPathTraversal(trimmed)) { invalidAvatarTargetError("Avatar URL contains disallowed path traversal") }
            ensure(!trimmed.contains('#')) { invalidAvatarTargetError("Avatar URL must not contain fragments") }

            if (trimmed.startsWith("/")) {
                ensure(isSafeRelativeServerPath(trimmed, serverType)) {
                    invalidAvatarTargetError("Avatar path is not a safe relative path")
                }
                return@either AvatarTarget.ServerPath(trimmed)
            }

            val uri =
                Either.catch { URI(trimmed) }.getOrElse {
                    raise(invalidAvatarTargetError("Avatar URL is malformed"))
                }

            val scheme = uri.scheme?.lowercase()
            ensure(scheme == "http" || scheme == "https") {
                invalidAvatarTargetError("Avatar URL scheme is not allowed")
            }
            ensure(uri.rawUserInfo == null && uri.userInfo == null) {
                invalidAvatarTargetError("Avatar URL must not contain userinfo")
            }

            val rawAuthority = uri.rawAuthority
            ensure(!rawAuthority.isNullOrBlank() && !rawAuthority.contains('@')) {
                invalidAvatarTargetError("Avatar URL authority is invalid")
            }

            val host = uri.host?.lowercase()?.trimEnd('.')
            ensure(!host.isNullOrBlank()) {
                invalidAvatarTargetError("Avatar URL host is missing")
            }

            val origin = NormalizedOrigin(scheme = scheme, host = host, port = effectivePort(scheme, uri.port))
            if (origin in currentServerOrigins()) {
                val serverPath = uri.rawPath?.takeIf { it.isNotEmpty() } ?: "/"
                ensure(isSafeRelativeServerPath(serverPath, serverType)) {
                    invalidAvatarTargetError("Media server avatar path is not a safe relative path")
                }
                return@either AvatarTarget.ServerPath(serverPath)
            }

            ensure(scheme == "https") {
                invalidAvatarTargetError("External avatar URL must use HTTPS")
            }
            ensure(uri.port == -1 || uri.port == HTTPS_PORT) {
                invalidAvatarTargetError("External avatar URL must use port 443")
            }
            ensure(!isIpLiteral(host)) {
                invalidAvatarTargetError("External avatar host must not be an IP address")
            }
            ensure(isAllowedAvatarUrl(host = host, rawPath = uri.rawPath)) {
                invalidAvatarTargetError("External avatar host is not in the allowlist")
            }

            AvatarTarget.ExternalHttpsUrl(trimmed)
        }

    private suspend fun fetchExternalAvatar(
        url: String,
        userId: String,
        cacheKey: String,
        preferredFormat: ImageOutputFormat? = null,
    ): Either<MiruError, CachedArtwork> =
        either {
            val response = executeExternalAvatarGetWithRedirects(initialUrl = url).bind()

            val statusCode = response.statusCode
            if (statusCode == HttpStatusCode.NotFound.value) {
                raise(MiruError.NotFound(resource = "User avatar", id = userId))
            }
            if (statusCode in REDIRECT_STATUS_MIN..REDIRECT_STATUS_MAX) {
                raise(
                    MiruError.UpstreamUnavailable(
                        provider = EXTERNAL_AVATAR_PROVIDER,
                        message = "External avatar host attempted redirect (HTTP $statusCode)",
                    ),
                )
            }
            if (!HttpStatusCode.fromValue(statusCode).isSuccess()) {
                raise(
                    MiruError.UpstreamUnavailable(
                        provider = EXTERNAL_AVATAR_PROVIDER,
                        message = "External avatar host returned HTTP $statusCode",
                    ),
                )
            }

            val declaredLength = response.contentLength
            ensure(declaredLength == null || declaredLength <= MAX_ARTWORK_BYTES) {
                MiruError.UpstreamUnavailable(
                    provider = EXTERNAL_AVATAR_PROVIDER,
                    message = "External avatar payload exceeds maximum size",
                )
            }

            val bytes = response.bytes
            ensure(bytes.isNotEmpty()) {
                MiruError.UpstreamUnavailable(
                    provider = EXTERNAL_AVATAR_PROVIDER,
                    message = "External avatar host returned empty payload",
                )
            }
            ensure(bytes.size <= MAX_ARTWORK_BYTES) {
                MiruError.UpstreamUnavailable(
                    provider = EXTERNAL_AVATAR_PROVIDER,
                    message = "External avatar payload exceeds maximum size",
                )
            }

            val (finalBytes, finalContentType) =
                maybeTranscodeArtwork(
                    bytes = bytes,
                    contentType = sanitizeImageContentType(response.contentType),
                    maxWidth = IMPORTED_AVATAR_MAX_DIMENSION,
                    maxHeight = IMPORTED_AVATAR_MAX_DIMENSION,
                    format = preferredFormat,
                    quality = AVATAR_TRANSCODE_QUALITY,
                )
            tieredCache.put(key = cacheKey, bytes = finalBytes, contentType = finalContentType)
        }

    private suspend fun executeExternalAvatarGetWithRedirects(
        initialUrl: String,
    ): Either<MiruError, ExternalAvatarHttpResponse> =
        either {
            var currentUrl = initialUrl
            repeat(MAX_AVATAR_REDIRECT_HOPS) {
                val response = executeSingleExternalGet(url = currentUrl).bind()
                if (response.statusCode !in AVATAR_REDIRECT_STATUS_CODES) {
                    return@either response
                }
                currentUrl = resolveAndValidateRedirectTarget(currentUrl = currentUrl, response = response).bind()
            }
            val finalResponse = executeSingleExternalGet(url = currentUrl).bind()
            ensure(finalResponse.statusCode !in AVATAR_REDIRECT_STATUS_CODES) {
                MiruError.UpstreamUnavailable(
                    provider = EXTERNAL_AVATAR_PROVIDER,
                    message = "External avatar redirect chain exceeded $MAX_AVATAR_REDIRECT_HOPS hops",
                )
            }
            finalResponse
        }

    private suspend fun executeSingleExternalGet(
        url: String,
    ): Either<MiruError, ExternalAvatarHttpResponse> =
        either {
            val host =
                Either
                    .catch { URI(url).host?.lowercase()?.trimEnd('.') }
                    .getOrNull()
                    ?.takeIf { it.isNotEmpty() }
                    ?: raise(
                        MiruError.UpstreamUnavailable(
                            provider = EXTERNAL_AVATAR_PROVIDER,
                            message = "External avatar URL is missing a host",
                        ),
                    )
            val pinnedAddresses = IpAddressSafety.resolveAndValidatePublicIps(host = host, dnsResolver = dnsResolver).bind()
            externalAvatarFetcher.get(url = url, pinnedAddresses = pinnedAddresses).bind()
        }

    private fun resolveAndValidateRedirectTarget(
        currentUrl: String,
        response: ExternalAvatarHttpResponse,
    ): Either<MiruError.UpstreamUnavailable, String> =
        either {
            val location =
                response.locationHeader
                    ?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: raise(
                        MiruError.UpstreamUnavailable(
                            provider = EXTERNAL_AVATAR_PROVIDER,
                            message = "External avatar host returned redirect without Location header",
                        ),
                    )

            ensure(!containsPathTraversal(location)) {
                MiruError.UpstreamUnavailable(
                    provider = EXTERNAL_AVATAR_PROVIDER,
                    message = "External avatar redirect target contains disallowed path traversal",
                )
            }

            val resolvedUrl =
                Either.catch { URI(currentUrl).resolve(location).toString() }.getOrElse { e ->
                    raise(
                        MiruError.UpstreamUnavailable(
                            provider = EXTERNAL_AVATAR_PROVIDER,
                            message = "External avatar host returned malformed redirect Location",
                            cause = e,
                        ),
                    )
                }

            val validatedTarget =
                validateAvatarTarget(resolvedUrl).getOrElse { validationError ->
                    val detail = validationError.fieldErrors["thumbUrl"] ?: validationError.message
                    raise(
                        MiruError.UpstreamUnavailable(
                            provider = EXTERNAL_AVATAR_PROVIDER,
                            message = "External avatar redirect target blocked: $detail",
                        ),
                    )
                }

            val externalTarget =
                validatedTarget as? AvatarTarget.ExternalHttpsUrl
                    ?: raise(
                        MiruError.UpstreamUnavailable(
                            provider = EXTERNAL_AVATAR_PROVIDER,
                            message = "External avatar redirect target must be an allowlisted HTTPS URL",
                        ),
                    )

            externalTarget.url
        }

    private fun validateMediaArtworkRequest(
        ratingKey: String,
        width: Int?,
        height: Int?,
        version: String? = null,
    ): Either<MiruError.ValidationError, Unit> =
        either {
            val errors = linkedMapOf<String, String>()
            if (!MediaRatingKey.isValid(ratingKey)) {
                errors["ratingKey"] = MediaRatingKey.VALIDATION_HINT
            }
            if (width != null && width !in 1..MAX_ARTWORK_DIMENSION) {
                errors["w"] = "must be between 1 and $MAX_ARTWORK_DIMENSION"
            }
            if (height != null && height !in 1..MAX_ARTWORK_DIMENSION) {
                errors["h"] = "must be between 1 and $MAX_ARTWORK_DIMENSION"
            }
            if (version != null && !VERSION_TAG_REGEX.matches(version)) {
                errors["v"] = "must match ^[A-Za-z0-9_-]{1,32}$"
            }
            ensure(errors.isEmpty()) {
                MiruError.ValidationError(
                    message = "Invalid artwork request parameters",
                    fieldErrors = errors,
                )
            }
        }

    private fun isAllowedAvatarUrl(
        host: String,
        rawPath: String?,
    ): Boolean {
        if (isAllowedAvatarHost(host)) return true
        if (!gravatarPhotonFallbackEnabled) return false
        return host in GRAVATAR_PHOTON_HOSTS &&
            rawPath != null &&
            rawPath.startsWith(PHOTON_PLEX_AVATAR_PREFIX) &&
            !rawPath.contains("//")
    }

    private fun isAllowedAvatarHost(host: String): Boolean {
        if (!HOSTNAME_REGEX.matches(host)) return false
        return host in normalizedAllowedHosts ||
            normalizedAllowedHosts.any { allowed -> host.endsWith(".$allowed") }
    }

    private fun isSafeRelativeServerPath(
        path: String,
        serverType: String? = null,
    ): Boolean {
        if (!path.startsWith("/") || path.startsWith("//")) {
            return false
        }
        val lowered = path.lowercase()
        val hasDisallowedDelimiter =
            path.contains("://") ||
                path.contains('?') ||
                path.contains('@') ||
                lowered.contains("%2f") ||
                lowered.contains("%5c")
        if (hasDisallowedDelimiter) {
            return false
        }
        return isAllowedRelativeServerImagePath(path, serverType)
    }

    private fun isAllowedRelativeServerImagePath(
        path: String,
        serverType: String?,
    ): Boolean {
        val normalizedType = serverType?.trim()?.takeIf { it.isNotEmpty() }
        if (normalizedType != null) {
            adapterResolver.providerForType(normalizedType)?.let { provider ->
                return provider.isAllowedRelativeAvatarPath(path)
            }
        }
        return MediaServerProviderCatalog.isAllowedRelativeAvatarPath(path = path, serverType = normalizedType)
    }

    private fun containsUnsafeChars(value: String): Boolean =
        value.contains('\\') ||
            value.any { ch -> ch.code <= ASCII_SPACE || ch.code == ASCII_DEL }

    private fun containsPathTraversal(value: String): Boolean {
        val lowered = value.lowercase()
        return value.contains("..") ||
            lowered.contains("%2e%2e") ||
            lowered.contains(".%2e") ||
            lowered.contains("%2e.")
    }

    private fun isIpLiteral(host: String): Boolean =
        host.startsWith("[") ||
            host.contains(':') ||
            IPV4_REGEX.matches(host) ||
            host.all { it.isDigit() } ||
            host.startsWith("0x")

    private fun invalidAvatarTargetError(reason: String): MiruError.ValidationError =
        MiruError.ValidationError(
            message = "Invalid avatar URL",
            fieldErrors = mapOf("thumbUrl" to reason),
        )

    private data class NormalizedOrigin(
        val scheme: String,
        val host: String,
        val port: Int,
    )

    private fun parseOrigin(rawUrl: String): NormalizedOrigin? =
        runCatching {
            val uri = URI(rawUrl)
            val scheme = uri.scheme?.lowercase() ?: return null
            val host = uri.host?.lowercase()?.trimEnd('.') ?: return null
            NormalizedOrigin(scheme = scheme, host = host, port = effectivePort(scheme, uri.port))
        }.getOrNull()

    private fun effectivePort(
        scheme: String,
        port: Int,
    ): Int =
        when {
            port > 0 -> port
            scheme == "http" -> HTTP_DEFAULT_PORT
            scheme == "https" -> HTTPS_DEFAULT_PORT
            else -> -1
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

        private const val EXTERNAL_AVATAR_PROVIDER = "avatar"
        private const val HTTPS_PORT = 443
        private val NON_RESIZABLE_UPSTREAM_STATUS_REGEX = Regex("""\bHTTP (?:429|5\d\d)\b""")
        private val VERSION_TAG_REGEX = Regex("^[A-Za-z0-9_-]{1,32}$")
        private val IPV4_REGEX = Regex("""^\d{1,3}(\.\d{1,3}){3}$""")
        private val HOSTNAME_REGEX = Regex("^[a-z0-9]([a-z0-9-]*[a-z0-9])?(\\.[a-z0-9]([a-z0-9-]*[a-z0-9])?)*$")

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
