package app.hononeko.miru.domain

import java.util.Locale

/**
 * Single source of truth for media-type playback semantics: completion percentage eligibility,
 * watched-threshold rules, VOD pattern/rewatch scoping, canonical media-entity tracking, and
 * rollup grouping keys.
 */
object MediaPlaybackSemantics {
    const val MEDIA_TYPE_MOVIE = "movie"
    const val MEDIA_TYPE_EPISODE = "episode"
    const val MEDIA_TYPE_TRACK = "track"
    const val MEDIA_TYPE_LIVE_TV = "live_tv"

    fun normalize(raw: String?): String = raw?.trim()?.lowercase(Locale.ROOT).orEmpty()

    fun isLiveTv(raw: String?): Boolean = normalize(raw) == MEDIA_TYPE_LIVE_TV

    fun isTrack(raw: String?): Boolean = normalize(raw) == MEDIA_TYPE_TRACK

    /** Live TV has no meaningful historical completion percentage (EPG offset is broadcast clock time). */
    fun supportsCompletionPercent(raw: String?): Boolean = !isLiveTv(raw)

    /** Live TV evaluates `isWatched` purely from `watchedDurationSec >= minPlayDurationSeconds`. */
    fun usesDurationThresholdForWatched(raw: String?): Boolean = isLiveTv(raw)

    /** Non-VOD types (`track`, `live_tv`) are excluded from VOD rewatch lists and Wrapped narratives. */
    fun isVodForPatternsAndRewatches(raw: String?): Boolean =
        when (normalize(raw)) {
            MEDIA_TYPE_TRACK, MEDIA_TYPE_LIVE_TV -> false
            else -> true
        }

    /** Ephemeral Live TV broadcasts are excluded from `media_entities` to prevent unbounded entity bloat. */
    fun tracksCanonicalMediaEntity(raw: String?): Boolean = !isLiveTv(raw)

    /** Leaf media types (`episode` -> show, `track` -> artist) that can carry a `grandparent_rating_key`. */
    fun hasGrandparentHierarchy(raw: String?): Boolean =
        when (normalize(raw)) {
            MEDIA_TYPE_EPISODE, MEDIA_TYPE_TRACK -> true
            else -> false
        }

    /**
     * Returns the canonical rollup grouping key for media types aggregated in
     * `monthly_media_rollups` / `server_monthly_media_rollups` / `yearly_media_rollups`,
     * or `null` for unrolled types (e.g. `clip`).
     */
    fun rollupGroupKey(
        mediaType: String?,
        title: String,
        grandparentTitle: String?,
        year: Int?,
    ): String? =
        when (normalize(mediaType)) {
            MEDIA_TYPE_MOVIE -> normalizeMovieKey(title, year)
            MEDIA_TYPE_EPISODE -> normalizeShowKey(grandparentTitle, title)
            MEDIA_TYPE_TRACK -> normalizeTrackKey(grandparentTitle, title)
            MEDIA_TYPE_LIVE_TV -> normalizeLiveTvChannelKey(grandparentTitle, title).takeIf { it.isNotEmpty() }
            else -> null
        }
}
