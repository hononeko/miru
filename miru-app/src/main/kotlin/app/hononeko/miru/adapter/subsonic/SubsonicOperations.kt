package app.hononeko.miru.adapter.subsonic

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.LibraryItemInfo
import app.hononeko.miru.adapter.LibraryItemType
import app.hononeko.miru.adapter.LibraryItemsPage
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.MediaUser
import app.hononeko.miru.adapter.MediaUserLibraryAccess
import app.hononeko.miru.adapter.MediaUserRoster
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.http.MAX_ARTWORK_DIMENSION
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/**
 * Reusable Subsonic / OpenSubsonic protocol operations shared by both the generic OpenSubsonic
 * adapter and Navidrome (for `/rest/getNowPlaying`, `/rest/getCoverArt`, and `TOKEN`-only fallback).
 */
@Suppress("TooManyFunctions")
class SubsonicOperations(
    private val client: SubsonicHttpClient,
    private val defaultDisplayName: String,
    private val authenticatedUsername: String? = null,
    private val nowPlayingNormalizer: SubsonicNowPlayingNormalizer = SubsonicNowPlayingNormalizer(),
) {
    private val supportsPlaybackReportFlag = AtomicBoolean(false)
    private val defaultSectionKeyRef = AtomicReference<String?>(null)

    val supportsPlaybackReport: Boolean
        get() = supportsPlaybackReportFlag.get()

    suspend fun checkHealth(): Either<MiruError, ServerIdentity> =
        either {
            val ping = client.getJson("ping").bind()
            if (ping.openSubsonic == true) {
                probeOpenSubsonicExtensions()
            }
            SubsonicMapper.toServerIdentity(
                response = ping,
                baseUrl = client.normalizedBaseUrl,
                defaultName = defaultDisplayName,
            )
        }

    suspend fun probeOpenSubsonicExtensions(): Set<String> {
        val response = client.getJson("getOpenSubsonicExtensions").getOrNull() ?: return emptySet()
        val names =
            response.openSubsonicExtensions
                .orEmpty()
                .mapNotNull { ext -> ext.name.trim().takeIf { it.isNotEmpty() } }
                .toSet()
        val hasPlaybackReport = names.any { it.equals("playbackReport", ignoreCase = true) }
        supportsPlaybackReportFlag.set(hasPlaybackReport)
        return names
    }

    suspend fun fetchActiveSessions(sectionKeyOverride: String? = null): Either<MiruError, List<ActiveStreamSnapshot>> =
        either {
            val response = client.getJson("getNowPlaying").bind()
            val entries = response.nowPlaying?.entry.orEmpty()
            nowPlayingNormalizer.normalize(
                entries = entries,
                supportsPlaybackReport = supportsPlaybackReportFlag.get(),
                defaultSectionKey = sectionKeyOverride ?: defaultSectionKeyRef.get(),
            )
        }

    suspend fun fetchUserRoster(): Either<MiruError, MediaUserRoster> =
        either {
            val (dtos, complete) = fetchSubsonicUsers().bind()
            MediaUserRoster(
                users = dtos.map(SubsonicMapper::toMediaUser),
                complete = complete,
            )
        }

    suspend fun fetchUsers(): Either<MiruError, List<MediaUser>> = fetchUserRoster().map { it.users }

    suspend fun fetchUserLibraryAccess(): Either<MiruError, List<MediaUserLibraryAccess>> =
        either {
            val (dtos, _) = fetchSubsonicUsers().bind()
            dtos.map(SubsonicMapper::toUserLibraryAccess)
        }

    suspend fun fetchLibrarySections(): Either<MiruError, List<LibrarySectionInfo>> =
        either {
            val response = client.getJson("getMusicFolders").bind()
            val sections = response.musicFolders?.musicFolder.orEmpty().map(SubsonicMapper::toLibrarySection)
            sections.firstOrNull()?.sectionKey?.let { defaultSectionKeyRef.set(it) }
            sections
        }

    suspend fun fetchLibraryCount(
        sectionKey: String,
        itemType: LibraryItemType? = null,
    ): Either<MiruError, Int> =
        either {
            val validatedSection = validateId(sectionKey, "sectionKey").bind()
            when (itemType) {
                LibraryItemType.MOVIE,
                LibraryItemType.SHOW,
                LibraryItemType.SEASON,
                LibraryItemType.EPISODE,
                -> 0

                LibraryItemType.ARTIST -> fetchArtists(validatedSection).bind().size
                LibraryItemType.ALBUM, null -> countAlbums(validatedSection).bind()
                LibraryItemType.TRACK -> countTracks(validatedSection).bind()
            }
        }

    suspend fun fetchLibraryItems(
        sectionKey: String,
        start: Int = 0,
        size: Int = 100,
        itemType: LibraryItemType? = null,
    ): Either<MiruError, LibraryItemsPage> =
        fetchLibraryItemsInternal(
            sectionKey = sectionKey,
            start = start,
            size = size,
            itemType = itemType,
            albumListType = ALBUM_LIST_ALPHABETICAL,
        )

    suspend fun fetchRecentLibraryItems(
        sectionKey: String,
        start: Int = 0,
        size: Int = 100,
        itemType: LibraryItemType? = null,
    ): Either<MiruError, LibraryItemsPage> =
        fetchLibraryItemsInternal(
            sectionKey = sectionKey,
            start = start,
            size = size,
            itemType = itemType,
            albumListType = ALBUM_LIST_NEWEST,
        )

    suspend fun fetchMediaDetails(ratingKey: String): Either<MiruError, MediaItemDetails> =
        either {
            val validatedKey = validateId(ratingKey, "ratingKey").bind()
            val parsed = SubsonicMapper.parseKey(validatedKey)
            val details =
                when (parsed?.first) {
                    MediaType.ARTIST -> fetchArtistDetails(parsed.second).bind()
                    MediaType.ALBUM -> fetchAlbumDetails(parsed.second).bind()
                    MediaType.TRACK -> fetchTrackDetails(parsed.second).bind()
                    else -> fetchUnprefixedDetails(validatedKey).bind()
                }
            val sectionId = details.librarySectionId ?: defaultSectionKeyRef.get()
            if (sectionId != null && details.librarySectionId == null) {
                details.copy(librarySectionId = sectionId)
            } else {
                details
            }
        }

    suspend fun fetchMediaChildren(
        ratingKey: String,
        allLeaves: Boolean = false,
    ): Either<MiruError, List<MediaItemDetails>> =
        either {
            val validatedKey = validateId(ratingKey, "ratingKey").bind()
            val parsed = SubsonicMapper.parseKey(validatedKey)
            when (parsed?.first) {
                MediaType.ARTIST -> fetchArtistChildren(parsed.second, allLeaves).bind()
                MediaType.ALBUM -> fetchAlbumTracks(parsed.second).bind()
                MediaType.TRACK -> emptyList()
                else -> fetchUnprefixedChildren(validatedKey, allLeaves).bind()
            }
        }

    suspend fun fetchMediaSectionKey(ratingKey: String): Either<MiruError, String?> =
        either {
            val details = fetchMediaDetails(ratingKey).bind()
            details.librarySectionId
                ?: defaultSectionKeyRef.get()
                ?: fetchLibrarySections().getOrNull()?.firstOrNull()?.sectionKey
        }

    fun mediaArtworkPath(
        ratingKey: String,
        isBackdrop: Boolean,
    ): String? = SubsonicMapper.artworkPathForRatingKey(ratingKey, isBackdrop = isBackdrop)

    suspend fun fetchArtwork(
        path: String,
        width: Int? = null,
        height: Int? = null,
    ): Either<MiruError, ArtworkData> =
        either {
            val validatedPath = validateArtworkParams(path = path, width = width, height = height).bind()
            val coverArtId =
                SubsonicMapper.extractCoverArtIdFromPath(validatedPath)
                    ?: raise(
                        MiruError.ValidationError(
                            message = "Invalid Subsonic cover art path",
                            fieldErrors = mapOf("path" to "must start with /rest/getCoverArt/<id>"),
                        ),
                    )
            val requestedSize = listOfNotNull(width, height).maxOrNull()
            client.getCoverArt(coverArtId = coverArtId, size = requestedSize).bind()
        }

    private suspend fun fetchSubsonicUsers(): Either<MiruError, Pair<List<SubsonicUserDto>, Boolean>> =
        either {
            client.getJson("getUsers").fold(
                ifRight = { response ->
                    val users = response.users?.user.orEmpty().filter { it.username.isNotBlank() }
                    users to true
                },
                ifLeft = { err ->
                    if (err is MiruError.Forbidden) {
                        val params =
                            authenticatedUsername
                                ?.trim()
                                ?.takeIf { it.isNotEmpty() }
                                ?.let { listOf("username" to it) }
                                .orEmpty()
                        val single = client.getJson("getUser", params).bind()
                        val user = single.user?.takeIf { it.username.isNotBlank() }
                        listOfNotNull(user) to false
                    } else {
                        raise(err)
                    }
                },
            )
        }

    private suspend fun fetchLibraryItemsInternal(
        sectionKey: String,
        start: Int,
        size: Int,
        itemType: LibraryItemType?,
        albumListType: String,
    ): Either<MiruError, LibraryItemsPage> =
        either {
            val validatedSection = validateId(sectionKey, "sectionKey").bind()
            validatePagination(start = start, size = size).bind()

            when (itemType) {
                LibraryItemType.MOVIE,
                LibraryItemType.SHOW,
                LibraryItemType.SEASON,
                LibraryItemType.EPISODE,
                -> LibraryItemsPage(totalSize = 0, offset = start, items = emptyList())

                LibraryItemType.ARTIST -> {
                    val allArtists = fetchArtists(validatedSection).bind()
                    val slice =
                        allArtists
                            .drop(start)
                            .take(size)
                            .map { SubsonicMapper.toArtistLibraryItem(it, validatedSection) }
                    LibraryItemsPage(totalSize = allArtists.size, offset = start, items = slice)
                }

                LibraryItemType.ALBUM, null -> {
                    val effectiveSize = size.coerceAtMost(MAX_SUBSONIC_PAGE_SIZE)
                    val albums =
                        fetchAlbumListPage(
                            sectionKey = validatedSection,
                            listType = albumListType,
                            offset = start,
                            size = effectiveSize,
                        ).bind()
                    val mapped = albums.map { SubsonicMapper.toAlbumLibraryItem(it, validatedSection) }
                    val reportedTotal =
                        if (mapped.size >= effectiveSize && mapped.isNotEmpty()) {
                            start + mapped.size + 1
                        } else {
                            start + mapped.size
                        }
                    LibraryItemsPage(totalSize = reportedTotal, offset = start, items = mapped)
                }

                LibraryItemType.TRACK ->
                    fetchTrackPage(
                        sectionKey = validatedSection,
                        albumListType = albumListType,
                        start = start,
                        size = size,
                    ).bind()
            }
        }

    private suspend fun fetchArtists(sectionKey: String): Either<MiruError, List<SubsonicArtistDto>> =
        client
            .getJson("getArtists", listOf("musicFolderId" to sectionKey))
            .map { response ->
                response.artists
                    ?.index
                    .orEmpty()
                    .flatMap { it.artist }
                    .filter { it.id.isNotBlank() }
            }

    private suspend fun fetchAlbumListPage(
        sectionKey: String,
        listType: String,
        offset: Int,
        size: Int,
    ): Either<MiruError, List<SubsonicAlbumDto>> =
        client
            .getJson(
                "getAlbumList2",
                listOf(
                    "type" to listType,
                    "size" to size.coerceIn(1, MAX_SUBSONIC_PAGE_SIZE).toString(),
                    "offset" to offset.coerceAtLeast(0).toString(),
                    "musicFolderId" to sectionKey,
                ),
            ).map { response ->
                response.albumList2?.album.orEmpty().filter { it.id.isNotBlank() }
            }

    private suspend fun countAlbums(sectionKey: String): Either<MiruError, Int> =
        either {
            var total = 0
            var offset = 0
            var pages = 0
            while (pages < MAX_COUNT_PAGES) {
                pages++
                val page =
                    fetchAlbumListPage(
                        sectionKey = sectionKey,
                        listType = ALBUM_LIST_ALPHABETICAL,
                        offset = offset,
                        size = MAX_SUBSONIC_PAGE_SIZE,
                    ).bind()
                total += page.size
                if (page.size < MAX_SUBSONIC_PAGE_SIZE) break
                offset += page.size
            }
            total
        }

    private suspend fun countTracks(sectionKey: String): Either<MiruError, Int> =
        either {
            var total = 0
            var offset = 0
            var pages = 0
            while (pages < MAX_COUNT_PAGES) {
                pages++
                val albums =
                    fetchAlbumListPage(
                        sectionKey = sectionKey,
                        listType = ALBUM_LIST_ALPHABETICAL,
                        offset = offset,
                        size = MAX_SUBSONIC_PAGE_SIZE,
                    ).bind()
                for (album in albums) {
                    val directCount = album.songCount
                    if (directCount != null && directCount >= 0) {
                        total += directCount
                    } else {
                        val detail = client.getJson("getAlbum", listOf("id" to album.id)).bind()
                        total += detail.album?.song?.size ?: 0
                    }
                }
                if (albums.size < MAX_SUBSONIC_PAGE_SIZE) break
                offset += albums.size
            }
            total
        }

    private suspend fun fetchTrackPage(
        sectionKey: String,
        albumListType: String,
        start: Int,
        size: Int,
    ): Either<MiruError, LibraryItemsPage> =
        either {
            val collected = mutableListOf<LibraryItemInfo>()
            var seen = 0
            var albumOffset = 0
            var hasMore = false
            var pages = 0
            while (pages < MAX_COUNT_PAGES) {
                pages++
                val albums =
                    fetchAlbumListPage(
                        sectionKey = sectionKey,
                        listType = albumListType,
                        offset = albumOffset,
                        size = TRACK_ALBUM_BATCH_SIZE,
                    ).bind()
                if (albums.isEmpty()) break
                for (album in albums) {
                    val knownCount = album.songCount
                    if (knownCount != null && knownCount >= 0 && seen + knownCount <= start) {
                        seen += knownCount
                        continue
                    }
                    val detail = client.getJson("getAlbum", listOf("id" to album.id)).bind()
                    val songs = detail.album?.song.orEmpty().filter { it.id.isNotBlank() }
                    for (song in songs) {
                        if (seen >= start && collected.size < size) {
                            collected += SubsonicMapper.toTrackLibraryItem(song, sectionKey)
                        } else if (collected.size >= size) {
                            hasMore = true
                        }
                        seen++
                    }
                    if (collected.size >= size && hasMore) break
                }
                if (collected.size >= size) {
                    if (albums.size >= TRACK_ALBUM_BATCH_SIZE) hasMore = true
                    break
                }
                if (albums.size < TRACK_ALBUM_BATCH_SIZE) break
                albumOffset += albums.size
            }
            val reportedTotal = if (hasMore) start + collected.size + 1 else seen
            LibraryItemsPage(totalSize = reportedTotal, offset = start, items = collected)
        }

    private suspend fun fetchArtistDetails(rawId: String): Either<MiruError, MediaItemDetails> =
        either {
            val response = client.getJson("getArtist", listOf("id" to rawId)).bind()
            val dto = response.artist ?: raise(MiruError.NotFound(resource = "Artist", id = rawId))
            SubsonicMapper.toArtistDetails(dto)
        }

    private suspend fun fetchAlbumDetails(rawId: String): Either<MiruError, MediaItemDetails> =
        either {
            val response = client.getJson("getAlbum", listOf("id" to rawId)).bind()
            val dto = response.album ?: raise(MiruError.NotFound(resource = "Album", id = rawId))
            SubsonicMapper.toAlbumDetails(dto)
        }

    private suspend fun fetchTrackDetails(rawId: String): Either<MiruError, MediaItemDetails> =
        either {
            val response = client.getJson("getSong", listOf("id" to rawId)).bind()
            val dto = response.song ?: raise(MiruError.NotFound(resource = "Track", id = rawId))
            SubsonicMapper.toTrackDetails(dto)
        }

    private suspend fun fetchUnprefixedDetails(rawId: String): Either<MiruError, MediaItemDetails> =
        either {
            fetchTrackDetails(rawId).fold(
                ifRight = { return@either it },
                ifLeft = { err -> if (err !is MiruError.NotFound) raise(err) },
            )
            fetchAlbumDetails(rawId).fold(
                ifRight = { return@either it },
                ifLeft = { err -> if (err !is MiruError.NotFound) raise(err) },
            )
            fetchArtistDetails(rawId).bind()
        }

    private suspend fun fetchArtistChildren(
        rawId: String,
        allLeaves: Boolean,
    ): Either<MiruError, List<MediaItemDetails>> =
        either {
            val response = client.getJson("getArtist", listOf("id" to rawId)).bind()
            val artist = response.artist ?: raise(MiruError.NotFound(resource = "Artist", id = rawId))
            if (!allLeaves) {
                artist.album.filter { it.id.isNotBlank() }.map(SubsonicMapper::toAlbumSummaryDetails)
            } else {
                artist.album
                    .filter { it.id.isNotBlank() }
                    .flatMap { album -> fetchAlbumTracks(album.id).bind() }
            }
        }

    private suspend fun fetchAlbumTracks(rawId: String): Either<MiruError, List<MediaItemDetails>> =
        either {
            val response = client.getJson("getAlbum", listOf("id" to rawId)).bind()
            val album = response.album ?: raise(MiruError.NotFound(resource = "Album", id = rawId))
            album.song.filter { it.id.isNotBlank() }.map(SubsonicMapper::toTrackDetails)
        }

    private suspend fun fetchUnprefixedChildren(
        rawId: String,
        allLeaves: Boolean,
    ): Either<MiruError, List<MediaItemDetails>> =
        either {
            fetchAlbumTracks(rawId).fold(
                ifRight = { return@either it },
                ifLeft = { err -> if (err !is MiruError.NotFound) raise(err) },
            )
            fetchArtistChildren(rawId, allLeaves).bind()
        }

    companion object {
        const val ALBUM_LIST_ALPHABETICAL = "alphabeticalByName"
        const val ALBUM_LIST_NEWEST = "newest"
        private const val MAX_SUBSONIC_PAGE_SIZE = 500
        private const val TRACK_ALBUM_BATCH_SIZE = 50
        private const val MAX_COUNT_PAGES = 200
        private const val ASCII_SPACE = 0x20
        private const val ASCII_DEL = 0x7F

        fun validateId(
            id: String,
            fieldName: String,
        ): Either<MiruError.ValidationError, String> =
            either {
                val trimmed = id.trim()
                ensure(
                    trimmed.isNotEmpty() &&
                        !hasControlChars(id) &&
                        '/' !in trimmed &&
                        '\\' !in trimmed &&
                        ".." !in trimmed,
                ) {
                    MiruError.ValidationError(
                        message = "Invalid $fieldName",
                        fieldErrors = mapOf(fieldName to "must be a non-empty identifier without path separators"),
                    )
                }
                trimmed
            }

        fun validatePagination(
            start: Int,
            size: Int,
        ): Either<MiruError.ValidationError, Unit> =
            either {
                ensure(start >= 0) {
                    MiruError.ValidationError(
                        message = "Invalid pagination offset",
                        fieldErrors = mapOf("start" to "must be greater than or equal to 0"),
                    )
                }
                ensure(size > 0) {
                    MiruError.ValidationError(
                        message = "Invalid pagination size",
                        fieldErrors = mapOf("size" to "must be greater than 0"),
                    )
                }
            }

        fun validateArtworkParams(
            path: String,
            width: Int?,
            height: Int?,
        ): Either<MiruError.ValidationError, String> =
            either {
                val trimmed = path.trim()
                val lower = trimmed.lowercase(Locale.ROOT)
                val invalid =
                    trimmed.isEmpty() ||
                        !trimmed.startsWith("/") ||
                        trimmed.startsWith("//") ||
                        '\\' in trimmed ||
                        hasControlChars(trimmed) ||
                        ".." in lower ||
                        "%2e" in lower ||
                        "%2f" in lower ||
                        "%5c" in lower
                ensure(!invalid) {
                    MiruError.ValidationError(
                        message = "Invalid artwork path",
                        fieldErrors = mapOf("path" to "must be a safe relative path starting with '/'"),
                    )
                }
                if (width != null) {
                    ensure(width in 1..MAX_ARTWORK_DIMENSION) {
                        MiruError.ValidationError(
                            message = "Invalid artwork width",
                            fieldErrors = mapOf("width" to "must be between 1 and $MAX_ARTWORK_DIMENSION"),
                        )
                    }
                }
                if (height != null) {
                    ensure(height in 1..MAX_ARTWORK_DIMENSION) {
                        MiruError.ValidationError(
                            message = "Invalid artwork height",
                            fieldErrors = mapOf("height" to "must be between 1 and $MAX_ARTWORK_DIMENSION"),
                        )
                    }
                }
                trimmed
            }

        private fun hasControlChars(value: String): Boolean =
            value.any { ch -> ch.code < ASCII_SPACE || ch.code == ASCII_DEL }
    }
}
