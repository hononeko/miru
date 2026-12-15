package app.hononeko.miru.persistence.model

import app.hononeko.miru.integration.ExternalMediaAvailabilityStatus
import app.hononeko.miru.integration.ExternalMediaType
import app.hononeko.miru.integration.ExternalRequestStatus

/**
 * Input criteria for resolving a title's (or parent show's) canonical media entity, TMDB ID,
 * and non-declined/non-failed Seerr requests from `media_entities` / `seerr_requests_cache` (MRU-264).
 */
data class MediaSeerrLookupInput(
    val mediaType: ExternalMediaType,
    val serverId: String? = null,
    val rootRatingKey: String? = null,
    val itemRatingKey: String,
    val liveTmdbId: Long? = null,
    val showTitleFallback: String? = null,
    val limit: Int = DEFAULT_LIMIT,
) {
    companion object {
        const val DEFAULT_LIMIT = 20
    }
}

/**
 * Single non-declined/non-failed Seerr request matched to a media title.
 */
data class MediaSeerrRequestRecord(
    val requestId: Long,
    val requestStatus: ExternalRequestStatus,
    val mediaStatus: ExternalMediaAvailabilityStatus,
    val is4k: Boolean,
    val tmdbId: Long? = null,
    val requesterDisplayName: String? = null,
    val miruUserId: String? = null,
    val miruAccountId: String? = null,
    val requestedAtMs: Long,
    val availableAtMs: Long? = null,
)

/**
 * Resolved canonical Seerr context for a movie or TV show (including parent-show resolution
 * for seasons and episodes).
 */
data class MediaSeerrContextRecord(
    val mediaEntityId: Long? = null,
    val tmdbId: Long? = null,
    val requests: List<MediaSeerrRequestRecord> = emptyList(),
) {
    companion object {
        val EMPTY = MediaSeerrContextRecord()
    }
}
