package app.hononeko.miru.adapter.navidrome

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
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.MediaServerProviderCatalog
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.MediaUser
import app.hononeko.miru.adapter.MediaUserLibraryAccess
import app.hononeko.miru.adapter.MediaUserRoster
import app.hononeko.miru.adapter.RealtimeEventSource
import app.hononeko.miru.adapter.ServerCredentials
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.UserRosterCapability
import app.hononeko.miru.adapter.subsonic.SubsonicAuthSigner
import app.hononeko.miru.adapter.subsonic.SubsonicHttpClient
import app.hononeko.miru.adapter.subsonic.SubsonicMapper
import app.hononeko.miru.adapter.subsonic.SubsonicNowPlayingNormalizer
import app.hononeko.miru.adapter.subsonic.SubsonicOperations
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.raise.either
import io.ktor.client.HttpClient
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.util.concurrent.atomic.AtomicReference

/**
 * Dedicated [MediaServerAdapter] for Navidrome.
 *
 * - In [ServerCredentials.UsernamePassword] mode, uses Navidrome's native `/api/` REST endpoints
 *   with automatic `X-ND-Authorization` JWT rotation, fast `X-Total-Count` library counts, full
 *   file sizes (`size` bytes for Storage ROI), genres, bitrates, and `mbid://` GUIDs, alongside
 *   Subsonic `/rest/getNowPlaying` and `/rest/getCoverArt`.
 * - In [ServerCredentials.Token] mode (OpenSubsonic API key), operates cleanly via shared
 *   [SubsonicOperations] without calling `/auth/login`.
 */
class NavidromeMediaServerAdapter(
    private val authSession: NavidromeAuthSession,
    private val subsonicOps: SubsonicOperations,
    private val eventSource: Flow<MediaServerEvent> = emptyFlow(),
) : MediaServerAdapter,
    LibraryCatalogCapability,
    UserRosterCapability,
    MediaDetailsCapability,
    ImageScalingCapability {
    constructor(
        baseUrl: String,
        credentials: ServerCredentials,
        httpClient: HttpClient =
            createNavidromeHttpClient(
                allowedOrigins = navidromeAllowedRestOrigins(baseUrl),
            ),
        clientName: String = SubsonicAuthSigner.DEFAULT_CLIENT_NAME,
        authSigner: SubsonicAuthSigner = SubsonicAuthSigner(),
        nowPlayingNormalizer: SubsonicNowPlayingNormalizer = SubsonicNowPlayingNormalizer(),
        eventSource: Flow<MediaServerEvent> = emptyFlow(),
        stableMachineId: String? = null,
    ) : this(
        authSession =
            NavidromeAuthSession(
                baseUrl = baseUrl,
                credentials = credentials,
                httpClient = httpClient,
                clientName = clientName,
                authSigner = authSigner,
            ),
        httpClient = httpClient,
        clientName = clientName,
        authSigner = authSigner,
        nowPlayingNormalizer = nowPlayingNormalizer,
        eventSource = eventSource,
        stableMachineId = stableMachineId,
    )

    private constructor(
        authSession: NavidromeAuthSession,
        httpClient: HttpClient,
        clientName: String,
        authSigner: SubsonicAuthSigner,
        nowPlayingNormalizer: SubsonicNowPlayingNormalizer,
        eventSource: Flow<MediaServerEvent>,
        stableMachineId: String?,
    ) : this(
        authSession = authSession,
        subsonicOps =
            SubsonicOperations(
                client =
                    SubsonicHttpClient(
                        providerName = PROVIDER_NAME,
                        baseUrl = authSession.normalizedBaseUrl,
                        credentials = authSession.credentials,
                        httpClient = httpClient,
                        clientName = clientName,
                        authSigner = authSigner,
                        authParamsOverride = { authSession.subsonicAuthParams() },
                    ),
                defaultDisplayName = NavidromeMediaServerProvider.DISPLAY_NAME,
                authenticatedUsername = authSession.credentials.usernameOrNull(),
                nowPlayingNormalizer = nowPlayingNormalizer,
                defaultCoverArtIdResolver = ::defaultNavidromeCoverArtId,
                stableMachineId = stableMachineId,
            ),
        eventSource = eventSource,
    )

    override val serverType: String = PROVIDER_NAME
    override val capabilities: MediaServerCapabilities
        get() =
            NavidromeMediaServerProvider.CAPABILITIES.copy(
                supportsRealtime = authSession.isNativeEnabled,
                supportsPlaybackProgress = subsonicOps.supportsPlaybackReport,
            )
    override val scaleMode: ImageScaleMode = ImageScaleMode.NATIVE_DIMENSIONS

    private val nativeRealtimeSource = RealtimeEventSource { eventSource }

    override val realtimeEvents: RealtimeEventSource?
        get() = if (authSession.isNativeEnabled) nativeRealtimeSource else null

    private val defaultSectionKeyRef = AtomicReference<String?>(null)

    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> =
        either {
            if (authSession.isNativeEnabled) {
                // Navidrome registers r.Get("/keepalive/*", ...) for React-Admin getOne('keepalive', { id });
                // bare /api/keepalive returns 404, and an explicit segment avoids reverse-proxy slash stripping.
                val keepAlive = authSession.getNativeJson(KEEPALIVE_PATH, resourceHint = "keepalive").bind()
                decodeJson<NavidromeKeepAliveDto>(keepAlive.body, "keepalive").map {}.bind()
            }
            subsonicOps.checkHealth().bind()
        }

    override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> =
        subsonicOps.fetchActiveSessions(sectionKeyOverride = defaultSectionKeyRef.get())

    override suspend fun fetchUsers(): Either<MiruError, List<MediaUser>> = fetchUserRoster().map { it.users }

    override suspend fun fetchUserRoster(): Either<MiruError, MediaUserRoster> =
        either {
            if (!authSession.isNativeEnabled) {
                return@either subsonicOps.fetchUserRoster().bind()
            }
            fetchAllNativeUsers().fold(
                ifRight = { (dtos, complete) ->
                    MediaUserRoster(
                        users =
                            dtos
                                .filter { it.userName.isNotBlank() || it.id.isNotBlank() }
                                .map(NavidromeMapper::toMediaUser),
                        complete = complete,
                    )
                },
                ifLeft = { err ->
                    if (err is MiruError.Forbidden) {
                        subsonicOps.fetchUserRoster().bind()
                    } else {
                        raise(err)
                    }
                },
            )
        }

    override suspend fun fetchUserLibraryAccess(): Either<MiruError, List<MediaUserLibraryAccess>> =
        either {
            if (!authSession.isNativeEnabled) {
                return@either subsonicOps.fetchUserLibraryAccess().bind()
            }
            fetchAllNativeUsers().fold(
                ifRight = { (dtos, _) ->
                    dtos
                        .filter { it.userName.isNotBlank() || it.id.isNotBlank() }
                        .map(NavidromeMapper::toUserLibraryAccess)
                },
                ifLeft = { err ->
                    if (err is MiruError.Forbidden) {
                        subsonicOps.fetchUserLibraryAccess().bind()
                    } else {
                        raise(err)
                    }
                },
            )
        }

    override suspend fun fetchLibrarySections(): Either<MiruError, List<LibrarySectionInfo>> =
        subsonicOps.fetchLibrarySections().onRight { sections ->
            defaultSectionKeyRef.set(sections.singleOrNull()?.sectionKey)
        }

    override suspend fun fetchLibraryCount(
        sectionKey: String,
        itemType: LibraryItemType?,
    ): Either<MiruError, Int> =
        either {
            val validatedSection = SubsonicOperations.validateId(sectionKey, "sectionKey").bind()
            if (!authSession.isNativeEnabled) {
                return@either subsonicOps.fetchLibraryCount(validatedSection, itemType).bind()
            }
            when (itemType) {
                LibraryItemType.MOVIE,
                LibraryItemType.SHOW,
                LibraryItemType.SEASON,
                LibraryItemType.EPISODE,
                -> 0

                LibraryItemType.ARTIST ->
                    fetchNativeTotalCount("/api/artist", validatedSection, LibraryItemType.ARTIST).bind()

                LibraryItemType.ALBUM, null ->
                    fetchNativeTotalCount("/api/album", validatedSection, LibraryItemType.ALBUM).bind()

                LibraryItemType.TRACK ->
                    fetchNativeTotalCount("/api/song", validatedSection, LibraryItemType.TRACK).bind()
            }
        }

    override suspend fun fetchLibraryItems(
        sectionKey: String,
        start: Int,
        size: Int,
        itemType: LibraryItemType?,
    ): Either<MiruError, LibraryItemsPage> =
        fetchLibraryItemsInternal(sectionKey, start, size, itemType, newestFirst = false)

    override suspend fun fetchRecentLibraryItems(
        sectionKey: String,
        start: Int,
        size: Int,
        itemType: LibraryItemType?,
    ): Either<MiruError, LibraryItemsPage> =
        fetchLibraryItemsInternal(sectionKey, start, size, itemType, newestFirst = true)

    override suspend fun fetchMediaDetails(ratingKey: String): Either<MiruError, MediaItemDetails> =
        either {
            val validatedKey = SubsonicOperations.validateId(ratingKey, "ratingKey").bind()
            if (!authSession.isNativeEnabled) {
                return@either subsonicOps.fetchMediaDetails(validatedKey).bind()
            }
            val parsed = SubsonicMapper.parseKey(validatedKey)
            val section = defaultSectionKeyRef.get()
            when (parsed?.first) {
                MediaType.ARTIST -> fetchNativeArtistDetails(parsed.second, section).bind()
                MediaType.ALBUM -> fetchNativeAlbumDetails(parsed.second, section).bind()
                MediaType.TRACK -> fetchNativeTrackDetails(parsed.second, section).bind()
                else -> fetchUnprefixedNativeDetails(validatedKey, section).bind()
            }
        }

    override suspend fun fetchMediaChildren(
        ratingKey: String,
        allLeaves: Boolean,
    ): Either<MiruError, List<MediaItemDetails>> =
        either {
            val validatedKey = SubsonicOperations.validateId(ratingKey, "ratingKey").bind()
            if (!authSession.isNativeEnabled) {
                return@either subsonicOps.fetchMediaChildren(validatedKey, allLeaves).bind()
            }
            val parsed = SubsonicMapper.parseKey(validatedKey)
            val section = defaultSectionKeyRef.get()
            when (parsed?.first) {
                MediaType.ARTIST ->
                    if (!allLeaves) {
                        fetchNativeArtistAlbums(parsed.second, section).bind()
                    } else {
                        fetchNativeArtistSongs(parsed.second, section).bind()
                    }

                MediaType.ALBUM -> fetchNativeAlbumSongs(parsed.second, section).bind()
                MediaType.TRACK -> emptyList()
                else -> subsonicOps.fetchMediaChildren(validatedKey, allLeaves).bind()
            }
        }

    override suspend fun fetchMediaSectionKey(ratingKey: String): Either<MiruError, String?> =
        either {
            val details = fetchMediaDetails(ratingKey).bind()
            details.librarySectionId
                ?: defaultSectionKeyRef.get()
                ?: fetchLibrarySections().getOrNull()?.singleOrNull()?.sectionKey
        }

    override fun mediaArtworkPath(
        ratingKey: String,
        isBackdrop: Boolean,
    ): String? = subsonicOps.mediaArtworkPath(ratingKey, isBackdrop)

    override suspend fun fetchArtwork(
        path: String,
        width: Int?,
        height: Int?,
    ): Either<MiruError, ArtworkData> = subsonicOps.fetchArtwork(path, width, height)

    private suspend fun fetchAllNativeUsers(): Either<MiruError, Pair<List<NavidromeUserDto>, Boolean>> =
        either {
            val all = mutableListOf<NavidromeUserDto>()
            var start = 0L
            var pages = 0
            var complete = false
            while (pages < MAX_USER_PAGES) {
                pages++
                val end = start + USER_PAGE_SIZE.toLong()
                val resp =
                    authSession
                        .getNativeJson(
                            "/api/user",
                            listOf("_start" to start.toString(), "_end" to end.toString()),
                            resourceHint = "users",
                        ).bind()
                val dtos = decodeJson<List<NavidromeUserDto>>(resp.body, "users").bind()
                all += dtos
                if (isLastNativePage(dtos.size, start, resp.totalCount, USER_PAGE_SIZE)) {
                    complete = isCompleteNativeUserPage(dtos.size, start, resp.totalCount)
                    break
                }
                start += dtos.size.toLong()
            }
            all to complete
        }

    private suspend fun fetchLibraryItemsInternal(
        sectionKey: String,
        start: Int,
        size: Int,
        itemType: LibraryItemType?,
        newestFirst: Boolean,
    ): Either<MiruError, LibraryItemsPage> =
        either {
            val validatedSection = SubsonicOperations.validateId(sectionKey, "sectionKey").bind()
            SubsonicOperations.validatePagination(start = start, size = size).bind()
            if (!authSession.isNativeEnabled) {
                return@either if (newestFirst) {
                    subsonicOps.fetchRecentLibraryItems(validatedSection, start, size, itemType).bind()
                } else {
                    subsonicOps.fetchLibraryItems(validatedSection, start, size, itemType).bind()
                }
            }

            val end = start.toLong() + size.toLong()
            when (itemType) {
                LibraryItemType.MOVIE,
                LibraryItemType.SHOW,
                LibraryItemType.SEASON,
                LibraryItemType.EPISODE,
                -> LibraryItemsPage(totalSize = 0, offset = start, items = emptyList())

                LibraryItemType.ARTIST -> {
                    val params =
                        listOf(
                            "library_id" to validatedSection,
                            "_start" to start.toString(),
                            "_end" to end.toString(),
                            "_sort" to "name",
                            "_order" to "ASC",
                        )
                    val resp = authSession.getNativeJson("/api/artist", params, resourceHint = "artists").bind()
                    val dtos = decodeJson<List<NavidromeArtistDto>>(resp.body, "artists").bind()
                    val items =
                        dtos.filter { it.id.isNotBlank() }.map { dto ->
                            subsonicOps.rememberCoverArt(SubsonicMapper.artistKey(dto.id), "ar-${dto.id}")
                            NavidromeMapper.toArtistLibraryItem(dto, validatedSection)
                        }
                    LibraryItemsPage(
                        totalSize =
                            inferTotalSize(
                                headerTotalCount = resp.totalCount,
                                start = start,
                                rawCount = dtos.size,
                                mappedCount = items.size,
                                requestedSize = size,
                            ),
                        offset = start,
                        items = items,
                    )
                }

                LibraryItemType.ALBUM, null -> {
                    val params =
                        listOf(
                            "library_id" to validatedSection,
                            "_start" to start.toString(),
                            "_end" to end.toString(),
                            "_sort" to if (newestFirst) "createdAt" else "name",
                            "_order" to if (newestFirst) "DESC" else "ASC",
                        )
                    val resp = authSession.getNativeJson("/api/album", params, resourceHint = "albums").bind()
                    val dtos = decodeJson<List<NavidromeAlbumDto>>(resp.body, "albums").bind()
                    val items =
                        dtos.filter { it.id.isNotBlank() }.map { dto ->
                            val coverArt = dto.coverArtId?.takeIf { it.isNotBlank() } ?: "al-${dto.id}"
                            subsonicOps.rememberCoverArt(SubsonicMapper.albumKey(dto.id), coverArt)
                            NavidromeMapper.toAlbumLibraryItem(dto, validatedSection)
                        }
                    LibraryItemsPage(
                        totalSize =
                            inferTotalSize(
                                headerTotalCount = resp.totalCount,
                                start = start,
                                rawCount = dtos.size,
                                mappedCount = items.size,
                                requestedSize = size,
                            ),
                        offset = start,
                        items = items,
                    )
                }

                LibraryItemType.TRACK -> {
                    val params =
                        listOf(
                            "library_id" to validatedSection,
                            "_start" to start.toString(),
                            "_end" to end.toString(),
                            "_sort" to if (newestFirst) "createdAt" else "title",
                            "_order" to if (newestFirst) "DESC" else "ASC",
                        )
                    val resp = authSession.getNativeJson("/api/song", params, resourceHint = "songs").bind()
                    val dtos = decodeJson<List<NavidromeSongDto>>(resp.body, "songs").bind()
                    val items =
                        dtos.filter { it.id.isNotBlank() }.map { dto ->
                            val coverArt = dto.albumId?.takeIf { it.isNotBlank() }?.let { "al-$it" } ?: "mf-${dto.id}"
                            subsonicOps.rememberCoverArt(SubsonicMapper.trackKey(dto.id), coverArt)
                            NavidromeMapper.toTrackLibraryItem(dto, validatedSection)
                        }
                    LibraryItemsPage(
                        totalSize =
                            inferTotalSize(
                                headerTotalCount = resp.totalCount,
                                start = start,
                                rawCount = dtos.size,
                                mappedCount = items.size,
                                requestedSize = size,
                            ),
                        offset = start,
                        items = items,
                    )
                }
            }
        }

    private fun inferTotalSize(
        headerTotalCount: Int?,
        start: Int,
        rawCount: Int,
        mappedCount: Int,
        requestedSize: Int,
    ): Int =
        headerTotalCount ?: if (rawCount >= requestedSize && rawCount > 0) {
            start + mappedCount + 1
        } else {
            start + mappedCount
        }

    private suspend fun fetchNativeTotalCount(
        endpoint: String,
        sectionKey: String,
        itemType: LibraryItemType,
    ): Either<MiruError, Int> =
        either {
            val resp =
                authSession
                    .getNativeJson(
                        endpoint,
                        listOf("library_id" to sectionKey, "_start" to "0", "_end" to "1"),
                        resourceHint = endpoint,
                    ).bind()
            resp.totalCount ?: subsonicOps.fetchLibraryCount(sectionKey, itemType).bind()
        }

    private suspend fun fetchNativeArtistDetails(
        rawId: String,
        sectionKey: String?,
    ): Either<MiruError, MediaItemDetails> =
        either {
            val resp = authSession.getNativeJson("/api/artist/${encodeSegment(rawId)}", resourceHint = rawId).bind()
            val dto = decodeJson<NavidromeArtistDto>(resp.body, rawId).bind()
            subsonicOps.rememberCoverArt(SubsonicMapper.artistKey(dto.id), "ar-${dto.id}")
            NavidromeMapper.toArtistDetails(dto, sectionKey)
        }

    private suspend fun fetchNativeAlbumDetails(
        rawId: String,
        sectionKey: String?,
    ): Either<MiruError, MediaItemDetails> =
        either {
            val resp = authSession.getNativeJson("/api/album/${encodeSegment(rawId)}", resourceHint = rawId).bind()
            val dto = decodeJson<NavidromeAlbumDto>(resp.body, rawId).bind()
            val coverArt = dto.coverArtId?.takeIf { it.isNotBlank() } ?: "al-${dto.id}"
            subsonicOps.rememberCoverArt(SubsonicMapper.albumKey(dto.id), coverArt)
            NavidromeMapper.toAlbumDetails(dto, sectionKey)
        }

    private suspend fun fetchNativeTrackDetails(
        rawId: String,
        sectionKey: String?,
    ): Either<MiruError, MediaItemDetails> =
        either {
            val resp = authSession.getNativeJson("/api/song/${encodeSegment(rawId)}", resourceHint = rawId).bind()
            val dto = decodeJson<NavidromeSongDto>(resp.body, rawId).bind()
            val coverArt = dto.albumId?.takeIf { it.isNotBlank() }?.let { "al-$it" } ?: "mf-${dto.id}"
            subsonicOps.rememberCoverArt(SubsonicMapper.trackKey(dto.id), coverArt)
            NavidromeMapper.toTrackDetails(dto, sectionKey)
        }

    private suspend fun fetchUnprefixedNativeDetails(
        rawId: String,
        sectionKey: String?,
    ): Either<MiruError, MediaItemDetails> =
        either {
            fetchNativeTrackDetails(rawId, sectionKey).fold(
                ifRight = { return@either it },
                ifLeft = { err -> if (err !is MiruError.NotFound) raise(err) },
            )
            fetchNativeAlbumDetails(rawId, sectionKey).fold(
                ifRight = { return@either it },
                ifLeft = { err -> if (err !is MiruError.NotFound) raise(err) },
            )
            fetchNativeArtistDetails(rawId, sectionKey).bind()
        }

    private suspend fun fetchNativeArtistAlbums(
        artistId: String,
        sectionKey: String?,
    ): Either<MiruError, List<MediaItemDetails>> =
        paginateNativeList<NavidromeAlbumDto>(
            endpoint = "/api/album",
            baseParams = listOf("artist_id" to artistId, "_sort" to "maxYear", "_order" to "ASC"),
            pageSize = MAX_CHILDREN_PAGE,
            resourceHint = artistId,
        ).map { dtos ->
            dtos.filter { it.id.isNotBlank() }.map { dto ->
                val coverArt = dto.coverArtId?.takeIf { it.isNotBlank() } ?: "al-${dto.id}"
                subsonicOps.rememberCoverArt(SubsonicMapper.albumKey(dto.id), coverArt)
                NavidromeMapper.toAlbumDetails(dto, sectionKey)
            }
        }

    private suspend fun fetchNativeArtistSongs(
        artistId: String,
        sectionKey: String?,
    ): Either<MiruError, List<MediaItemDetails>> =
        paginateNativeList<NavidromeSongDto>(
            endpoint = "/api/song",
            baseParams = listOf("artists_id" to artistId, "_sort" to "album", "_order" to "ASC"),
            pageSize = MAX_LEAVES_PAGE,
            resourceHint = artistId,
        ).map { dtos ->
            dtos.filter { it.id.isNotBlank() }.map { dto ->
                val coverArt = dto.albumId?.takeIf { it.isNotBlank() }?.let { "al-$it" } ?: "mf-${dto.id}"
                subsonicOps.rememberCoverArt(SubsonicMapper.trackKey(dto.id), coverArt)
                NavidromeMapper.toTrackDetails(dto, sectionKey)
            }
        }

    private suspend fun fetchNativeAlbumSongs(
        albumId: String,
        sectionKey: String?,
    ): Either<MiruError, List<MediaItemDetails>> =
        paginateNativeList<NavidromeSongDto>(
            endpoint = "/api/song",
            baseParams = listOf("album_id" to albumId, "_sort" to "album", "_order" to "ASC"),
            pageSize = MAX_CHILDREN_PAGE,
            resourceHint = albumId,
        ).map { dtos ->
            dtos.filter { it.id.isNotBlank() }.map { dto ->
                val coverArt = dto.albumId?.takeIf { it.isNotBlank() }?.let { "al-$it" } ?: "mf-${dto.id}"
                subsonicOps.rememberCoverArt(SubsonicMapper.trackKey(dto.id), coverArt)
                NavidromeMapper.toTrackDetails(dto, sectionKey)
            }
        }

    private suspend inline fun <reified T> paginateNativeList(
        endpoint: String,
        baseParams: List<Pair<String, String>>,
        pageSize: Int,
        resourceHint: String,
    ): Either<MiruError, List<T>> =
        either {
            val all = mutableListOf<T>()
            var start = 0L
            var pages = 0
            while (pages < MAX_CHILD_PAGES) {
                pages++
                val end = start + pageSize.toLong()
                val params = baseParams + listOf("_start" to start.toString(), "_end" to end.toString())
                val resp = authSession.getNativeJson(endpoint, params, resourceHint = resourceHint).bind()
                val dtos = decodeJson<List<T>>(resp.body, resourceHint).bind()
                all += dtos
                if (isLastNativePage(dtos.size, start, resp.totalCount, pageSize)) {
                    break
                }
                start += dtos.size.toLong()
            }
            all
        }

    private fun isCompleteNativeUserPage(
        pageCount: Int,
        start: Long,
        totalCount: Int?,
    ): Boolean =
        if (totalCount != null) {
            start + pageCount >= totalCount.toLong()
        } else {
            pageCount < USER_PAGE_SIZE
        }

    private fun isLastNativePage(
        pageCount: Int,
        start: Long,
        totalCount: Int?,
        pageSize: Int,
    ): Boolean =
        pageCount == 0 ||
            if (totalCount != null) {
                start + pageCount >= totalCount.toLong()
            } else {
                pageCount < pageSize
            }

    private inline fun <reified T> decodeJson(
        body: String,
        hint: String,
    ): Either<MiruError, T> =
        Either
            .catch { MiruJson.decodeFromString<T>(body) }
            .mapLeft { e ->
                val reason = authSession.sanitize(e.message ?: e::class.simpleName.orEmpty())
                MiruError.UpstreamUnavailable(
                    provider = PROVIDER_NAME,
                    message = "Malformed JSON from Navidrome ($hint): $reason",
                )
            }

    private fun encodeSegment(raw: String): String =
        URLEncoder.encode(raw, StandardCharsets.UTF_8).replace("+", "%20")

    companion object {
        const val PROVIDER_NAME = MediaServerProviderCatalog.NAVIDROME
        internal const val KEEPALIVE_PATH = "/api/keepalive/keepalive"
        private const val USER_PAGE_SIZE = 500
        private const val MAX_USER_PAGES = 100
        private const val MAX_CHILDREN_PAGE = 500
        private const val MAX_LEAVES_PAGE = 1_000
        private const val MAX_CHILD_PAGES = 50

        internal fun defaultNavidromeCoverArtId(ratingKey: String): String? {
            val parsed = SubsonicMapper.parseKey(ratingKey) ?: return null
            val rawId = parsed.second
            return when (parsed.first) {
                MediaType.ARTIST -> if (rawId.startsWith("ar-")) rawId else "ar-$rawId"
                MediaType.ALBUM -> if (rawId.startsWith("al-")) rawId else "al-$rawId"
                MediaType.TRACK ->
                    if (rawId.startsWith("mf-") || rawId.startsWith("al-") || rawId.startsWith("ar-")) {
                        rawId
                    } else {
                        "mf-$rawId"
                    }
                else -> null
            }
        }
    }
}
