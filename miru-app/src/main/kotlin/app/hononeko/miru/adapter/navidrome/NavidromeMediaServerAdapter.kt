package app.hononeko.miru.adapter.navidrome

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.LibraryItemType
import app.hononeko.miru.adapter.LibraryItemsPage
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.MediaServerProviderCatalog
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.MediaUser
import app.hononeko.miru.adapter.MediaUserRoster
import app.hononeko.miru.adapter.ServerCredentials
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.subsonic.SubsonicAuthSigner
import app.hononeko.miru.adapter.subsonic.SubsonicHttpClient
import app.hononeko.miru.adapter.subsonic.SubsonicMapper
import app.hononeko.miru.adapter.subsonic.SubsonicNowPlayingNormalizer
import app.hononeko.miru.adapter.subsonic.SubsonicOperations
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.left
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
@Suppress("TooManyFunctions")
class NavidromeMediaServerAdapter(
    private val authSession: NavidromeAuthSession,
    private val subsonicOps: SubsonicOperations,
    private val eventSource: Flow<MediaServerEvent> = emptyFlow(),
) : MediaServerAdapter {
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
    )

    private constructor(
        authSession: NavidromeAuthSession,
        httpClient: HttpClient,
        clientName: String,
        authSigner: SubsonicAuthSigner,
        nowPlayingNormalizer: SubsonicNowPlayingNormalizer,
        eventSource: Flow<MediaServerEvent>,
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
            ),
        eventSource = eventSource,
    )

    override val serverType: String = PROVIDER_NAME
    override val capabilities: MediaServerCapabilities =
        NavidromeMediaServerProvider.CAPABILITIES.copy(
            supportsRealtime = authSession.isNativeEnabled,
        )

    private val defaultSectionKeyRef = AtomicReference<String?>(null)

    override fun events(): Flow<MediaServerEvent> = eventSource

    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> =
        either {
            if (authSession.isNativeEnabled) {
                // Navidrome registers r.Get("/keepalive/*", ...) for React-Admin getOne('keepalive', { id });
                // bare /api/keepalive returns 404, and an explicit segment avoids reverse-proxy slash stripping.
                val keepAlive = authSession.getNativeJson(KEEPALIVE_PATH, resourceHint = "keepalive").bind()
                decodeJson<NavidromeKeepAliveDto>(keepAlive.body, "keepalive").bind()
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
            authSession
                .getNativeJson("/api/user", listOf("_start" to "0", "_end" to "500"), resourceHint = "users")
                .fold(
                    ifRight = { resp ->
                        val dtos = decodeJson<List<NavidromeUserDto>>(resp.body, "users").bind()
                        MediaUserRoster(
                            users = dtos.filter { it.userName.isNotBlank() || it.id.isNotBlank() }.map(NavidromeMapper::toMediaUser),
                            complete = true,
                        )
                    },
                    ifLeft = { err ->
                        if (err is MiruError.UpstreamAuthError && err.message.contains("403")) {
                            subsonicOps.fetchUserRoster().bind()
                        } else {
                            raise(err)
                        }
                    },
                )
        }

    override suspend fun fetchLibrarySections(): Either<MiruError, List<LibrarySectionInfo>> =
        subsonicOps.fetchLibrarySections().onRight { sections ->
            sections.firstOrNull()?.sectionKey?.let { defaultSectionKeyRef.set(it) }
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

                LibraryItemType.ARTIST -> fetchNativeTotalCount("/api/artist").bind()
                LibraryItemType.ALBUM, null -> fetchNativeTotalCount("/api/album").bind()
                LibraryItemType.TRACK -> fetchNativeTotalCount("/api/song").bind()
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
                ?: fetchLibrarySections().getOrNull()?.firstOrNull()?.sectionKey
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

    override suspend fun terminateSession(
        sessionId: String,
        reason: String,
    ): Either<MiruError, Unit> =
        MiruError
            .Conflict("Navidrome does not support remote stream termination.")
            .left()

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

            val end = start + size
            when (itemType) {
                LibraryItemType.MOVIE,
                LibraryItemType.SHOW,
                LibraryItemType.SEASON,
                LibraryItemType.EPISODE,
                -> LibraryItemsPage(totalSize = 0, offset = start, items = emptyList())

                LibraryItemType.ARTIST -> {
                    val params =
                        listOf(
                            "_start" to start.toString(),
                            "_end" to end.toString(),
                            "_sort" to "name",
                            "_order" to "ASC",
                        )
                    val resp = authSession.getNativeJson("/api/artist", params, resourceHint = "artists").bind()
                    val dtos = decodeJson<List<NavidromeArtistDto>>(resp.body, "artists").bind()
                    val items = dtos.filter { it.id.isNotBlank() }.map { NavidromeMapper.toArtistLibraryItem(it, validatedSection) }
                    LibraryItemsPage(totalSize = resp.totalCount ?: (start + items.size), offset = start, items = items)
                }

                LibraryItemType.ALBUM, null -> {
                    val params =
                        listOf(
                            "_start" to start.toString(),
                            "_end" to end.toString(),
                            "_sort" to if (newestFirst) "createdAt" else "name",
                            "_order" to if (newestFirst) "DESC" else "ASC",
                        )
                    val resp = authSession.getNativeJson("/api/album", params, resourceHint = "albums").bind()
                    val dtos = decodeJson<List<NavidromeAlbumDto>>(resp.body, "albums").bind()
                    val items = dtos.filter { it.id.isNotBlank() }.map { NavidromeMapper.toAlbumLibraryItem(it, validatedSection) }
                    LibraryItemsPage(totalSize = resp.totalCount ?: (start + items.size), offset = start, items = items)
                }

                LibraryItemType.TRACK -> {
                    val params =
                        listOf(
                            "_start" to start.toString(),
                            "_end" to end.toString(),
                            "_sort" to if (newestFirst) "createdAt" else "title",
                            "_order" to if (newestFirst) "DESC" else "ASC",
                        )
                    val resp = authSession.getNativeJson("/api/song", params, resourceHint = "songs").bind()
                    val dtos = decodeJson<List<NavidromeSongDto>>(resp.body, "songs").bind()
                    val items = dtos.filter { it.id.isNotBlank() }.map { NavidromeMapper.toTrackLibraryItem(it, validatedSection) }
                    LibraryItemsPage(totalSize = resp.totalCount ?: (start + items.size), offset = start, items = items)
                }
            }
        }

    private suspend fun fetchNativeTotalCount(endpoint: String): Either<MiruError, Int> =
        either {
            val resp =
                authSession
                    .getNativeJson(endpoint, listOf("_start" to "0", "_end" to "1"), resourceHint = endpoint)
                    .bind()
            resp.totalCount ?: decodeJson<List<NavidromeArtistDto>>(resp.body, endpoint).getOrNull()?.size ?: 0
        }

    private suspend fun fetchNativeArtistDetails(
        rawId: String,
        sectionKey: String?,
    ): Either<MiruError, MediaItemDetails> =
        either {
            val resp = authSession.getNativeJson("/api/artist/${encodeSegment(rawId)}", resourceHint = rawId).bind()
            val dto = decodeJson<NavidromeArtistDto>(resp.body, rawId).bind()
            NavidromeMapper.toArtistDetails(dto, sectionKey)
        }

    private suspend fun fetchNativeAlbumDetails(
        rawId: String,
        sectionKey: String?,
    ): Either<MiruError, MediaItemDetails> =
        either {
            val resp = authSession.getNativeJson("/api/album/${encodeSegment(rawId)}", resourceHint = rawId).bind()
            val dto = decodeJson<NavidromeAlbumDto>(resp.body, rawId).bind()
            NavidromeMapper.toAlbumDetails(dto, sectionKey)
        }

    private suspend fun fetchNativeTrackDetails(
        rawId: String,
        sectionKey: String?,
    ): Either<MiruError, MediaItemDetails> =
        either {
            val resp = authSession.getNativeJson("/api/song/${encodeSegment(rawId)}", resourceHint = rawId).bind()
            val dto = decodeJson<NavidromeSongDto>(resp.body, rawId).bind()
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
        either {
            val params =
                listOf(
                    "artist_id" to artistId,
                    "_start" to "0",
                    "_end" to MAX_CHILDREN_PAGE.toString(),
                    "_sort" to "maxYear",
                    "_order" to "ASC",
                )
            val resp = authSession.getNativeJson("/api/album", params, resourceHint = artistId).bind()
            val dtos = decodeJson<List<NavidromeAlbumDto>>(resp.body, artistId).bind()
            dtos.filter { it.id.isNotBlank() }.map { NavidromeMapper.toAlbumDetails(it, sectionKey) }
        }

    private suspend fun fetchNativeArtistSongs(
        artistId: String,
        sectionKey: String?,
    ): Either<MiruError, List<MediaItemDetails>> =
        either {
            val params =
                listOf(
                    "artist_id" to artistId,
                    "_start" to "0",
                    "_end" to MAX_LEAVES_PAGE.toString(),
                    "_sort" to "album",
                    "_order" to "ASC",
                )
            val resp = authSession.getNativeJson("/api/song", params, resourceHint = artistId).bind()
            val dtos = decodeJson<List<NavidromeSongDto>>(resp.body, artistId).bind()
            dtos.filter { it.id.isNotBlank() }.map { NavidromeMapper.toTrackDetails(it, sectionKey) }
        }

    private suspend fun fetchNativeAlbumSongs(
        albumId: String,
        sectionKey: String?,
    ): Either<MiruError, List<MediaItemDetails>> =
        either {
            val params =
                listOf(
                    "album_id" to albumId,
                    "_start" to "0",
                    "_end" to MAX_CHILDREN_PAGE.toString(),
                    "_sort" to "trackNumber",
                    "_order" to "ASC",
                )
            val resp = authSession.getNativeJson("/api/song", params, resourceHint = albumId).bind()
            val dtos = decodeJson<List<NavidromeSongDto>>(resp.body, albumId).bind()
            dtos.filter { it.id.isNotBlank() }.map { NavidromeMapper.toTrackDetails(it, sectionKey) }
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
                    cause = e,
                )
            }

    private fun encodeSegment(raw: String): String =
        URLEncoder.encode(raw, StandardCharsets.UTF_8).replace("+", "%20")

    companion object {
        const val PROVIDER_NAME = MediaServerProviderCatalog.NAVIDROME
        internal const val KEEPALIVE_PATH = "/api/keepalive/keepalive"
        private const val MAX_CHILDREN_PAGE = 500
        private const val MAX_LEAVES_PAGE = 1_000
    }
}
