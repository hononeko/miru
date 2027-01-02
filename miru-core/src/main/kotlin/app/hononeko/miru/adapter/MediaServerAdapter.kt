package app.hononeko.miru.adapter

import app.hononeko.miru.domain.error.MiruError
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

    /**
     * Base non-facet provider capabilities (deep links, library-access / media-children sub-flags,
     * playback progress, user identity, history export granularity, and supported media types).
     *
     * Facet-backed flags in [capabilities] are derived automatically from the adapter's live
     * capability facets via [MediaServerCapabilities.derivedFromFacets].
     */
    val declaredCapabilities: MediaServerCapabilities
        get() = MediaServerCapabilities.FULL

    val capabilities: MediaServerCapabilities
        get() = declaredCapabilities.derivedFromFacets(this)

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

    /** Typed optional capability for native media request queues and triage decisions. */
    val mediaRequests: MediaRequestsCapability?
        get() = this as? MediaRequestsCapability

    /** Typed optional capability for user-reported media issues and diagnostics. */
    val mediaIssues: MediaIssuesCapability?
        get() = this as? MediaIssuesCapability

    /** Typed optional capability for auto-configuring outbound webhook channels targeting Miru. */
    val webhookAutoConfig: ServerWebhookAutoConfigCapability?
        get() = this as? ServerWebhookAutoConfigCapability

    /** Typed optional capability for detecting and pairing an upstream Miru companion plugin. */
    val companionPlugin: ServerCompanionPluginCapability?
        get() = this as? ServerCompanionPluginCapability

    companion object {
        const val DEFAULT_HISTORY_PAGE_SIZE = 200
    }
}
