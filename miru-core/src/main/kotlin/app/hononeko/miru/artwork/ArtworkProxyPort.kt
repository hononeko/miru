package app.hononeko.miru.artwork

import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.UserRecord
import arrow.core.Either

enum class ArtworkKind(
    val pathSegment: String,
) {
    THUMB("thumb"),
    ART("art"),
}

/**
 * Port for proxying validated external media request posters (e.g. TMDB image CDN) under Miru's
 * same-origin CSP with SSRF protection, dimension bucketing, and tiered caching.
 */
interface RequestPosterProxy {
    suspend fun getExternalPoster(
        posterPath: String,
        width: Int? = null,
        preferredFormat: ImageOutputFormat? = null,
    ): Either<MiruError, CachedArtwork>
}

/**
 * Port for proxying media artwork and user avatars with RBAC, SSRF, and caching protections.
 */
interface ArtworkProxy {
    suspend fun getMediaArtwork(
        principal: MiruPrincipal,
        ratingKey: String,
        kind: ArtworkKind,
        width: Int? = null,
        height: Int? = null,
        serverId: String? = null,
        preferredFormat: ImageOutputFormat? = null,
        version: String? = null,
    ): Either<MiruError, CachedArtwork>

    suspend fun getUserAvatar(
        principal: MiruPrincipal,
        userId: String,
        preferredFormat: ImageOutputFormat? = null,
    ): Either<MiruError, CachedArtwork>

    suspend fun fetchMediaUserAvatarFromSource(
        user: UserRecord,
        preferredMaxBytes: Int,
    ): Either<MiruError, CachedArtwork>

    companion object {
        val SAFE_RASTER_IMAGE_CONTENT_TYPES: Set<String> =
            setOf(
                "image/png",
                "image/jpeg",
                "image/webp",
                "image/gif",
                "image/avif",
                "image/bmp",
            )

        fun isSafeRasterImageContentType(raw: String?): Boolean {
            val normalized =
                raw
                    ?.trim()
                    ?.substringBefore(';')
                    ?.trim()
                    ?.lowercase()
                    ?: return false
            return normalized in SAFE_RASTER_IMAGE_CONTENT_TYPES
        }

        fun matchesIfNoneMatch(
            headerValue: String?,
            etag: String,
        ): Boolean {
            val raw = headerValue?.trim()?.takeIf { it.isNotEmpty() } ?: return false
            if (raw == "*") return true

            val normalizedTarget = normalizeEtag(etag)
            return raw
                .split(',')
                .asSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .any { candidate ->
                    candidate == "*" || normalizeEtag(candidate) == normalizedTarget
                }
        }

        private fun normalizeEtag(value: String): String =
            if (value.startsWith("W/")) {
                value.substring(2).trim()
            } else {
                value
            }
    }
}
