package app.hononeko.miru.adapter

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow

/**
 * Optional upstream artwork format/quality hints passed to [MediaServerAdapter.fetchArtwork]
 * when local transcoding is not used.
 */
data class ArtworkFetchOptions(
    val preferWebp: Boolean = false,
    val quality: Int? = null,
)

/**
 * Canonical contract for communicating with an upstream media server (e.g. Plex).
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

    suspend fun fetchUsers(): Either<MiruError, List<MediaUser>>

    /**
     * The server's users, and whether the list is known to hold everyone who has access, so that users missing from it
     * have lost access. Adapters that cannot tell report an incomplete roster, and the user sync then deactivates no one.
     */
    suspend fun fetchUserRoster(): Either<MiruError, MediaUserRoster> =
        fetchUsers().map { users -> MediaUserRoster(users = users, complete = false) }

    suspend fun fetchUserLibraryAccess(): Either<MiruError, List<MediaUserLibraryAccess>> =
        Either.Right(emptyList())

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

    suspend fun fetchMediaDetails(ratingKey: String): Either<MiruError, MediaItemDetails>

    suspend fun fetchMediaChildren(
        ratingKey: String,
        allLeaves: Boolean = false,
    ): Either<MiruError, List<MediaItemDetails>> =
        Either.Left(
            MiruError.UpstreamUnavailable(
                provider = serverType,
                message = "This media server does not expose media children",
            ),
        )

    suspend fun fetchMediaSectionKey(ratingKey: String): Either<MiruError, String?> =
        fetchMediaDetails(ratingKey).map { it.librarySectionId }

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
     * Has the media server scale the image at [source] (a path on the server, or an absolute HTTPS URL
     * the caller has already allowlisted, which the server fetches itself) to fit within [maxDimension]
     * pixels, as a PNG. Servers that cannot scale such images on request refuse with
     * [MiruError.UpstreamUnavailable]: Jellyfin's user image API (`GET /UserImage`) has no size parameters.
     */
    suspend fun fetchScaledImage(
        source: String,
        maxDimension: Int,
    ): Either<MiruError, ArtworkData> =
        Either.Left(
            MiruError.UpstreamUnavailable(
                provider = serverType,
                message = "This media server cannot scale images on request",
            ),
        )

    /**
     * Returns the upstream relative path used to fetch poster (`isBackdrop = false`) or backdrop
     * (`isBackdrop = true`) artwork for [ratingKey], or `null` when this adapter cannot derive a
     * direct artwork path.
     */
    fun mediaArtworkPath(
        ratingKey: String,
        isBackdrop: Boolean,
    ): String?

    suspend fun terminateSession(
        sessionId: String,
        reason: String,
    ): Either<MiruError, Unit>

    /**
     * Optional lightweight pre-flight probe verifying that watch-history export is permitted and
     * available on the upstream server (e.g., Silo's `/playback-history/capabilities` scope check).
     * Adapters without a dedicated capabilities endpoint default to success.
     */
    suspend fun probePlaybackHistoryAvailability(): Either<MiruError, Unit> = Either.Right(Unit)

    /**
     * Fetches one page of historical playback records from the media server when
     * [MediaServerCapabilities.historyExportMode] is not [HistoryExportMode.NONE].
     *
     * When [allowedExternalUserIds] is non-null, providers that fan out per user (such as Jellyfin)
     * restrict upstream requests to the specified external user IDs.
     */
    suspend fun fetchPlaybackHistory(
        cursor: String? = null,
        pageSize: Int = DEFAULT_HISTORY_PAGE_SIZE,
        sinceMs: Long? = null,
        excludedSectionKeys: Set<String> = emptySet(),
        allowedExternalUserIds: Set<String>? = null,
    ): Either<MiruError, MediaServerHistoryPage> =
        Either.Left(
            MiruError.UpstreamUnavailable(
                provider = serverType,
                message = "This media server does not support native watch-history export",
            ),
        )

    fun events(): Flow<MediaServerEvent> = emptyFlow()

    companion object {
        const val DEFAULT_HISTORY_PAGE_SIZE = 200
    }
}
