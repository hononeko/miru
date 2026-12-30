package app.hononeko.miru.adapter.silo

import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.domain.BoundedTtlCache
import app.hononeko.miru.domain.deriveSiloSeriesId
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.raise.either
import io.ktor.http.HttpStatusCode
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

internal const val SILO_ITEM_POSTERS_PREFIX = "/api/v2/item-posters/"
internal const val MAX_SIGNED_POSTER_CACHE_ENTRIES = 4_096
internal const val SIGNED_POSTER_CACHE_TTL_MS = 15L * 60L * 1_000L

/**
 * Bounded-TTL LRU cache of Silo `contentId -> validated relative poster path` entries paired with
 * self-healing refresh-and-retry helpers for unsigned synthetic paths and expired signed URLs.
 *
 * Uses [BoundedTtlCache] generation guards so invalidation on signature expiry (`401`/`403`/`404`/
 * `410`) or [clear] prevents stale in-flight responses from repopulating expired paths.
 */
internal class SiloSignedPosterCache(
    maxEntries: Int = MAX_SIGNED_POSTER_CACHE_ENTRIES,
    ttlMs: Long = SIGNED_POSTER_CACHE_TTL_MS,
    clockMs: () -> Long = System::currentTimeMillis,
) {
    private data class ResolvedPoster(
        val path: String,
        val parentSeriesId: String?,
        val expectedGeneration: Long,
    )

    private val cache =
        BoundedTtlCache<String, String>(
            maxEntries = maxEntries,
            defaultTtlMs = ttlMs,
            clock = clockMs,
        )

    fun currentGeneration(): Long = cache.currentGeneration()

    fun size(): Int = cache.size()

    fun clear() {
        cache.clear()
    }

    fun putIfSafe(
        contentId: String,
        rawPath: String?,
        expectedGeneration: Long,
    ) {
        val normalizedId = contentId.trim().takeIf { it.isNotEmpty() } ?: return
        val sanitized = sanitizeRelativePosterPath(rawPath) ?: return
        val validated = validateSiloArtworkPath(sanitized).getOrNull() ?: return
        if (extractUnsignedPosterContentId(validated) != null) return
        cache.putIfGeneration(expectedGeneration, normalizedId, validated)
    }

    suspend fun fetchPoster(
        requestedPath: String,
        acceptHeader: String,
        fetchCatalogItem: suspend (contentId: String) -> Either<MiruError, SiloAdminCatalogItemDto?>,
        fetchBytes: suspend (path: String, acceptHeader: String) -> Either<MiruError, ArtworkData>,
    ): Either<MiruError, ArtworkData> {
        val syntheticContentId = extractUnsignedPosterContentId(requestedPath)
        return if (syntheticContentId != null) {
            fetchSyntheticPoster(requestedPath, syntheticContentId, acceptHeader, fetchCatalogItem, fetchBytes)
        } else {
            fetchSignedPosterWithRefresh(requestedPath, acceptHeader, fetchCatalogItem, fetchBytes)
        }
    }

    private suspend fun fetchSyntheticPoster(
        requestedPath: String,
        contentId: String,
        acceptHeader: String,
        fetchCatalogItem: suspend (contentId: String) -> Either<MiruError, SiloAdminCatalogItemDto?>,
        fetchBytes: suspend (path: String, acceptHeader: String) -> Either<MiruError, ArtworkData>,
    ): Either<MiruError, ArtworkData> =
        either {
            val cachedPath = cache.get(contentId)
            if (cachedPath != null) {
                when (val cachedAttempt = fetchBytes(cachedPath, acceptHeader)) {
                    is Either.Right -> return@either cachedAttempt.value
                    is Either.Left -> {
                        if (!isRefreshableSignedPosterError(cachedAttempt.value)) {
                            raise(cachedAttempt.value)
                        }
                        cache.invalidateKey(contentId)
                        val refreshed =
                            resolveFreshPosterPath(contentId, fetchCatalogItem).bind()
                                ?: raise(MiruError.NotFound(resource = "Artwork", id = requestedPath))
                        if (refreshed.path != cachedPath) {
                            return@either fetchAndCacheResolvedPoster(contentId, refreshed, acceptHeader, fetchBytes).bind()
                        }
                        raise(cachedAttempt.value)
                    }
                }
            }
            val resolved =
                resolveFreshPosterPath(contentId, fetchCatalogItem).bind()
                    ?: raise(MiruError.NotFound(resource = "Artwork", id = requestedPath))
            fetchAndCacheResolvedPoster(contentId, resolved, acceptHeader, fetchBytes).bind()
        }

    private suspend fun fetchSignedPosterWithRefresh(
        requestedPath: String,
        acceptHeader: String,
        fetchCatalogItem: suspend (contentId: String) -> Either<MiruError, SiloAdminCatalogItemDto?>,
        fetchBytes: suspend (path: String, acceptHeader: String) -> Either<MiruError, ArtworkData>,
    ): Either<MiruError, ArtworkData> =
        either {
            val primaryAttempt = fetchBytes(requestedPath, acceptHeader)
            val primaryError =
                when (primaryAttempt) {
                    is Either.Right -> return@either primaryAttempt.value
                    is Either.Left -> primaryAttempt.value
                }
            if (!isRefreshableSignedPosterError(primaryError)) {
                raise(primaryError)
            }
            val signedContentId = extractSignedPosterContentId(requestedPath) ?: raise(primaryError)
            val cachedPath = cache.get(signedContentId)
            if (cachedPath != null && cachedPath != requestedPath) {
                when (val cachedAttempt = fetchBytes(cachedPath, acceptHeader)) {
                    is Either.Right -> return@either cachedAttempt.value
                    is Either.Left -> {
                        if (!isRefreshableSignedPosterError(cachedAttempt.value)) {
                            raise(cachedAttempt.value)
                        }
                    }
                }
            }
            if (cachedPath != null) {
                cache.invalidateKey(signedContentId)
            }
            val refreshed = resolveFreshPosterPath(signedContentId, fetchCatalogItem).getOrNull()
            if (refreshed != null && refreshed.path != requestedPath && refreshed.path != cachedPath) {
                return@either fetchAndCacheResolvedPoster(signedContentId, refreshed, acceptHeader, fetchBytes).bind()
            }
            raise(primaryError)
        }

    private suspend fun fetchAndCacheResolvedPoster(
        contentId: String,
        resolved: ResolvedPoster,
        acceptHeader: String,
        fetchBytes: suspend (path: String, acceptHeader: String) -> Either<MiruError, ArtworkData>,
    ): Either<MiruError, ArtworkData> =
        fetchBytes(resolved.path, acceptHeader).onRight {
            // Cache only after bytes succeed so failed cold misses or retries never leave broken URLs hot.
            putIfSafe(contentId, resolved.path, resolved.expectedGeneration)
            resolved.parentSeriesId?.let { parentId ->
                putIfSafe(parentId, resolved.path, resolved.expectedGeneration)
            }
        }

    private suspend fun resolveFreshPosterPath(
        contentId: String,
        fetchCatalogItem: suspend (contentId: String) -> Either<MiruError, SiloAdminCatalogItemDto?>,
    ): Either<MiruError, ResolvedPoster?> =
        either {
            val posterCacheGen = cache.currentGeneration()
            val item = fetchCatalogItem(contentId).bind()
            val direct = sanitizeRelativePosterPath(item?.posterUrl)
            if (direct != null) {
                return@either ResolvedPoster(
                    path = direct,
                    parentSeriesId = null,
                    expectedGeneration = posterCacheGen,
                )
            }
            val seriesId =
                when {
                    item != null && SiloMapper.mapMediaType(item.type) == MediaType.EPISODE ->
                        item.seriesId?.trim()?.takeIf { it.isNotEmpty() && it != contentId }
                            ?: deriveSiloSeriesId(contentId)

                    item == null -> deriveSiloSeriesId(contentId)
                    else -> null
                }
            seriesId?.let { parentId ->
                fetchCatalogItem(parentId)
                    .bind()
                    ?.posterUrl
                    ?.let(::sanitizeRelativePosterPath)
                    ?.let { parentPath ->
                        ResolvedPoster(
                            path = parentPath,
                            parentSeriesId = parentId,
                            expectedGeneration = posterCacheGen,
                        )
                    }
            }
        }

    private fun sanitizeRelativePosterPath(raw: String?): String? =
        raw?.trim()?.takeIf { it.startsWith("/") && !it.startsWith("//") }

    private fun isRefreshableSignedPosterError(error: MiruError): Boolean =
        when (error) {
            is MiruError.NotFound,
            is MiruError.UpstreamAuthError,
            -> true

            is MiruError.UpstreamUnavailable ->
                error.httpStatusCode == HttpStatusCode.Gone.value
            else -> false
        }

    private fun extractUnsignedPosterContentId(path: String): String? {
        if (!path.startsWith(SILO_ITEM_POSTERS_PREFIX)) return null
        val query = path.substringAfter('?', missingDelimiterValue = "")
        val hasNonEmptySig =
            query
                .split('&')
                .any { param -> param.startsWith("sig=") && param.removePrefix("sig=").isNotBlank() }
        if (hasNonEmptySig) return null
        return extractSignedPosterContentId(path)
    }

    private fun extractSignedPosterContentId(path: String): String? {
        if (!path.startsWith(SILO_ITEM_POSTERS_PREFIX)) return null
        val remainder = path.removePrefix(SILO_ITEM_POSTERS_PREFIX)
        val rawId = remainder.substringBefore('?').trim()
        val decoded = Either.catch { URLDecoder.decode(rawId, StandardCharsets.UTF_8) }.getOrNull()?.trim() ?: return null
        return decoded.takeIf { it.isNotEmpty() && '/' !in it }
    }
}
