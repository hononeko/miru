package app.hononeko.miru.adapter

import app.hononeko.miru.config.MiruFeature
import java.util.Locale

/**
 * Single source of truth mapping media types, library section types, and [MediaServerCapabilities]
 * to opt-in [MiruFeature] flags.
 */
data class MediaFeaturePolicy(
    val enabledFeatures: Set<MiruFeature> = emptySet(),
) {
    val isLiveTvEnabled: Boolean
        get() = MiruFeature.LIVE_TV in enabledFeatures

    val isMusicEnabled: Boolean
        get() = MiruFeature.MUSIC in enabledFeatures

    /** Returns `true` when [provider]'s required feature flag (if any) is enabled. */
    fun isProviderEnabled(provider: MediaServerProvider): Boolean =
        provider.requiredFeature == null || provider.requiredFeature in enabledFeatures

    /**
     * Returns `true` when [mediaType] is permitted into live session tracking, native history
     * backfill, live media details, and active server capabilities under [enabledFeatures].
     */
    fun isSessionMediaTypeAllowed(mediaType: MediaType): Boolean =
        when (mediaType) {
            MediaType.LIVE_TV -> isLiveTvEnabled
            MediaType.ARTIST, MediaType.ALBUM, MediaType.TRACK -> isMusicEnabled
            else -> true
        }

    /**
     * Returns `true` when a persisted session/history `media_type` string is permitted under
     * [enabledFeatures].
     */
    fun isSessionMediaTypeAllowed(rawMediaType: String): Boolean =
        when (rawMediaType.trim().lowercase(Locale.ROOT)) {
            "live_tv" -> isLiveTvEnabled
            "artist", "album", "track" -> isMusicEnabled
            else -> true
        }

    /** Returns `true` when a library section of [sectionType] is enabled under [enabledFeatures]. */
    fun isLibrarySectionEnabled(sectionType: LibrarySectionType): Boolean =
        when (sectionType) {
            LibrarySectionType.ARTIST -> isMusicEnabled
            else -> true
        }

    /** Returns `true` when a persisted library/bundle `section_type` string is enabled under [enabledFeatures]. */
    fun isLibrarySectionTypeAllowed(sectionType: String): Boolean =
        when (sectionType.trim().lowercase(Locale.ROOT)) {
            "artist", "music" -> isMusicEnabled
            else -> true
        }

    /** Projects [raw] capabilities down to the media types currently permitted by [enabledFeatures]. */
    fun effectiveCapabilities(raw: MediaServerCapabilities): MediaServerCapabilities {
        val disabledTypes =
            buildSet {
                if (!isLiveTvEnabled) addAll(MediaServerCapabilities.LIVE_TV_MEDIA_TYPES)
                if (!isMusicEnabled) addAll(MediaServerCapabilities.MUSIC_MEDIA_TYPES)
            }
        if (disabledTypes.isEmpty() || raw.supportedMediaTypes.none { it in disabledTypes }) {
            return raw
        }
        return raw.copy(supportedMediaTypes = raw.supportedMediaTypes - disabledTypes)
    }

    companion object {
        val NONE: MediaFeaturePolicy = MediaFeaturePolicy(emptySet())
        val ALL_ENABLED: MediaFeaturePolicy = MediaFeaturePolicy(MiruFeature.entries.toSet())

        fun requiredFeatureFor(mediaType: MediaType): MiruFeature? =
            when (mediaType) {
                MediaType.LIVE_TV -> MiruFeature.LIVE_TV
                MediaType.ARTIST, MediaType.ALBUM, MediaType.TRACK -> MiruFeature.MUSIC
                else -> null
            }

        fun requiredFeatureFor(sectionType: LibrarySectionType): MiruFeature? =
            when (sectionType) {
                LibrarySectionType.ARTIST -> MiruFeature.MUSIC
                else -> null
            }
    }
}
