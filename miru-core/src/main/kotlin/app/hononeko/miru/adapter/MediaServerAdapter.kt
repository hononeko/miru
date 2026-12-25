package app.hononeko.miru.adapter

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamFailureReason
import arrow.core.Either

/**
 * Optional upstream artwork format/quality hints passed to [MediaServerAdapter.fetchArtwork]
 * when local transcoding is not used.
 */
data class ArtworkFetchOptions(
    val preferWebp: Boolean = false,
    val quality: Int? = null,
)

/**
 * Minimal core contract for communicating with an upstream media server (e.g. Plex, Jellyfin,
 * Silo, Navidrome, OpenSubsonic, Dispatcharr).
 *
 * Optional domain capabilities (libraries, user rosters, session termination, media details,
 * native watch-history export, server-side image scaling, and push real-time events) are exposed
 * via typed nullable capability facets rather than forcing specialized servers to stub unsupported
 * operations.
 *
 * All operations return [Either] with typed [MiruError] failures rather than throwing exceptions.
 */
interface MediaServerAdapter {
    val serverType: String

    val capabilities: MediaServerCapabilities
        get() = MediaServerCapabilities.FULL

    /** Optional provider policy for placeholder local-owner IDs (e.g. Plex account ID `"1"`). */
    val localOwnerPolicy: LocalOwnerPolicy?
        get() = MediaServerProviderCatalog.localOwnerPolicyFor(serverType)

    suspend fun checkHealth(): Either<MiruError, ServerIdentity>

    suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>>

    suspend fun fetchArtwork(
        path: String,
        width: Int? = null,
        height: Int? = null,
    ): Either<MiruError, ArtworkData>

    suspend fun fetchArtwork(
        path: String,
        width: Int? = null,
        height: Int? = null,
        options: ArtworkFetchOptions,
    ): Either<MiruError, ArtworkData> =
        fetchArtwork(path = path, width = width, height = height)

    /**
     * Returns the upstream relative path used to fetch poster (`isBackdrop = false`) or backdrop
     * (`isBackdrop = true`) artwork for [ratingKey], or `null` when this adapter cannot derive a
     * direct artwork path.
     */
    fun mediaArtworkPath(
        ratingKey: String,
        isBackdrop: Boolean = false,
    ): String?

    /** Typed optional capability for browsable library sections, counts, items, and access lists. */
    val libraryCatalog: LibraryCatalogCapability?
        get() = this as? LibraryCatalogCapability

    /** Typed optional capability for user roster discovery. */
    val userRoster: UserRosterCapability?
        get() = this as? UserRosterCapability

    /** Typed optional capability for remote stream termination. */
    val sessionControl: SessionControlCapability?
        get() = this as? SessionControlCapability

    /** Typed optional capability for item details, children, and section-key lookup. */
    val mediaDetails: MediaDetailsCapability?
        get() = this as? MediaDetailsCapability

    /** Typed optional capability for native watch-history export. */
    val historyExport: HistoryExportCapability?
        get() = this as? HistoryExportCapability

    /** Typed optional capability for server-side image scaling. */
    val imageScaling: ImageScalingCapability?
        get() = this as? ImageScalingCapability

    /** Typed optional capability for push real-time notifications (WebSocket / SSE). */
    val realtimeEvents: RealtimeEventSource?
        get() = this as? RealtimeEventSource

    /**
     * Cross-package compatibility bridge delegating to [mediaDetails] so callers in other modules
     * keep compiling cleanly without forcing adapters without [MediaDetailsCapability] to stub it.
     */
    suspend fun fetchMediaDetails(ratingKey: String): Either<MiruError, MediaItemDetails> =
        mediaDetails?.fetchMediaDetails(ratingKey)
            ?: Either.Left(MiruError.NotFound(resource = "Media item", id = ratingKey))

    /**
     * Cross-package compatibility bridge delegating to [mediaDetails] so callers in other modules
     * keep compiling cleanly without forcing adapters without [MediaDetailsCapability] to stub it.
     */
    suspend fun fetchMediaChildren(
        ratingKey: String,
        allLeaves: Boolean,
    ): Either<MiruError, List<MediaItemDetails>> =
        mediaDetails?.fetchMediaChildren(ratingKey = ratingKey, allLeaves = allLeaves)
            ?: Either.Left(
                MiruError.UpstreamUnavailable(
                    provider = serverType,
                    message = "This media server does not expose media children",
                    reason = UpstreamFailureReason.UNSUPPORTED_CAPABILITY,
                ),
            )

    companion object {
        const val DEFAULT_HISTORY_PAGE_SIZE = 200
    }
}
