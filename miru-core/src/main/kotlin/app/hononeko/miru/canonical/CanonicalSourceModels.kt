package app.hononeko.miru.canonical

import java.util.Locale

/**
 * Identifies a concrete upstream provider instance participating in Miru's canonical Requests or
 * Issues SPI (either a configured media server such as Silo or an external integration such as Seerr).
 */
data class CanonicalSourceRef(
    val providerType: String,
    val instanceId: String,
    val displayName: String,
    val serverId: String? = null,
    val externalBaseUrl: String? = null,
) {
    /** Validated browser-reachable base URL (`http://` or `https://`), or `null` when absent/invalid. */
    val validatedExternalBaseUrl: String?
        get() = CanonicalExternalUrl.normalizeBaseUrl(externalBaseUrl)
}

/**
 * Cursor-paginated page returned by canonical provider list operations.
 *
 * [hasMore] is derived strictly from [nextCursor] so illegal `(hasMore = true, nextCursor = null)`
 * states cannot be represented.
 */
data class CanonicalPage<T>(
    val items: List<T>,
    val nextCursor: String? = null,
    val totalResults: Int? = null,
) {
    val hasMore: Boolean
        get() = !nextCursor.isNullOrBlank()
}

/**
 * Runtime operational access level discovered for a canonical request or issue source.
 */
enum class CanonicalAccessMode {
    FULL,
    READ_ONLY,
    COUNTS_ONLY,
    DISABLED,
    UNAVAILABLE,
}

/**
 * Describes an external integration whose feature flag is enabled (e.g. `ENABLE_SEERR_INTEGRATION=true`)
 * but which has no saved configuration record yet.
 */
data class CanonicalUnconfiguredSource(
    val providerType: String,
    val displayName: String,
)

/**
 * Lightweight, non-secret availability summary exposed by canonical source registries so UI and
 * API discovery endpoints can detect active or enabled-but-unconfigured sources without decrypting
 * stored credentials.
 */
data class CanonicalSourceAvailability(
    val configuredSourceCount: Int,
    val enabledSourceCount: Int,
    val unconfiguredEnabledIntegrations: List<CanonicalUnconfiguredSource> = emptyList(),
) {
    val hasAnySource: Boolean
        get() = configuredSourceCount > 0 || unconfiguredEnabledIntegrations.isNotEmpty()
}

/**
 * Canonical media hierarchy granularity used across issues and media references.
 */
enum class CanonicalMediaType(
    val wireValue: String,
) {
    MOVIE("movie"),
    SHOW("show"),
    SEASON("season"),
    EPISODE("episode"),
    OTHER("other"),
    ;

    companion object {
        fun parse(raw: String?): CanonicalMediaType =
            when (raw?.trim()?.lowercase(Locale.ROOT)) {
                "movie" -> MOVIE
                "show", "series", "tv" -> SHOW
                "season" -> SEASON
                "episode" -> EPISODE
                else -> OTHER
            }
    }
}

/**
 * Requestable media type paired with Miru's Canonical Media Graph `media_type`.
 */
enum class CanonicalRequestMediaType(
    val wireValue: String,
    val miruMediaType: String,
) {
    MOVIE(wireValue = "movie", miruMediaType = "movie"),
    TV(wireValue = "tv", miruMediaType = "show"),
    ;

    companion object {
        fun parse(raw: String?): CanonicalRequestMediaType? =
            when (raw?.trim()?.lowercase(Locale.ROOT)) {
                "movie" -> MOVIE
                "tv", "show", "series" -> TV
                else -> null
            }
    }
}

/**
 * Provider-agnostic actor identity (requester or issue reporter) used for correlation against
 * Miru's `users` and `auth_accounts`.
 */
data class CanonicalActorRef(
    val externalUserId: String? = null,
    val externalProfileId: String? = null,
    val plexId: String? = null,
    val jellyfinUserId: String? = null,
    val email: String? = null,
    val displayName: String? = null,
) {
    val isEmpty: Boolean
        get() =
            externalUserId.isNullOrBlank() &&
                externalProfileId.isNullOrBlank() &&
                plexId.isNullOrBlank() &&
                jellyfinUserId.isNullOrBlank() &&
                email.isNullOrBlank() &&
                displayName.isNullOrBlank()
}

/**
 * External metadata and media-server identifiers associated with a requested or reported title.
 */
data class CanonicalExternalIds(
    val tmdbId: Long? = null,
    val tvdbId: Long? = null,
    val imdbId: String? = null,
    val ratingKey: String? = null,
    val ratingKey4k: String? = null,
    val jellyfinMediaId: String? = null,
    val jellyfinMediaId4k: String? = null,
    val contentId: String? = null,
    val seriesId: String? = null,
)

/**
 * Provider-agnostic cross-source mirror reference used to correlate mirrored pairs (e.g. Silo
 * forwarding requests or issues to Seerr) without leaking vendor schemas into core services.
 *
 * Construct via [CanonicalMirrorRef.of] so [externalId] is trimmed and [externalUrl] is strictly
 * validated to safe `http://` / `https://` URLs at the Anti-Corruption Layer boundary.
 */
data class CanonicalMirrorRef(
    val providerHint: String? = null,
    val externalId: String,
    val externalUrl: String? = null,
) {
    companion object {
        fun of(
            providerHint: String? = null,
            externalId: String?,
            rawExternalUrl: String? = null,
        ): CanonicalMirrorRef? {
            val normalizedId = externalId?.trim()?.takeIf(String::isNotEmpty) ?: return null
            val normalizedHint = providerHint?.trim()?.lowercase(Locale.ROOT)?.takeIf(String::isNotEmpty)
            val validatedUrl = CanonicalExternalUrl.normalizeDeepLinkUrl(rawExternalUrl)
            return CanonicalMirrorRef(
                providerHint = normalizedHint,
                externalId = normalizedId,
                externalUrl = validatedUrl,
            )
        }
    }
}
