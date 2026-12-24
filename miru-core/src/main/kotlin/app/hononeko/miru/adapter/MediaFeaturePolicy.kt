package app.hononeko.miru.adapter

import app.hononeko.miru.config.MiruFeature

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
     * Returns `true` when [mediaType] is permitted into live session tracking and active
     * server capabilities under [enabledFeatures].
     *
     * Live TV is gated end-to-end behind [MiruFeature.LIVE_TV] (`ENABLE_LIVE_TV=true`).
     * Built-in Plex/Jellyfin/Silo music tracking remains permitted until MRU-297 extends
     * [MiruFeature.MUSIC] gating across libraries, Wrapped, and live ingest.
     */
    fun isSessionMediaTypeAllowed(mediaType: MediaType): Boolean =
        when (mediaType) {
            MediaType.LIVE_TV -> isLiveTvEnabled
            else -> true
        }

    /** Projects [raw] capabilities down to the media types currently permitted by [enabledFeatures]. */
    fun effectiveCapabilities(raw: MediaServerCapabilities): MediaServerCapabilities {
        if (isLiveTvEnabled || MediaType.LIVE_TV !in raw.supportedMediaTypes) {
            return raw
        }
        return raw.copy(supportedMediaTypes = raw.supportedMediaTypes - MediaType.LIVE_TV)
    }

    companion object {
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
