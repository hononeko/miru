package app.hononeko.miru.persistence.model

import app.hononeko.miru.integration.ExternalMediaType

/**
 * Input criteria for resolving a title's (or parent show's) canonical media entity, TMDB ID,
 * and non-declined/non-failed/non-cancelled requests from `media_entities` / `media_requests_cache` (MRU-264).
 */
data class MediaSeerrLookupInput(
    val mediaType: ExternalMediaType,
    val serverId: String? = null,
    val rootRatingKey: String? = null,
    val itemRatingKey: String,
    val liveTmdbId: Long? = null,
    val showTitleFallback: String? = null,
    val limit: Int = DEFAULT_LIMIT,
    val activeSources: Set<Pair<String, String>>? = null,
) {
    companion object {
        const val DEFAULT_LIMIT = 20
    }
}
