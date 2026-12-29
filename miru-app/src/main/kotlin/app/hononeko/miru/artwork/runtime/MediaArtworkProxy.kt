package app.hononeko.miru.artwork.runtime

import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.ArtworkFetchOptions
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.artwork.ArtworkKind
import app.hononeko.miru.artwork.BoundedArtworkCache
import app.hononeko.miru.artwork.CachedArtwork
import app.hononeko.miru.artwork.ImageOutputFormat
import app.hononeko.miru.artwork.ImageTranscoder
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.MediaRatingKey
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamFailureReason
import app.hononeko.miru.persistence.repository.LibraryAccessRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.access.MediaSectionAccessChecker
import app.hononeko.miru.persistence.repository.resolveOptionalServerId
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import java.util.Collections
import java.util.IdentityHashMap

private const val MAX_ARTWORK_DIMENSION = 2_000
private const val MAX_ARTWORK_BYTES = 8 * 1024 * 1024
private const val ORIGINAL_CACHE_MAX_MIB = 16
private const val ORIGINAL_CACHE_TTL_MS = 5L * 60L * 1_000L
private const val THUMBNAIL_QUALITY_THRESHOLD_PX = 320
private const val THUMBNAIL_TRANSCODE_QUALITY = 78
private const val ARTWORK_TRANSCODE_QUALITY = 82

/**
 * Proxies media thumbnails and backdrops with RBAC enforcement, canonical dimension bucketing,
 * tiered caching, supervised singleflight coalescing, and bounded source-original reuse across
 * requested width buckets and output formats when local transcoding is enabled.
 */
internal class MediaArtworkProxy(
    private val adapterResolver: ServerAdapterResolver,
    private val libraryRepository: LibraryAccessRepository?,
    private val sectionAccessChecker: MediaSectionAccessChecker,
    private val mediaServerRepository: MediaServerRepository?,
    private val imageTranscoder: ImageTranscoder,
    private val tieredCache: TieredArtworkCache,
    private val singleflight: ArtworkSingleflight,
    private val originalCache: BoundedArtworkCache = defaultOriginalCache(),
) {
    suspend fun getMediaArtwork(
        principal: MiruPrincipal,
        ratingKey: String,
        kind: ArtworkKind,
        width: Int? = null,
        height: Int? = null,
        serverId: String? = null,
        preferredFormat: ImageOutputFormat? = null,
        version: String? = null,
    ): Either<MiruError, CachedArtwork> =
        either {
            val normalizedVersion = version?.trim()?.takeIf { it.isNotEmpty() }
            validateMediaArtworkRequest(
                ratingKey = ratingKey,
                width = width,
                height = height,
                version = normalizedVersion,
            ).bind()
            val bucketW = ArtworkProxyService.bucketDimension(width)
            val bucketH = ArtworkProxyService.bucketDimension(height)
            val normalizedServerId = mediaServerRepository.resolveOptionalServerId(serverId).bind()
            val localFormat = preferredFormat?.takeIf { imageTranscoder.isAvailable }
            sectionAccessChecker
                .requireAccessForRatingKey(principal = principal, ratingKey = ratingKey, serverId = normalizedServerId)
                .bind()

            checkFastWarmHit(
                principal = principal,
                normalizedServerId = normalizedServerId,
                ratingKey = ratingKey,
                kind = kind,
                bucketW = bucketW,
                bucketH = bucketH,
                preferredFormat = preferredFormat,
                normalizedVersion = normalizedVersion,
            )?.let { return@either it.bind() }

            val targetServers = resolveArtworkTargets(ratingKey = ratingKey, requestedServerId = normalizedServerId).bind()
            val hasMultipleTargets = targetServers.size > 1
            if (normalizedServerId != null || (principal.isAdmin() && !hasMultipleTargets)) {
                val cachePrefix = normalizedServerId ?: targetServers.singleOrNull()?.first
                val primaryCacheKey =
                    buildMediaCacheKey(cachePrefix, ratingKey, kind, bucketW, bucketH, preferredFormat, normalizedVersion)
                checkL1Outcome(primaryCacheKey, ratingKey)?.let { return@either it.bind() }
            }

            fetchAcrossTargets(
                principal = principal,
                targetServers = targetServers,
                normalizedServerId = normalizedServerId,
                ratingKey = ratingKey,
                kind = kind,
                bucketW = bucketW,
                bucketH = bucketH,
                localFormat = localFormat,
                preferredFormat = preferredFormat,
                normalizedVersion = normalizedVersion,
            ).bind()
        }

    internal val originalCacheMaxBytes: Long
        get() = originalCache.maxBytes

    internal val originalCacheEntryCount: Int
        get() = originalCache.entryCount()

    fun clearOriginals() {
        originalCache.clear()
    }

    private suspend fun checkFastWarmHit(
        principal: MiruPrincipal,
        normalizedServerId: String?,
        ratingKey: String,
        kind: ArtworkKind,
        bucketW: Int?,
        bucketH: Int?,
        preferredFormat: ImageOutputFormat?,
        normalizedVersion: String?,
    ): Either<MiruError, CachedArtwork>? {
        if (normalizedServerId != null) {
            val key =
                buildMediaCacheKey(normalizedServerId, ratingKey, kind, bucketW, bucketH, preferredFormat, normalizedVersion)
            return checkL1Outcome(key, ratingKey)
        }

        val activeServers = adapterResolver.activeServerAdapters()
        if (activeServers.isEmpty()) return null
        if (activeServers.size == 1) {
            val singleServerId = activeServers.single().first?.trim()?.takeIf { it.isNotEmpty() } ?: return null
            if (!principal.isAdmin() &&
                sectionAccessChecker.requireAccessForRatingKey(principal, ratingKey, singleServerId).isLeft()
            ) {
                return null
            }
            val key = buildMediaCacheKey(singleServerId, ratingKey, kind, bucketW, bucketH, preferredFormat, normalizedVersion)
            return checkL1Outcome(key, ratingKey)
        }

        return checkMultiServerFastWarmHit(
            principal = principal,
            activeServers = activeServers,
            ratingKey = ratingKey,
            kind = kind,
            bucketW = bucketW,
            bucketH = bucketH,
            preferredFormat = preferredFormat,
            normalizedVersion = normalizedVersion,
        )
    }

    private suspend fun checkMultiServerFastWarmHit(
        principal: MiruPrincipal,
        activeServers: List<Pair<String?, MediaServerAdapter>>,
        ratingKey: String,
        kind: ArtworkKind,
        bucketW: Int?,
        bucketH: Int?,
        preferredFormat: ImageOutputFormat?,
        normalizedVersion: String?,
    ): Either<MiruError, CachedArtwork>? {
        if (tieredCache.l1.entryCount() == 0) return null

        val activeServerIds = activeServers.mapNotNull { it.first?.trim()?.takeIf(String::isNotEmpty) }.distinct()
        val activeServerIdSet = activeServerIds.toHashSet()
        val activeKnownOwners = resolveKnownServerIds(ratingKey).filter { it in activeServerIdSet }

        if (activeKnownOwners.isNotEmpty()) {
            val uniqueOwner =
                resolveUniqueOwnerForPrincipal(
                    principal = principal,
                    ratingKey = ratingKey,
                    activeKnownOwners = activeKnownOwners,
                ) ?: return null
            val key = buildMediaCacheKey(uniqueOwner, ratingKey, kind, bucketW, bucketH, preferredFormat, normalizedVersion)
            return checkL1PositiveHit(key)
        }

        val allActiveServersNamed = activeServers.all { !it.first.isNullOrBlank() }
        if (!allActiveServersNamed) return null

        return probeUniqueL1MultiServerHit(
            principal = principal,
            activeServerIds = activeServerIds,
            ratingKey = ratingKey,
            kind = kind,
            bucketW = bucketW,
            bucketH = bucketH,
            preferredFormat = preferredFormat,
            normalizedVersion = normalizedVersion,
        )
    }

    private suspend fun resolveUniqueOwnerForPrincipal(
        principal: MiruPrincipal,
        ratingKey: String,
        activeKnownOwners: List<String>,
    ): String? {
        if (principal.isAdmin()) {
            return activeKnownOwners.singleOrNull()
        }
        return activeKnownOwners.singleOrNull { sid ->
            sectionAccessChecker.requireAccessForRatingKey(principal, ratingKey, sid).isRight()
        }
    }

    private suspend fun probeUniqueL1MultiServerHit(
        principal: MiruPrincipal,
        activeServerIds: List<String>,
        ratingKey: String,
        kind: ArtworkKind,
        bucketW: Int?,
        bucketH: Int?,
        preferredFormat: ImageOutputFormat?,
        normalizedVersion: String?,
    ): Either<MiruError, CachedArtwork>? {
        var matchedServerId: String? = null
        var matchedArtwork: CachedArtwork? = null
        for (sid in activeServerIds) {
            val key = buildMediaCacheKey(sid, ratingKey, kind, bucketW, bucketH, preferredFormat, normalizedVersion)
            when (val outcome = tieredCache.peekL1Only(key)) {
                is TieredArtworkCache.LookupOutcome.Hit -> {
                    if (matchedServerId != null) return null
                    matchedServerId = sid
                    matchedArtwork = outcome.artwork
                }
                TieredArtworkCache.LookupOutcome.NegativeHit -> Unit
                TieredArtworkCache.LookupOutcome.Miss -> return null
            }
        }
        val uniqueServerId = matchedServerId ?: return null
        val artwork = matchedArtwork ?: return null
        if (!principal.isAdmin() &&
            sectionAccessChecker.requireAccessForRatingKey(principal, ratingKey, uniqueServerId).isLeft()
        ) {
            return null
        }
        tieredCache.recordL1Hit()
        return Either.Right(artwork)
    }

    private fun checkL1PositiveHit(cacheKey: String): Either<MiruError, CachedArtwork>? =
        when (val l1 = tieredCache.peekL1Only(cacheKey)) {
            is TieredArtworkCache.LookupOutcome.Hit -> {
                tieredCache.recordL1Hit()
                Either.Right(l1.artwork)
            }
            TieredArtworkCache.LookupOutcome.NegativeHit,
            TieredArtworkCache.LookupOutcome.Miss,
            -> null
        }

    private suspend fun resolveKnownServerIds(ratingKey: String): List<String> {
        val fromChecker = sectionAccessChecker.findKnownServerIdsForRatingKey(ratingKey).getOrNull()
        if (fromChecker != null) {
            return fromChecker.toList()
        }
        return libraryRepository
            ?.findSectionKeysByRatingKey(ratingKey)
            ?.getOrNull()
            .orEmpty()
            .map { it.first }
            .distinct()
    }

    private fun checkL1Outcome(
        cacheKey: String,
        ratingKey: String,
    ): Either<MiruError, CachedArtwork>? =
        when (val l1 = tieredCache.getL1Only(cacheKey)) {
            is TieredArtworkCache.LookupOutcome.Hit -> Either.Right(l1.artwork)
            TieredArtworkCache.LookupOutcome.NegativeHit ->
                Either.Left(MiruError.NotFound(resource = "Artwork", id = ratingKey))
            TieredArtworkCache.LookupOutcome.Miss -> null
        }

    private suspend fun fetchAcrossTargets(
        principal: MiruPrincipal,
        targetServers: List<Pair<String?, MediaServerAdapter>>,
        normalizedServerId: String?,
        ratingKey: String,
        kind: ArtworkKind,
        bucketW: Int?,
        bucketH: Int?,
        localFormat: ImageOutputFormat?,
        preferredFormat: ImageOutputFormat?,
        normalizedVersion: String?,
    ): Either<MiruError, CachedArtwork> =
        either {
            val hasMultipleTargets = targetServers.size > 1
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
                val originalKey = buildOriginalCacheKey(cacheScope, ratingKey, kind, normalizedVersion)
                val fetched =
                    singleflight.coalesceCached(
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
                                    originalKey = originalKey,
                                    width = bucketW,
                                    height = bucketH,
                                    localFormat = localFormat,
                                    preferredFormat = preferredFormat,
                                    quality = quality,
                                ).bind()
                            val (finalBytes, finalContentType) =
                                maybeTranscodeArtwork(
                                    bytes = artwork.bytes,
                                    contentType = ArtworkProxyService.sanitizeImageContentType(artwork.contentType),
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
            raise(lastError ?: MiruError.NotFound(resource = "Artwork", id = ratingKey))
        }

    private suspend fun fetchUpstreamMediaArtwork(
        targetAdapter: MediaServerAdapter,
        artworkPath: String,
        originalKey: String,
        width: Int?,
        height: Int?,
        localFormat: ImageOutputFormat?,
        preferredFormat: ImageOutputFormat?,
        quality: Int,
    ): Either<MiruError, ArtworkData> =
        either {
            val raw =
                if (localFormat != null) {
                    val originalResult = fetchOrReuseOriginal(targetAdapter, artworkPath, originalKey)
                    val shouldRetryResized =
                        originalResult.isLeft { err ->
                            err is MiruError.UpstreamUnavailable && err.isResizableFallbackCandidate
                        } &&
                            (width != null || height != null) &&
                            targetAdapter.imageScaling != null
                    if (shouldRetryResized) {
                        validateUpstreamPayload(
                            provider = targetAdapter.serverType,
                            raw = targetAdapter.fetchArtwork(artworkPath, width = width, height = height).bind(),
                        ).bind()
                    } else {
                        originalResult.bind()
                    }
                } else {
                    validateUpstreamPayload(
                        provider = targetAdapter.serverType,
                        raw =
                            fetchUpstreamWithOptionalWebp(
                                targetAdapter = targetAdapter,
                                artworkPath = artworkPath,
                                width = width,
                                height = height,
                                preferredFormat = preferredFormat,
                                quality = quality,
                            ).bind(),
                    ).bind()
                }
            raw
        }

    private suspend fun fetchOrReuseOriginal(
        targetAdapter: MediaServerAdapter,
        artworkPath: String,
        originalKey: String,
    ): Either<MiruError, ArtworkData> {
        originalCache.get(originalKey)?.let { cached ->
            return Either.Right(ArtworkData(bytes = cached.bytes, contentType = cached.contentType))
        }
        return singleflight.coalesceOriginal(originalKey) {
            originalCache.get(originalKey)?.let { cached ->
                return@coalesceOriginal Either.Right(ArtworkData(bytes = cached.bytes, contentType = cached.contentType))
            }
            either {
                val raw = targetAdapter.fetchArtwork(artworkPath, width = null, height = null).bind()
                val validated = validateUpstreamPayload(provider = targetAdapter.serverType, raw = raw).bind()
                originalCache.put(
                    key = originalKey,
                    bytes = validated.bytes,
                    contentType = ArtworkProxyService.sanitizeImageContentType(validated.contentType),
                )
                validated
            }
        }
    }

    private fun validateUpstreamPayload(
        provider: String,
        raw: ArtworkData,
    ): Either<MiruError, ArtworkData> =
        either {
            ensure(raw.bytes.isNotEmpty()) {
                MiruError.UpstreamUnavailable(
                    provider = provider,
                    message = "Upstream returned empty artwork payload",
                    reason = UpstreamFailureReason.INVALID_RESPONSE,
                )
            }
            ensure(raw.bytes.size <= MAX_ARTWORK_BYTES) {
                MiruError.UpstreamUnavailable(
                    provider = provider,
                    message = "Upstream artwork payload exceeds maximum size",
                    reason = UpstreamFailureReason.PAYLOAD_TOO_LARGE,
                )
            }
            raw
        }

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
            val seenAdapters = Collections.newSetFromMap(IdentityHashMap<MediaServerAdapter, Boolean>())
            val dbServerIds = resolveKnownServerIds(ratingKey)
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
                        reason = UpstreamFailureReason.NOT_CONFIGURED,
                    ),
                )
            }
            targets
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

    private fun buildOriginalCacheKey(
        serverId: String?,
        ratingKey: String,
        kind: ArtworkKind,
        version: String?,
    ): String {
        val scope = serverId?.let { "$it:" }.orEmpty()
        val versionSuffix = version?.let { ":v=$it" }.orEmpty()
        return "orig:$scope$ratingKey:${kind.pathSegment}$versionSuffix"
    }

    companion object {
        private val VERSION_TAG_REGEX = Regex("^[A-Za-z0-9_-]{1,32}$")

        fun defaultOriginalCache(maxMegabytes: Int = ORIGINAL_CACHE_MAX_MIB): BoundedArtworkCache {
            val effectiveMegabytes = maxMegabytes.coerceIn(0, ORIGINAL_CACHE_MAX_MIB)
            val maxBytes = BoundedArtworkCache.megabytes(effectiveMegabytes)
            return BoundedArtworkCache(
                maxBytes = maxBytes,
                ttlMs = ORIGINAL_CACHE_TTL_MS,
                maxEntryBytes = minOf(MAX_ARTWORK_BYTES.toLong(), maxBytes),
                negativeTtlMs = 0L,
                maxNegativeEntries = 0,
            )
        }
    }
}
