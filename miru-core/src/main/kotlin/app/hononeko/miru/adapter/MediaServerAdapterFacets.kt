package app.hononeko.miru.adapter

import app.hononeko.miru.canonical.CanonicalSourceRef
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamFailureReason
import app.hononeko.miru.issues.CanonicalIssueProvider
import app.hononeko.miru.requests.CanonicalRequestProvider
import arrow.core.Either
import kotlinx.coroutines.flow.Flow

/**
 * Optional [MediaServerAdapter] capability for media servers exposing browsable library sections,
 * counts, paginated items, and per-user library access rules.
 */
interface LibraryCatalogCapability {
    suspend fun fetchLibrarySections(): Either<MiruError, List<LibrarySectionInfo>>

    suspend fun fetchLibraryCount(
        sectionKey: String,
        itemType: LibraryItemType? = null,
    ): Either<MiruError, Int>

    suspend fun fetchLibraryItems(
        sectionKey: String,
        start: Int = 0,
        size: Int = 100,
        itemType: LibraryItemType? = null,
    ): Either<MiruError, LibraryItemsPage>

    suspend fun fetchRecentLibraryItems(
        sectionKey: String,
        start: Int = 0,
        size: Int = 100,
        itemType: LibraryItemType? = null,
    ): Either<MiruError, LibraryItemsPage> =
        fetchLibraryItems(sectionKey = sectionKey, start = start, size = size, itemType = itemType)

    suspend fun fetchUserLibraryAccess(): Either<MiruError, List<MediaUserLibraryAccess>> =
        Either.Right(emptyList())

    /**
     * Explicit notification hook invoked when the runtime dispatches a [MediaServerEvent.TimelineEvent],
     * allowing adapters whose catalog API lacks a newest-first sort endpoint to track recently
     * changed item IDs without attaching side effects to `events()` flows.
     */
    fun onTimelineEvent(event: MediaServerEvent.TimelineEvent) = Unit
}

/**
 * Optional [MediaServerAdapter] capability for media servers exposing a user account roster.
 */
interface UserRosterCapability {
    suspend fun fetchUsers(): Either<MiruError, List<MediaUser>>

    /**
     * The server's users, and whether the list is known to hold everyone who has access, so that
     * users missing from it have lost access. Adapters that cannot tell report an incomplete roster,
     * and the user sync then deactivates no one.
     */
    suspend fun fetchUserRoster(): Either<MiruError, MediaUserRoster> =
        fetchUsers().map { users -> MediaUserRoster(users = users, complete = false) }
}

/**
 * Optional [MediaServerAdapter] capability for media servers supporting remote stream termination.
 */
interface SessionControlCapability {
    suspend fun terminateSession(
        sessionId: String,
        reason: String,
    ): Either<MiruError, Unit>
}

/**
 * Optional [MediaServerAdapter] capability for media servers exposing item metadata, hierarchy
 * children, and section-key resolution for rating keys.
 */
interface MediaDetailsCapability {
    suspend fun fetchMediaDetails(ratingKey: String): Either<MiruError, MediaItemDetails>

    suspend fun fetchMediaChildren(
        ratingKey: String,
        allLeaves: Boolean = false,
    ): Either<MiruError, List<MediaItemDetails>> =
        Either.Left(
            MiruError.UpstreamUnavailable(
                provider = (this as? MediaServerAdapter)?.serverType ?: DEFAULT_PROVIDER,
                message = "This media server does not expose media children",
                reason = UpstreamFailureReason.UNSUPPORTED_CAPABILITY,
            ),
        )

    suspend fun fetchMediaSectionKey(ratingKey: String): Either<MiruError, String?> =
        fetchMediaDetails(ratingKey).map { it.librarySectionId }

    private companion object {
        const val DEFAULT_PROVIDER = "media_server"
    }
}

/**
 * Optional [MediaServerAdapter] capability for media servers supporting native watch-history export.
 */
interface HistoryExportCapability {
    /**
     * Optional lightweight pre-flight probe verifying that watch-history export is permitted and
     * available on the upstream server (e.g., Silo's `/playback-history/capabilities` scope check).
     */
    suspend fun probePlaybackHistoryAvailability(): Either<MiruError, Unit> = Either.Right(Unit)

    /**
     * Fetches one page of historical playback records from the media server when
     * [MediaServerCapabilities.historyExportMode] is not [HistoryExportMode.NONE].
     */
    suspend fun fetchPlaybackHistory(
        cursor: String? = null,
        pageSize: Int = MediaServerAdapter.DEFAULT_HISTORY_PAGE_SIZE,
        sinceMs: Long? = null,
        excludedSectionKeys: Set<String> = emptySet(),
        allowedExternalUserIds: Set<String>? = null,
    ): Either<MiruError, MediaServerHistoryPage>
}

/** Describes how an upstream media server handles server-side image scaling. */
enum class ImageScaleMode {
    /** Server scales both relative server paths and allowlisted external HTTPS URLs (e.g. Plex `/photo/:/transcode`). */
    TRANSCODE_PROXY,

    /** Server scales its own artwork endpoints via width/height/size parameters (e.g. Jellyfin, Subsonic). */
    NATIVE_DIMENSIONS,
}

/**
 * Optional [MediaServerAdapter] capability for media servers supporting server-side image scaling.
 */
interface ImageScalingCapability {
    val scaleMode: ImageScaleMode

    /** Whether [fetchScaledImage] can fetch and scale arbitrary relative server paths or allowlisted HTTPS URLs. */
    val supportsArbitrarySourceScaling: Boolean
        get() = scaleMode == ImageScaleMode.TRANSCODE_PROXY

    /**
     * Has the media server scale the image at [source] (a path on the server, or an absolute HTTPS URL
     * the caller has already allowlisted, which the server fetches itself) to fit within [maxDimension]
     * pixels, as a PNG. Servers that only support [ImageScaleMode.NATIVE_DIMENSIONS] refuse with
     * [MiruError.UpstreamUnavailable].
     */
    suspend fun fetchScaledImage(
        source: String,
        maxDimension: Int,
    ): Either<MiruError, ArtworkData> =
        Either.Left(
            MiruError.UpstreamUnavailable(
                provider = (this as? MediaServerAdapter)?.serverType ?: DEFAULT_PROVIDER,
                message = "This media server cannot scale images on request",
                reason = UpstreamFailureReason.UNSUPPORTED_CAPABILITY,
            ),
        )

    private companion object {
        const val DEFAULT_PROVIDER = "media_server"
    }
}

/**
 * Optional [MediaServerAdapter] capability for media servers that emit push real-time notifications
 * (WebSocket or SSE).
 */
fun interface RealtimeEventSource {
    fun events(): Flow<MediaServerEvent>
}

/**
 * Optional [MediaServerAdapter] capability for media servers exposing a native media-requests queue
 * and triage API (e.g. Silo `/api/v2/admin/requests*`).
 *
 * Binds fresh [CanonicalSourceRef] metadata per lookup so server renames or `externalUrl` edits
 * never go stale on long-lived adapters.
 */
fun interface MediaRequestsCapability {
    fun bindMediaRequests(source: CanonicalSourceRef): CanonicalRequestProvider
}

/**
 * Optional [MediaServerAdapter] capability for media servers exposing reported media issues and
 * diagnostics (e.g. Silo `/api/v2/admin/issues*`).
 */
fun interface MediaIssuesCapability {
    fun bindMediaIssues(source: CanonicalSourceRef): CanonicalIssueProvider
}
