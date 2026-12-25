package app.hononeko.miru.adapter.opensubsonic

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.ImageScaleMode
import app.hononeko.miru.adapter.ImageScalingCapability
import app.hononeko.miru.adapter.LibraryCatalogCapability
import app.hononeko.miru.adapter.LibraryItemType
import app.hononeko.miru.adapter.LibraryItemsPage
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.MediaDetailsCapability
import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaServerProviderCatalog
import app.hononeko.miru.adapter.MediaUser
import app.hononeko.miru.adapter.MediaUserLibraryAccess
import app.hononeko.miru.adapter.MediaUserRoster
import app.hononeko.miru.adapter.ServerCredentials
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.UserRosterCapability
import app.hononeko.miru.adapter.subsonic.SubsonicAuthSigner
import app.hononeko.miru.adapter.subsonic.SubsonicHttpClient
import app.hononeko.miru.adapter.subsonic.SubsonicNowPlayingNormalizer
import app.hononeko.miru.adapter.subsonic.SubsonicOperations
import app.hononeko.miru.adapter.subsonic.createSubsonicHttpClient
import app.hononeko.miru.adapter.subsonic.subsonicAllowedRestOrigins
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import io.ktor.client.HttpClient

/**
 * [MediaServerAdapter] for any OpenSubsonic / Subsonic 1.16.1-compatible music server
 * (Gonic, Airsonic-Advanced, Ampache, LMS, Funkwhale, Koel, Subsonic-compatible Navidrome).
 *
 * Implements only the capabilities OpenSubsonic supports: library catalog, user roster, media
 * details/children, and native dimension artwork scaling. Stream termination, native history
 * export, and push real-time events are intentionally omitted.
 */
class OpenSubsonicMediaServerAdapter(
    private val operations: SubsonicOperations,
) : MediaServerAdapter,
    LibraryCatalogCapability,
    UserRosterCapability,
    MediaDetailsCapability,
    ImageScalingCapability {
    constructor(
        baseUrl: String,
        credentials: ServerCredentials,
        httpClient: HttpClient =
            createSubsonicHttpClient(
                allowedOrigins = subsonicAllowedRestOrigins(baseUrl),
            ),
        clientName: String = SubsonicAuthSigner.DEFAULT_CLIENT_NAME,
        authSigner: SubsonicAuthSigner = SubsonicAuthSigner(),
        nowPlayingNormalizer: SubsonicNowPlayingNormalizer = SubsonicNowPlayingNormalizer(),
        stableMachineId: String? = null,
    ) : this(
        operations =
            SubsonicOperations(
                client =
                    SubsonicHttpClient(
                        providerName = PROVIDER_NAME,
                        baseUrl = baseUrl,
                        credentials = credentials,
                        httpClient = httpClient,
                        clientName = clientName,
                        authSigner = authSigner,
                    ),
                defaultDisplayName = OpenSubsonicMediaServerProvider.DISPLAY_NAME,
                authenticatedUsername = credentials.usernameOrNull(),
                nowPlayingNormalizer = nowPlayingNormalizer,
                stableMachineId = stableMachineId,
            ),
    )

    override val serverType: String = PROVIDER_NAME
    override val declaredCapabilities: MediaServerCapabilities
        get() =
            OpenSubsonicMediaServerProvider.CAPABILITIES.copy(
                supportsPlaybackProgress = operations.supportsPlaybackReport,
            )
    override val scaleMode: ImageScaleMode = ImageScaleMode.NATIVE_DIMENSIONS

    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> = operations.checkHealth()

    override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> =
        operations.fetchActiveSessions()

    override suspend fun fetchUsers(): Either<MiruError, List<MediaUser>> = operations.fetchUsers()

    override suspend fun fetchUserRoster(): Either<MiruError, MediaUserRoster> = operations.fetchUserRoster()

    override suspend fun fetchUserLibraryAccess(): Either<MiruError, List<MediaUserLibraryAccess>> =
        operations.fetchUserLibraryAccess()

    override suspend fun fetchLibrarySections(): Either<MiruError, List<LibrarySectionInfo>> =
        operations.fetchLibrarySections()

    override suspend fun fetchLibraryCount(
        sectionKey: String,
        itemType: LibraryItemType?,
    ): Either<MiruError, Int> = operations.fetchLibraryCount(sectionKey = sectionKey, itemType = itemType)

    override suspend fun fetchLibraryItems(
        sectionKey: String,
        start: Int,
        size: Int,
        itemType: LibraryItemType?,
    ): Either<MiruError, LibraryItemsPage> =
        operations.fetchLibraryItems(sectionKey = sectionKey, start = start, size = size, itemType = itemType)

    override suspend fun fetchRecentLibraryItems(
        sectionKey: String,
        start: Int,
        size: Int,
        itemType: LibraryItemType?,
    ): Either<MiruError, LibraryItemsPage> =
        operations.fetchRecentLibraryItems(sectionKey = sectionKey, start = start, size = size, itemType = itemType)

    override suspend fun fetchMediaDetails(ratingKey: String): Either<MiruError, MediaItemDetails> =
        operations.fetchMediaDetails(ratingKey)

    override suspend fun fetchMediaChildren(
        ratingKey: String,
        allLeaves: Boolean,
    ): Either<MiruError, List<MediaItemDetails>> =
        operations.fetchMediaChildren(ratingKey = ratingKey, allLeaves = allLeaves)

    override suspend fun fetchMediaSectionKey(ratingKey: String): Either<MiruError, String?> =
        operations.fetchMediaSectionKey(ratingKey)

    override fun mediaArtworkPath(
        ratingKey: String,
        isBackdrop: Boolean,
    ): String? = operations.mediaArtworkPath(ratingKey = ratingKey, isBackdrop = isBackdrop)

    override suspend fun fetchArtwork(
        path: String,
        width: Int?,
        height: Int?,
    ): Either<MiruError, ArtworkData> = operations.fetchArtwork(path = path, width = width, height = height)

    companion object {
        const val PROVIDER_NAME = MediaServerProviderCatalog.OPENSUBSONIC
    }
}
