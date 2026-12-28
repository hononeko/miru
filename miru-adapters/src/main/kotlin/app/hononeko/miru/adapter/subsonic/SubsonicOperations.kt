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
import app.hononeko.miru.domain.BoundedTtlCache
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import io.ktor.http.HttpStatusCode
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeMark
import kotlin.time.TimeSource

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
    private val defaultCoverArtIdResolver: ((String) -> String?)? = null,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val extensionProbeRetryCooldown: Duration = DEFAULT_EXTENSION_PROBE_RETRY_COOLDOWN,
    private val stableMachineId: String? = null,
) {
    private val supportsPlaybackReportFlag = AtomicBoolean(false)
    private val extensionsProbed = AtomicBoolean(false)
    private val lastExtensionProbeFailureRef = AtomicReference<TimeMark?>(null)
    private val defaultSectionKeyRef = AtomicReference<String?>(null)
    private val cacheOriginMark = timeSource.markNow()
    private val cacheClockMs: () -> Long = { cacheOriginMark.elapsedNow().inWholeMilliseconds }
    private val coverArtByRatingKey =
        BoundedTtlCache<String, String>(
            maxEntries = MAX_COVER_ART_CACHE_ENTRIES,
            initialCapacity = COVER_ART_CACHE_INITIAL_CAPACITY,
        )
    private val observedAlbumSongCounts =
        BoundedTtlCache<String, Int>(
            maxEntries = MAX_OBSERVED_ALBUM_COUNT_ENTRIES,
            defaultTtlMs = SYNC_SNAPSHOT_CACHE_TTL_MS,
            clock = cacheClockMs,
            initialCapacity = OBSERVED_ALBUM_COUNT_INITIAL_CAPACITY,
        )
    private val artistListCacheLock = Any()
    private val artistListGenerationSeq = AtomicLong(0L)
    private val artistListGenerations =
        BoundedTtlCache<String, Long>(
            maxEntries = MAX_GENERATION_CACHE_ENTRIES,
            initialCapacity = ARTIST_CACHE_INITIAL_CAPACITY,
        )
    private val artistListCache =
        BoundedTtlCache<String, List<SubsonicArtistDto>>(
            maxEntries = MAX_ARTIST_CACHE_SECTIONS,
            defaultTtlMs = SYNC_SNAPSHOT_CACHE_TTL_MS,
            clock = cacheClockMs,
            initialCapacity = ARTIST_CACHE_INITIAL_CAPACITY,
        )
    private val trackCursorLock = Any()
    private val trackCursorGenerationSeq = AtomicLong(0L)
    private val trackCursorGenerations =
        BoundedTtlCache<TrackCursorKey, Long>(
            maxEntries = MAX_GENERATION_CACHE_ENTRIES,
            initialCapacity = TRACK_CURSOR_INITIAL_CAPACITY,
        )
    private val trackCursorCache =
        BoundedTtlCache<TrackCursorKey, TrackCursorCheckpoint>(
            maxEntries = MAX_TRACK_CURSOR_ENTRIES,
            defaultTtlMs = SYNC_SNAPSHOT_CACHE_TTL_MS,
            clock = cacheClockMs,
            initialCapacity = TRACK_CURSOR_INITIAL_CAPACITY,
        )

    val supportsPlaybackReport: Boolean
        get() = supportsPlaybackReportFlag.get()

    val defaultSingleSectionKey: String?
        get() = defaultSectionKeyRef.get()

    fun rememberCoverArt(
        ratingKey: String,
        coverArtId: String?,
    ) {
        val trimmedKey = ratingKey.trim()
        val trimmedArt = coverArtId?.trim()?.takeIf { it.isNotEmpty() } ?: return
        if (trimmedKey.isEmpty()) return
        coverArtByRatingKey.put(trimmedKey, trimmedArt)
    }

    private fun lookupRememberedCoverArt(ratingKey: String): String? = coverArtByRatingKey.get(ratingKey.trim())

    private fun <K : Any> resolveKeyGeneration(
        generations: BoundedTtlCache<K, Long>,
        seq: AtomicLong,
        key: K,
        advance: Boolean,
    ): Long {
        if (advance) {
            val next = seq.incrementAndGet()
            generations.put(key, next)
            return next
        }
        return generations.get(key)
            ?: seq.incrementAndGet().also { next -> generations.put(key, next) }
    }

    private fun rememberObservedAlbumSongCount(
        albumId: String,
        songCount: Int,
    ) {
        observedAlbumSongCounts.put(albumId, songCount)
    }

    private fun lookupObservedAlbumSongCount(albumId: String): Int? = observedAlbumSongCounts.get(albumId)

    suspend fun checkHealth(): Either<MiruError, ServerIdentity> =
        either {
            val ping = client.getJson("ping").bind()
            if (ping.openSubsonic == true) {
                probeOpenSubsonicExtensions()
            } else {
                supportsPlaybackReportFlag.set(false)
                extensionsProbed.set(true)
                lastExtensionProbeFailureRef.set(null)
            }
            SubsonicMapper.toServerIdentity(
                response = ping,
                baseUrl = client.normalizedBaseUrl,
                defaultName = defaultDisplayName,
                stableMachineId = stableMachineId,
            )
        }

    suspend fun probeOpenSubsonicExtensions(): Set<String> {
        val result = client.getJsonDetailed("getOpenSubsonicExtensions")
        val response =
            result.fold(
                ifLeft = { failure ->
                    if (isDeterministicUnsupportedExtensionFailure(failure)) {
                        supportsPlaybackReportFlag.set(false)
                        extensionsProbed.set(true)
                        lastExtensionProbeFailureRef.set(null)
                    } else {
                        lastExtensionProbeFailureRef.set(timeSource.markNow())
                    }
                    return emptySet()
                },
                ifRight = { it },
            )
        val names =
            response.openSubsonicExtensions
                .orEmpty()
                .mapNotNull { ext -> ext.name.trim().takeIf { it.isNotEmpty() } }
                .toSet()
        val hasPlaybackReport = names.any { it.equals("playbackReport", ignoreCase = true) }
        supportsPlaybackReportFlag.set(hasPlaybackReport)
        extensionsProbed.set(true)
        lastExtensionProbeFailureRef.set(null)
        return names
    }

    private fun shouldProbeExtensions(): Boolean {
        if (extensionsProbed.get()) return false
        val lastFailure = lastExtensionProbeFailureRef.get() ?: return true
        return lastFailure.elapsedNow() >= extensionProbeRetryCooldown
    }

    private fun isDeterministicUnsupportedExtensionFailure(failure: SubsonicHttpClient.JsonCallFailure): Boolean =
        when {
            failure.error is MiruError.NotFound || failure.error is MiruError.Forbidden -> true
            failure.httpStatus in DETERMINISTIC_UNSUPPORTED_HTTP_STATUSES -> true
            failure.subsonicErrorCode in DETERMINISTIC_UNSUPPORTED_SUBSONIC_CODES -> true
            else -> false
        }

    suspend fun fetchActiveSessions(sectionKeyOverride: String? = null): Either<MiruError, List<ActiveStreamSnapshot>> =
        either {
            if (shouldProbeExtensions()) {
                probeOpenSubsonicExtensions()
            }
            val response = client.getJson("getNowPlaying").bind()
            val entries = response.nowPlaying?.entry.orEmpty()
            entries.forEach { entry ->
                if (entry.id.isNotBlank()) {
                    rememberCoverArt(SubsonicMapper.trackKey(entry.id), entry.coverArt ?: entry.albumId)
                    entry.albumId?.takeIf { it.isNotBlank() }?.let { albumId ->
                        rememberCoverArt(SubsonicMapper.albumKey(albumId), entry.coverArt ?: albumId)
                    }
                }
            }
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
            val sections =
                response.musicFolders
                    ?.musicFolder
                    .orEmpty()
                    .filter { it.id.isNotBlank() }
                    .map(SubsonicMapper::toLibrarySection)
            // Only cache an unambiguous default section key when the server has a single music folder.
            defaultSectionKeyRef.set(sections.singleOrNull()?.sectionKey)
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
                ?: fetchLibrarySections().getOrNull()?.singleOrNull()?.sectionKey
        }

    fun mediaArtworkPath(
        ratingKey: String,
        isBackdrop: Boolean,
    ): String? {
        val trimmedKey = ratingKey.trim().takeIf { it.isNotEmpty() } ?: return null
        val cachedCoverArt = lookupRememberedCoverArt(trimmedKey)
        if (cachedCoverArt != null) {
            return SubsonicMapper.artworkPathForCoverArtId(cachedCoverArt, isBackdrop = isBackdrop)
        }
        val providerDefault = defaultCoverArtIdResolver?.invoke(trimmedKey)
        if (providerDefault != null) {
            return SubsonicMapper.artworkPathForCoverArtId(providerDefault, isBackdrop = isBackdrop)
        }
        // Preserve typed keys (artist:/album:/track:) on cold cache misses so fetchArtwork can resolve the
        // server's actual coverArt ID via metadata lookup before requesting /rest/getCoverArt.
        return if (SubsonicMapper.parseKey(trimmedKey) != null) {
            SubsonicMapper.artworkPathForCoverArtId(trimmedKey, isBackdrop = isBackdrop)
        } else {
            SubsonicMapper.artworkPathForRatingKey(trimmedKey, isBackdrop = isBackdrop)
        }
    }

    suspend fun fetchArtwork(
        path: String,
        width: Int? = null,
        height: Int? = null,
    ): Either<MiruError, ArtworkData> =
        either {
            val validatedPath = validateArtworkParams(path = path, width = width, height = height).bind()
            val extractedId =
                SubsonicMapper.extractCoverArtIdFromPath(validatedPath)
                    ?: raise(
                        MiruError.ValidationError(
                            message = "Invalid Subsonic cover art path",
                            fieldErrors = mapOf("path" to "must start with /rest/getCoverArt/<id>"),
                        ),
                    )
            val coverArtId = resolveCoverArtId(extractedId)
            val requestedSize = listOfNotNull(width, height).maxOrNull()
            client.getCoverArt(coverArtId = coverArtId, size = requestedSize).bind()
        }

    private suspend fun resolveCoverArtId(extractedId: String): String {
        val parsed = SubsonicMapper.parseKey(extractedId) ?: return extractedId
        lookupRememberedCoverArt(extractedId)?.let { return it }
        defaultCoverArtIdResolver?.invoke(extractedId)?.let { return it }
        val details = fetchMediaDetails(extractedId).getOrNull()
        val fromDetails =
            details?.thumbPath?.let(SubsonicMapper::extractCoverArtIdFromPath)
                ?: lookupRememberedCoverArt(extractedId)
        if (fromDetails != null) {
            rememberCoverArt(extractedId, fromDetails)
            return fromDetails
        }
        return parsed.second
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
                        val resolvedUsername =
                            authenticatedUsername?.trim()?.takeIf { it.isNotEmpty() }
                                ?: client
                                    .getJson("tokenInfo")
                                    .getOrNull()
                                    ?.tokenInfo
                                    ?.username
                                    ?.trim()
                                    ?.takeIf { it.isNotEmpty() }
                        if (resolvedUsername == null) {
                            // Non-admin API key on a server without tokenInfo: return an incomplete empty roster
                            // instead of sending getUser without the mandatory username parameter (Subsonic error 10).
                            emptyList<SubsonicUserDto>() to false
                        } else {
                            client.getJson("getUser", listOf("username" to resolvedUsername)).fold(
                                ifRight = { single ->
                                    val user = single.user?.takeIf { it.username.isNotBlank() }
                                    listOfNotNull(user) to false
                                },
                                ifLeft = { singleErr ->
                                    if (singleErr is MiruError.Forbidden || singleErr is MiruError.NotFound) {
                                        emptyList<SubsonicUserDto>() to false
                                    } else {
                                        raise(singleErr)
                                    }
                                },
                            )
                        }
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
                    val allArtists = fetchArtistsForPage(validatedSection, start = start).bind()
                    val slice =
                        if (start >= allArtists.size) {
                            emptyList()
                        } else {
                            allArtists
                                .subList(start, minOf(start + size, allArtists.size))
                                .map { dto ->
                                    rememberCoverArt(SubsonicMapper.artistKey(dto.id), dto.coverArt)
                                    SubsonicMapper.toArtistLibraryItem(dto, validatedSection)
                                }
                        }
                    LibraryItemsPage(totalSize = allArtists.size, offset = start, items = slice)
                }

                LibraryItemType.ALBUM, null -> {
                    val effectiveSize = size.coerceAtMost(MAX_SUBSONIC_PAGE_SIZE)
                    val page =
                        fetchAlbumListPage(
                            sectionKey = validatedSection,
                            listType = albumListType,
                            offset = start,
                            size = effectiveSize,
                        ).bind()
                    val mapped =
                        page.items.map { dto ->
                            rememberCoverArt(SubsonicMapper.albumKey(dto.id), dto.coverArt)
                            SubsonicMapper.toAlbumLibraryItem(dto, validatedSection)
                        }
                    val reportedTotal =
                        if (page.rawCount >= effectiveSize && page.rawCount > 0) {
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

    private suspend fun fetchArtistsForPage(
        sectionKey: String,
        start: Int,
    ): Either<MiruError, List<SubsonicArtistDto>> {
        if (start > 0) {
            synchronized(artistListCacheLock) {
                artistListCache.get(sectionKey)
            }?.let { return Either.Right(it) }
        }
        val expectedGeneration =
            synchronized(artistListCacheLock) {
                if (start == 0) {
                    artistListCache.remove(sectionKey)
                }
                resolveKeyGeneration(
                    generations = artistListGenerations,
                    seq = artistListGenerationSeq,
                    key = sectionKey,
                    advance = start == 0,
                )
            }
        return fetchArtists(sectionKey).onRight { artists ->
            synchronized(artistListCacheLock) {
                if (artistListGenerations.get(sectionKey) == expectedGeneration) {
                    artistListCache.put(sectionKey, artists)
                }
            }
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

    private data class AlbumListPage(
        val items: List<SubsonicAlbumDto>,
        val rawCount: Int,
    )

    private suspend fun fetchAlbumListPage(
        sectionKey: String,
        listType: String,
        offset: Int,
        size: Int,
    ): Either<MiruError, AlbumListPage> =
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
                val raw = response.albumList2?.album.orEmpty()
                AlbumListPage(items = raw.filter { it.id.isNotBlank() }, rawCount = raw.size)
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
                total += page.items.size
                if (page.rawCount < MAX_SUBSONIC_PAGE_SIZE) break
                offset += page.rawCount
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
                val page =
                    fetchAlbumListPage(
                        sectionKey = sectionKey,
                        listType = ALBUM_LIST_ALPHABETICAL,
                        offset = offset,
                        size = MAX_SUBSONIC_PAGE_SIZE,
                    ).bind()
                for (album in page.items) {
                    val directCount = album.songCount
                    if (directCount != null && directCount >= 0) {
                        total += directCount
                    } else {
                        val detail =
                            client.getJson("getAlbum", listOf("id" to album.id)).fold(
                                ifRight = { it },
                                ifLeft = { err ->
                                    if (err is MiruError.NotFound) null else raise(err)
                                },
                            )
                        total += detail?.album?.song?.count { it.id.isNotBlank() } ?: 0
                    }
                }
                if (page.rawCount < MAX_SUBSONIC_PAGE_SIZE) break
                offset += page.rawCount
            }
            total
        }

    private data class TrackCursorKey(
        val sectionKey: String,
        val albumListType: String,
    )

    private data class TrackCursorCheckpoint(
        val nextStart: Int,
        val albumOffset: Int,
        val albumBatch: List<SubsonicAlbumDto>,
        val batchRawCount: Int,
        val albumIndex: Int,
        val albumSongOffset: Int,
        val pendingSongs: List<SubsonicChildDto>?,
    )

    private class TrackScanState(
        var seen: Int,
        var albumOffset: Int,
        var albumBatch: List<SubsonicAlbumDto>,
        var batchRawCount: Int,
        var albumIndex: Int,
        var albumSongOffset: Int,
        var pendingSongs: List<SubsonicChildDto>?,
    ) {
        fun advanceToNextBatch(completedRawCount: Int) {
            albumOffset += completedRawCount
            albumBatch = emptyList()
            batchRawCount = 0
            albumIndex = 0
            albumSongOffset = 0
            pendingSongs = null
        }
    }

    private data class TrackBatchOutcome(
        val hasMore: Boolean,
        val nextCheckpoint: TrackCursorCheckpoint?,
    )

    private fun prepareTrackCursor(
        cursorKey: TrackCursorKey,
        start: Int,
    ): Pair<Long, TrackCursorCheckpoint?> =
        synchronized(trackCursorLock) {
            if (start == 0) {
                trackCursorCache.remove(cursorKey)
                val nextGen =
                    resolveKeyGeneration(
                        generations = trackCursorGenerations,
                        seq = trackCursorGenerationSeq,
                        key = cursorKey,
                        advance = true,
                    )
                nextGen to null
            } else {
                val expectedGen =
                    resolveKeyGeneration(
                        generations = trackCursorGenerations,
                        seq = trackCursorGenerationSeq,
                        key = cursorKey,
                        advance = false,
                    )
                val checkpoint = trackCursorCache.get(cursorKey)?.takeIf { it.nextStart == start }
                expectedGen to checkpoint
            }
        }

    private fun saveOrClearTrackCursor(
        cursorKey: TrackCursorKey,
        expectedGeneration: Long,
        nextCheckpoint: TrackCursorCheckpoint?,
    ) {
        synchronized(trackCursorLock) {
            if (trackCursorGenerations.get(cursorKey) != expectedGeneration) return
            if (nextCheckpoint != null) {
                trackCursorCache.put(cursorKey, nextCheckpoint)
            } else {
                trackCursorCache.remove(cursorKey)
            }
        }
    }

    private fun initialTrackScanState(
        start: Int,
        checkpoint: TrackCursorCheckpoint?,
    ): TrackScanState =
        if (checkpoint != null) {
            TrackScanState(
                seen = start,
                albumOffset = checkpoint.albumOffset,
                albumBatch = checkpoint.albumBatch,
                batchRawCount = checkpoint.batchRawCount,
                albumIndex = checkpoint.albumIndex,
                albumSongOffset = checkpoint.albumSongOffset,
                pendingSongs = checkpoint.pendingSongs,
            )
        } else {
            TrackScanState(
                seen = 0,
                albumOffset = 0,
                albumBatch = emptyList(),
                batchRawCount = 0,
                albumIndex = 0,
                albumSongOffset = 0,
                pendingSongs = null,
            )
        }

    private suspend fun fetchTrackPage(
        sectionKey: String,
        albumListType: String,
        start: Int,
        size: Int,
    ): Either<MiruError, LibraryItemsPage> =
        either {
            val cursorKey = TrackCursorKey(sectionKey = sectionKey, albumListType = albumListType)
            val (expectedGeneration, checkpoint) = prepareTrackCursor(cursorKey, start)
            val state = initialTrackScanState(start, checkpoint)
            val collected = mutableListOf<LibraryItemInfo>()
            var hasMore = false
            var pages = 0
            var nextCheckpoint: TrackCursorCheckpoint? = null

            while (pages < MAX_COUNT_PAGES) {
                val batch =
                    if (state.albumBatch.isNotEmpty() && state.albumIndex < state.albumBatch.size) {
                        AlbumListPage(items = state.albumBatch, rawCount = state.batchRawCount)
                    } else {
                        pages++
                        fetchAlbumListPage(
                            sectionKey = sectionKey,
                            listType = albumListType,
                            offset = state.albumOffset,
                            size = TRACK_ALBUM_BATCH_SIZE,
                        ).bind()
                    }
                if (batch.rawCount == 0) break

                val outcome =
                    consumeTrackBatch(
                        batch = batch,
                        window = TrackPageWindow(sectionKey = sectionKey, start = start, size = size),
                        state = state,
                        collected = collected,
                    ).bind()
                hasMore = hasMore || outcome.hasMore
                if (collected.size >= size) {
                    if (outcome.nextCheckpoint != null) {
                        hasMore = true
                        nextCheckpoint = outcome.nextCheckpoint
                    } else if (batch.rawCount >= TRACK_ALBUM_BATCH_SIZE) {
                        hasMore = true
                        nextCheckpoint =
                            TrackCursorCheckpoint(
                                nextStart = start + collected.size,
                                albumOffset = state.albumOffset + batch.rawCount,
                                albumBatch = emptyList(),
                                batchRawCount = 0,
                                albumIndex = 0,
                                albumSongOffset = 0,
                                pendingSongs = null,
                            )
                    }
                    break
                }
                if (batch.rawCount < TRACK_ALBUM_BATCH_SIZE) break
                state.advanceToNextBatch(batch.rawCount)
            }

            saveOrClearTrackCursor(cursorKey, expectedGeneration, nextCheckpoint)
            val reportedTotal = if (hasMore) start + collected.size + 1 else state.seen
            LibraryItemsPage(totalSize = reportedTotal, offset = start, items = collected)
        }

    private data class TrackPageWindow(
        val sectionKey: String,
        val start: Int,
        val size: Int,
    )

    private suspend fun consumeTrackBatch(
        batch: AlbumListPage,
        window: TrackPageWindow,
        state: TrackScanState,
        collected: MutableList<LibraryItemInfo>,
    ): Either<MiruError, TrackBatchOutcome> =
        either {
            val albums = batch.items
            for (albumIdx in state.albumIndex until albums.size) {
                val album = albums[albumIdx]
                val resumeOffset = state.albumSongOffset
                val preloadedSongs = state.pendingSongs
                state.albumSongOffset = 0
                state.pendingSongs = null

                if (resumeOffset == 0 && preloadedSongs == null) {
                    val knownCount = lookupObservedAlbumSongCount(album.id) ?: album.songCount
                    if (knownCount != null && knownCount >= 0 && state.seen + knownCount <= window.start) {
                        state.seen += knownCount
                        continue
                    }
                }

                val songs =
                    preloadedSongs
                        ?: fetchAlbumSongsIfPresent(album.id).bind().let { all ->
                            if (resumeOffset <= 0) {
                                all
                            } else if (resumeOffset >= all.size) {
                                emptyList()
                            } else {
                                all.subList(resumeOffset, all.size)
                            }
                        }

                for (songIdx in songs.indices) {
                    val song = songs[songIdx]
                    if (state.seen >= window.start && collected.size < window.size) {
                        rememberCoverArt(SubsonicMapper.trackKey(song.id), song.coverArt ?: song.albumId)
                        collected += SubsonicMapper.toTrackLibraryItem(song, window.sectionKey)
                        state.seen++
                    } else if (collected.size >= window.size) {
                        val remaining = songs.size - songIdx
                        val nextPending =
                            if (remaining <= MAX_CACHED_PENDING_ALBUM_SONGS) {
                                songs.subList(songIdx, songs.size).toList()
                            } else {
                                null
                            }
                        return@either TrackBatchOutcome(
                            hasMore = true,
                            nextCheckpoint =
                                TrackCursorCheckpoint(
                                    nextStart = window.start + collected.size,
                                    albumOffset = state.albumOffset,
                                    albumBatch = albums,
                                    batchRawCount = batch.rawCount,
                                    albumIndex = albumIdx,
                                    albumSongOffset = resumeOffset + songIdx,
                                    pendingSongs = nextPending,
                                ),
                        )
                    } else {
                        state.seen++
                    }
                }

                if (collected.size >= window.size) {
                    val moreInBatch = hasMoreTracksAfter(albums, albumIdx)
                    val checkpoint =
                        if (moreInBatch && albumIdx < albums.lastIndex) {
                            TrackCursorCheckpoint(
                                nextStart = window.start + collected.size,
                                albumOffset = state.albumOffset,
                                albumBatch = albums,
                                batchRawCount = batch.rawCount,
                                albumIndex = albumIdx + 1,
                                albumSongOffset = 0,
                                pendingSongs = null,
                            )
                        } else {
                            null
                        }
                    return@either TrackBatchOutcome(hasMore = moreInBatch, nextCheckpoint = checkpoint)
                }
            }
            TrackBatchOutcome(hasMore = false, nextCheckpoint = null)
        }

    private suspend fun fetchAlbumSongsIfPresent(albumId: String): Either<MiruError, List<SubsonicChildDto>> =
        client.getJson("getAlbum", listOf("id" to albumId)).fold(
            ifRight = { detail ->
                val songs = detail.album?.song.orEmpty().filter { it.id.isNotBlank() }
                rememberObservedAlbumSongCount(albumId, songs.size)
                Either.Right(songs)
            },
            ifLeft = { err ->
                if (err is MiruError.NotFound) {
                    rememberObservedAlbumSongCount(albumId, 0)
                    Either.Right(emptyList())
                } else {
                    Either.Left(err)
                }
            },
        )

    private fun hasMoreTracksAfter(
        albums: List<SubsonicAlbumDto>,
        currentIndex: Int,
    ): Boolean =
        currentIndex < albums.lastIndex &&
            albums.subList(currentIndex + 1, albums.size).any { album ->
                (lookupObservedAlbumSongCount(album.id) ?: album.songCount ?: 1) > 0
            }

    private suspend fun fetchArtistDetails(rawId: String): Either<MiruError, MediaItemDetails> =
        either {
            val response = client.getJson("getArtist", listOf("id" to rawId)).bind()
            val dto = response.artist ?: raise(MiruError.NotFound(resource = "Artist", id = rawId))
            rememberCoverArt(SubsonicMapper.artistKey(dto.id), dto.coverArt)
            SubsonicMapper.toArtistDetails(dto)
        }

    private suspend fun fetchAlbumDetails(rawId: String): Either<MiruError, MediaItemDetails> =
        either {
            val response = client.getJson("getAlbum", listOf("id" to rawId)).bind()
            val dto = response.album ?: raise(MiruError.NotFound(resource = "Album", id = rawId))
            rememberCoverArt(SubsonicMapper.albumKey(dto.id), dto.coverArt)
            SubsonicMapper.toAlbumDetails(dto)
        }

    private suspend fun fetchTrackDetails(rawId: String): Either<MiruError, MediaItemDetails> =
        either {
            val response = client.getJson("getSong", listOf("id" to rawId)).bind()
            val dto = response.song ?: raise(MiruError.NotFound(resource = "Track", id = rawId))
            rememberCoverArt(SubsonicMapper.trackKey(dto.id), dto.coverArt ?: dto.albumId)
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
            rememberCoverArt(SubsonicMapper.artistKey(artist.id), artist.coverArt)
            val sectionKey = defaultSectionKeyRef.get()
            if (!allLeaves) {
                artist.album
                    .filter { it.id.isNotBlank() }
                    .map { album ->
                        rememberCoverArt(SubsonicMapper.albumKey(album.id), album.coverArt)
                        SubsonicMapper.toAlbumSummaryDetails(album, sectionKey)
                    }
            } else {
                artist.album
                    .filter { it.id.isNotBlank() }
                    .flatMap { album ->
                        rememberCoverArt(SubsonicMapper.albumKey(album.id), album.coverArt)
                        fetchAlbumTracksIfPresent(album.id).bind()
                    }
            }
        }

    private suspend fun fetchAlbumTracksIfPresent(rawId: String): Either<MiruError, List<MediaItemDetails>> =
        fetchAlbumTracks(rawId).fold(
            ifRight = { Either.Right(it) },
            ifLeft = { err -> if (err is MiruError.NotFound) Either.Right(emptyList()) else Either.Left(err) },
        )

    private suspend fun fetchAlbumTracks(rawId: String): Either<MiruError, List<MediaItemDetails>> =
        either {
            val response = client.getJson("getAlbum", listOf("id" to rawId)).bind()
            val album = response.album ?: raise(MiruError.NotFound(resource = "Album", id = rawId))
            rememberCoverArt(SubsonicMapper.albumKey(album.id), album.coverArt)
            val sectionKey = defaultSectionKeyRef.get()
            album.song
                .filter { it.id.isNotBlank() }
                .map { song ->
                    rememberCoverArt(SubsonicMapper.trackKey(song.id), song.coverArt ?: song.albumId)
                    SubsonicMapper.toTrackDetails(song, sectionKey)
                }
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
        private const val TRACK_ALBUM_BATCH_SIZE = MAX_SUBSONIC_PAGE_SIZE
        private const val MAX_COUNT_PAGES = 200
        private const val COVER_ART_CACHE_INITIAL_CAPACITY = 64
        private const val MAX_COVER_ART_CACHE_ENTRIES = 8_192
        private const val OBSERVED_ALBUM_COUNT_INITIAL_CAPACITY = 64
        private const val MAX_OBSERVED_ALBUM_COUNT_ENTRIES = 16_384
        private const val ARTIST_CACHE_INITIAL_CAPACITY = 4
        private const val MAX_ARTIST_CACHE_SECTIONS = 16
        private const val TRACK_CURSOR_INITIAL_CAPACITY = 4
        private const val MAX_TRACK_CURSOR_ENTRIES = 16
        private const val MAX_GENERATION_CACHE_ENTRIES = 256
        private const val MAX_CACHED_PENDING_ALBUM_SONGS = 500
        private val SYNC_SNAPSHOT_CACHE_TTL_MS: Long = 10.minutes.inWholeMilliseconds
        private val DEFAULT_EXTENSION_PROBE_RETRY_COOLDOWN: Duration = 5.minutes
        private val DETERMINISTIC_UNSUPPORTED_HTTP_STATUSES =
            setOf(
                HttpStatusCode.BadRequest,
                HttpStatusCode.Forbidden,
                HttpStatusCode.NotFound,
                HttpStatusCode.MethodNotAllowed,
                HttpStatusCode.NotImplemented,
            )
        private val DETERMINISTIC_UNSUPPORTED_SUBSONIC_CODES = setOf(0, 10, 20, 30, 50, 70)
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
