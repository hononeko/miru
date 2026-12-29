package app.hononeko.miru.artwork.runtime

import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.ArtworkFetchOptions
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.adapter.http.HardenedHttpClientFactory
import app.hononeko.miru.artwork.BoundedArtworkCache
import app.hononeko.miru.artwork.CachedArtwork
import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.artwork.ImageOutputFormat
import app.hononeko.miru.artwork.ImageTranscoder
import app.hononeko.miru.artwork.IpAddressSafety
import app.hononeko.miru.artwork.SystemDnsResolver
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.OutboundIpPolicy
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamFailureReason
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.AuthAccountRepository
import app.hononeko.miru.persistence.repository.UserRepository
import app.hononeko.miru.identity.ViewerIdentityResolver
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpTimeout
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess

private const val DEFAULT_AVATAR_REQUEST_TIMEOUT_MS = 10_000L
private const val DEFAULT_AVATAR_CONNECT_TIMEOUT_MS = 5_000L
private const val MAX_AVATAR_PAYLOAD_BYTES = 8 * 1024 * 1024
private const val AVATAR_CACHE_KEY_HASH_LEN = 16
private const val IMPORTED_AVATAR_MAX_DIMENSION = 256
private const val AVATAR_TRANSCODE_QUALITY = 80
private const val REDIRECT_STATUS_MIN = 300
private const val REDIRECT_STATUS_MAX = 399
private const val MAX_AVATAR_REDIRECT_HOPS = 3
private const val EXTERNAL_AVATAR_PROVIDER = "avatar"

private val AVATAR_REDIRECT_STATUS_CODES =
    setOf(
        HttpStatusCode.MovedPermanently.value,
        HttpStatusCode.Found.value,
        HttpStatusCode.SeeOther.value,
        HttpStatusCode.TemporaryRedirect.value,
        HttpStatusCode.PermanentRedirect.value,
    )

fun createAvatarHttpClient(
    engine: HttpClientEngine? = null,
    dnsResolver: DnsResolver = SystemDnsResolver,
    policy: OutboundIpPolicy = OutboundIpPolicy.PUBLIC_ONLY,
    requestTimeoutMs: Long = DEFAULT_AVATAR_REQUEST_TIMEOUT_MS,
    connectTimeoutMs: Long = DEFAULT_AVATAR_CONNECT_TIMEOUT_MS,
): HttpClient =
    HardenedHttpClientFactory.createKtorClient(
        engine = engine,
        policy = policy,
        dnsResolver = dnsResolver,
        targetLabel = "External avatar host",
        fieldName = "url",
        provider = EXTERNAL_AVATAR_PROVIDER,
        connectTimeoutMs = connectTimeoutMs,
        readTimeoutMs = requestTimeoutMs,
        writeTimeoutMs = requestTimeoutMs,
    ) {
        expectSuccess = false
        followRedirects = false
        install(HttpTimeout) {
            requestTimeoutMillis = requestTimeoutMs
            connectTimeoutMillis = connectTimeoutMs
        }
    }

/**
 * Proxies Miru account avatars and media-server user avatars (from either the configured
 * [MediaServerAdapter] or an SSRF-allowlisted external HTTPS host with DNS pinning), with
 * local transcoding, tiered caching, and supervised singleflight coalescing.
 */
internal class AvatarProxy(
    private val adapterResolver: ServerAdapterResolver,
    private val userRepository: UserRepository,
    private val authAccountRepository: AuthAccountRepository?,
    private val dnsResolver: DnsResolver,
    private val externalAvatarFetcher: ExternalAvatarFetcher,
    private val imageTranscoder: ImageTranscoder,
    private val tieredCache: TieredArtworkCache,
    private val singleflight: ArtworkSingleflight,
    private val urlPolicy: AvatarUrlPolicy,
) {
    suspend fun getUserAvatar(
        principal: MiruPrincipal,
        userId: String,
        preferredFormat: ImageOutputFormat? = null,
    ): Either<MiruError, CachedArtwork> =
        either {
            val trimmedUserId = userId.trim()
            ensure(trimmedUserId.isNotEmpty()) {
                MiruError.ValidationError(
                    message = "Invalid user id",
                    fieldErrors = mapOf("id" to "must not be blank"),
                )
            }
            if (trimmedUserId != principal.accountId) {
                ViewerIdentityResolver.requireTargetViewerAccess(principal, trimmedUserId).bind()
            }

            val directUser = userRepository.findById(trimmedUserId).bind()
            if (directUser != null) {
                return@either fetchMediaUserAvatar(
                    user = directUser,
                    requestId = trimmedUserId,
                    preferredFormat = preferredFormat,
                ).bind()
            }

            fetchAccountAvatar(trimmedUserId).bind()
        }

    suspend fun fetchMediaUserAvatarFromSource(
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

    private suspend fun fetchAccountAvatar(trimmedUserId: String): Either<MiruError, CachedArtwork> =
        either {
            val accounts = authAccountRepository ?: raise(MiruError.NotFound(resource = "User", id = trimmedUserId))
            val account =
                accounts.findById(trimmedUserId).bind()
                    ?: raise(MiruError.NotFound(resource = "User", id = trimmedUserId))
            val avatarVersion = account.avatarUpdatedAtMs
            if (avatarVersion != null) {
                val accountAvatarKey = "account-avatar:${account.id}:$avatarVersion"
                return@either singleflight.coalesceCached(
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
                            contentType = ArtworkProxyService.sanitizeImageContentType(storedAvatar.contentType),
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
                        contentType = ArtworkProxyService.sanitizeImageContentType(storedAvatar.contentType),
                    )
            }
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
            val target = urlPolicy.validateAvatarTarget(rawThumbUrl, serverType = userServerType).bind()

            val sizeScope = maxDimension?.let { ":max=$it" }.orEmpty()
            val formatScope = preferredFormat?.let { ":f=${it.cacheKeyToken}" }.orEmpty()
            val cacheKey =
                "avatar:${user.id}$sizeScope$formatScope:${BoundedArtworkCache.sha256Hex(rawThumbUrl).take(AVATAR_CACHE_KEY_HASH_LEN)}"
            singleflight.coalesceCached(
                key = cacheKey,
                notFoundResource = "User avatar",
                notFoundId = requestId,
            ) {
                either {
                    if (maxDimension != null) {
                        val source =
                            when (target) {
                                is AvatarTarget.ServerPath -> target.path
                                is AvatarTarget.ExternalHttpsUrl -> target.url
                            }
                        val targetAdapter = adapterForUser(user, requestId).bind()
                        val scaling =
                            targetAdapter.imageScaling
                                ?: raise(
                                    MiruError.UpstreamUnavailable(
                                        provider = targetAdapter.serverType,
                                        message = "This media server cannot scale images on request",
                                        reason = UpstreamFailureReason.UNSUPPORTED_CAPABILITY,
                                    ),
                                )
                        val artwork = scaling.fetchScaledImage(source, maxDimension).bind()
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
                        reason = UpstreamFailureReason.NOT_CONFIGURED,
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
                    reason = UpstreamFailureReason.INVALID_RESPONSE,
                )
            }
            ensure(artwork.bytes.size <= MAX_AVATAR_PAYLOAD_BYTES) {
                MiruError.UpstreamUnavailable(
                    provider = sourceAdapter.serverType,
                    message = "Upstream avatar payload exceeds maximum size",
                    reason = UpstreamFailureReason.PAYLOAD_TOO_LARGE,
                )
            }
            val (finalBytes, finalContentType) =
                maybeTranscodeAvatar(
                    bytes = artwork.bytes,
                    contentType = ArtworkProxyService.sanitizeImageContentType(artwork.contentType),
                    format = preferredFormat,
                )
            tieredCache.put(key = cacheKey, bytes = finalBytes, contentType = finalContentType)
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
                        httpStatusCode = statusCode,
                    ),
                )
            }
            if (!HttpStatusCode.fromValue(statusCode).isSuccess()) {
                raise(
                    MiruError.UpstreamUnavailable(
                        provider = EXTERNAL_AVATAR_PROVIDER,
                        message = "External avatar host returned HTTP $statusCode",
                        httpStatusCode = statusCode,
                    ),
                )
            }

            val declaredLength = response.contentLength
            ensure(declaredLength == null || declaredLength <= MAX_AVATAR_PAYLOAD_BYTES) {
                MiruError.UpstreamUnavailable(
                    provider = EXTERNAL_AVATAR_PROVIDER,
                    message = "External avatar payload exceeds maximum size",
                    reason = UpstreamFailureReason.PAYLOAD_TOO_LARGE,
                )
            }

            val bytes = response.bytes
            ensure(bytes.isNotEmpty()) {
                MiruError.UpstreamUnavailable(
                    provider = EXTERNAL_AVATAR_PROVIDER,
                    message = "External avatar host returned empty payload",
                    reason = UpstreamFailureReason.INVALID_RESPONSE,
                )
            }
            ensure(bytes.size <= MAX_AVATAR_PAYLOAD_BYTES) {
                MiruError.UpstreamUnavailable(
                    provider = EXTERNAL_AVATAR_PROVIDER,
                    message = "External avatar payload exceeds maximum size",
                    reason = UpstreamFailureReason.PAYLOAD_TOO_LARGE,
                )
            }

            val (finalBytes, finalContentType) =
                maybeTranscodeAvatar(
                    bytes = bytes,
                    contentType = ArtworkProxyService.sanitizeImageContentType(response.contentType),
                    format = preferredFormat,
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
                currentUrl = urlPolicy.resolveAndValidateRedirectTarget(currentUrl = currentUrl, response = response).bind()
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
            val host = urlPolicy.extractHost(url).bind()
            val pinnedAddresses = IpAddressSafety.resolveAndValidatePublicIps(host = host, dnsResolver = dnsResolver).bind()
            externalAvatarFetcher.get(url = url, pinnedAddresses = pinnedAddresses).bind()
        }

    private suspend fun maybeTranscodeAvatar(
        bytes: ByteArray,
        contentType: String,
        format: ImageOutputFormat?,
    ): Pair<ByteArray, String> {
        if (format == null || !imageTranscoder.isAvailable) {
            return bytes to contentType
        }
        return imageTranscoder
            .transcode(
                input = bytes,
                maxWidth = IMPORTED_AVATAR_MAX_DIMENSION,
                maxHeight = IMPORTED_AVATAR_MAX_DIMENSION,
                format = format,
                quality = AVATAR_TRANSCODE_QUALITY,
            ).fold(
                ifLeft = { bytes to contentType },
                ifRight = { transcoded -> transcoded.bytes to transcoded.contentType },
            )
    }
}
