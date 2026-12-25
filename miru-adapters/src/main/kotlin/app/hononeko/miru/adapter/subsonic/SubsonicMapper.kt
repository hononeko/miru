package app.hononeko.miru.adapter.subsonic

import app.hononeko.miru.adapter.LibraryItemInfo
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.LibrarySectionType
import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaTechnicalSpecs
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.MediaUser
import app.hononeko.miru.adapter.MediaUserLibraryAccess
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.StreamMedia
import app.hononeko.miru.domain.IsoTimestampParser
import app.hononeko.miru.domain.MediaProviderGuid
import arrow.core.Either
import java.net.URLDecoder
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale

/**
 * Pure mapper converting Subsonic / OpenSubsonic DTOs into canonical Miru domain models.
 * Uses prefixed rating keys (`artist:<id>`, `album:<id>`, `track:<id>`) for unambiguous metadata
 * and children resolution and normalizes `musicBrainzId` into `mbid://<uuid>` GUIDs.
 */
@Suppress("TooManyFunctions")
object SubsonicMapper {
    const val ARTIST_PREFIX = "artist:"
    const val ALBUM_PREFIX = "album:"
    const val TRACK_PREFIX = "track:"
    private const val COVER_ART_PATH_PREFIX = "/rest/getCoverArt/"
    private const val ART_PATH_SUFFIX = "/art"
    private const val MILLIS_PER_SECOND = 1_000L
    private const val MACHINE_ID_HASH_LENGTH = 16

    fun artistKey(id: String): String = "$ARTIST_PREFIX$id"

    fun albumKey(id: String): String = "$ALBUM_PREFIX$id"

    fun trackKey(id: String): String = "$TRACK_PREFIX$id"

    fun parseKey(ratingKey: String): Pair<MediaType, String>? {
        val trimmed = ratingKey.trim()
        return when {
            trimmed.startsWith(ARTIST_PREFIX) ->
                trimmed.removePrefix(ARTIST_PREFIX).takeIf { it.isNotEmpty() }?.let { MediaType.ARTIST to it }
            trimmed.startsWith(ALBUM_PREFIX) ->
                trimmed.removePrefix(ALBUM_PREFIX).takeIf { it.isNotEmpty() }?.let { MediaType.ALBUM to it }
            trimmed.startsWith(TRACK_PREFIX) ->
                trimmed.removePrefix(TRACK_PREFIX).takeIf { it.isNotEmpty() }?.let { MediaType.TRACK to it }
            else -> null
        }
    }

    fun artworkPathForCoverArtId(
        coverArtId: String?,
        isBackdrop: Boolean = false,
    ): String? {
        val trimmed = coverArtId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val encoded = URLEncoder.encode(trimmed, StandardCharsets.UTF_8).replace("+", "%20")
        return if (isBackdrop) {
            "$COVER_ART_PATH_PREFIX$encoded$ART_PATH_SUFFIX"
        } else {
            "$COVER_ART_PATH_PREFIX$encoded"
        }
    }

    fun artworkPathForRatingKey(
        ratingKey: String,
        isBackdrop: Boolean = false,
    ): String? {
        val rawId = parseKey(ratingKey)?.second ?: ratingKey.trim()
        return artworkPathForCoverArtId(rawId, isBackdrop = isBackdrop)
    }

    fun extractCoverArtIdFromPath(path: String): String? {
        if (!path.startsWith(COVER_ART_PATH_PREFIX)) return null
        val remainder =
            path
                .removePrefix(COVER_ART_PATH_PREFIX)
                .removeSuffix(ART_PATH_SUFFIX)
                .trim()
        if (remainder.isEmpty() || '/' in remainder || '\\' in remainder) return null
        return Either
            .catch { URLDecoder.decode(remainder, StandardCharsets.UTF_8) }
            .getOrNull()
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    fun musicBrainzGuid(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val candidate = if (trimmed.contains("://")) trimmed else "mbid://$trimmed"
        return MediaProviderGuid.normalize(candidate)
    }

    /**
     * Builds a [ServerIdentity] with stable machine-identifier precedence:
     * 1. Persisted/configured [stableMachineId] for an existing registered server (preventing
     *    `machineIdentifier` mutations when a user edits `baseUrl`, IP, port, or scheme OR when an
     *    upstream Subsonic/Navidrome server upgrade begins exposing `serverId` / `instanceId`).
     * 2. Upstream server-reported `serverId` / `instanceId` when exposed by newly onboarded servers.
     * 3. Legacy deterministic origin hash (`"$slug:<sha256(origin)>"`) for initial onboarding and
     *    backward compatibility with servers that expose no upstream server ID.
     */
    fun toServerIdentity(
        response: SubsonicResponse,
        baseUrl: String,
        defaultName: String = "OpenSubsonic",
        stableMachineId: String? = null,
    ): ServerIdentity {
        val softwareType = response.type?.trim()?.takeIf { it.isNotEmpty() }
        val slug =
            softwareType
                ?.lowercase(Locale.ROOT)
                ?.replace(Regex("[^a-z0-9]+"), "-")
                ?.trim('-')
                ?.takeIf { it.isNotEmpty() }
                ?: "subsonic"
        val upstreamServerId =
            response.serverId?.trim()?.takeIf { it.isNotEmpty() }
                ?: response.instanceId?.trim()?.takeIf { it.isNotEmpty() }
        val explicitStableId = stableMachineId?.trim()?.takeIf { it.isNotEmpty() }
        val machineId =
            when {
                explicitStableId != null -> explicitStableId

                upstreamServerId != null ->
                    if (upstreamServerId.startsWith("$slug:")) upstreamServerId else "$slug:$upstreamServerId"

                else -> {
                    val normalizedOrigin = baseUrl.trim().trimEnd('/').lowercase(Locale.ROOT)
                    "$slug:${sha256Hex(normalizedOrigin).take(MACHINE_ID_HASH_LENGTH)}"
                }
            }
        val friendlyName =
            softwareType?.replaceFirstChar { it.uppercase(Locale.ROOT) } ?: defaultName
        val version =
            response.serverVersion?.trim()?.takeIf { it.isNotEmpty() }
                ?: response.version?.trim()?.takeIf { it.isNotEmpty() }
                ?: "unknown"
        return ServerIdentity(
            machineIdentifier = machineId,
            friendlyName = friendlyName,
            version = version,
            platform = softwareType,
        )
    }

    fun toMediaUser(dto: SubsonicUserDto): MediaUser =
        MediaUser(
            externalId = dto.username.trim(),
            username = dto.username.trim(),
            displayName = dto.username.trim(),
            email = dto.email?.trim()?.takeIf { it.isNotEmpty() },
            isAdmin = dto.adminRole,
        )

    fun toUserLibraryAccess(dto: SubsonicUserDto): MediaUserLibraryAccess {
        val folders = dto.folder.mapNotNull { it.trim().takeIf(String::isNotEmpty) }.toSet()
        return MediaUserLibraryAccess(
            externalUserId = dto.username.trim(),
            allLibraries = dto.adminRole || folders.isEmpty(),
            sectionKeys = if (dto.adminRole) emptySet() else folders,
        )
    }

    fun toLibrarySection(dto: SubsonicMusicFolderDto): LibrarySectionInfo =
        LibrarySectionInfo(
            sectionKey = dto.id.trim(),
            title = dto.name?.trim()?.takeIf { it.isNotEmpty() } ?: "Music",
            type = LibrarySectionType.ARTIST,
        )

    fun toArtistLibraryItem(
        dto: SubsonicArtistDto,
        sectionKey: String,
    ): LibraryItemInfo {
        val guid = musicBrainzGuid(dto.musicBrainzId)
        return LibraryItemInfo(
            ratingKey = artistKey(dto.id),
            sectionKey = sectionKey,
            mediaType = MediaType.ARTIST,
            title = dto.name.ifBlank { dto.id },
            thumbPath = artworkPathForCoverArtId(dto.coverArt ?: dto.id),
            providerGuid = guid,
            externalGuids = listOfNotNull(guid),
        )
    }

    fun toAlbumLibraryItem(
        dto: SubsonicAlbumDto,
        sectionKey: String,
    ): LibraryItemInfo {
        val guid = musicBrainzGuid(dto.musicBrainzId)
        val albumTitle = dto.name?.takeIf { it.isNotBlank() } ?: dto.title?.takeIf { it.isNotBlank() } ?: dto.id
        return LibraryItemInfo(
            ratingKey = albumKey(dto.id),
            sectionKey = sectionKey,
            mediaType = MediaType.ALBUM,
            title = albumTitle,
            parentTitle = dto.artist?.takeIf { it.isNotBlank() },
            grandparentTitle = dto.artist?.takeIf { it.isNotBlank() },
            grandparentRatingKey = dto.artistId?.takeIf { it.isNotBlank() }?.let(::artistKey),
            year = dto.year?.takeIf { it > 0 },
            thumbPath = artworkPathForCoverArtId(dto.coverArt ?: dto.id),
            durationMs = dto.duration?.takeIf { it > 0 }?.toLong()?.times(MILLIS_PER_SECOND),
            addedAtEpochSeconds = parseIsoEpochSeconds(dto.created),
            genres = extractGenres(dto.genre, dto.genres),
            providerGuid = guid,
            externalGuids = listOfNotNull(guid),
        )
    }

    fun toTrackLibraryItem(
        dto: SubsonicChildDto,
        sectionKey: String,
    ): LibraryItemInfo {
        val guid = musicBrainzGuid(dto.musicBrainzId)
        return LibraryItemInfo(
            ratingKey = trackKey(dto.id),
            sectionKey = sectionKey,
            mediaType = MediaType.TRACK,
            title = dto.title.ifBlank { dto.id },
            parentTitle = dto.album?.takeIf { it.isNotBlank() },
            grandparentTitle = dto.artist?.takeIf { it.isNotBlank() },
            grandparentRatingKey = dto.artistId?.takeIf { it.isNotBlank() }?.let(::artistKey),
            year = dto.year?.takeIf { it > 0 },
            thumbPath = artworkPathForCoverArtId(dto.coverArt ?: dto.albumId ?: dto.id),
            durationMs = dto.duration?.takeIf { it > 0 }?.toLong()?.times(MILLIS_PER_SECOND),
            fileSizeBytes = dto.size?.takeIf { it > 0 },
            audioCodec = dto.suffix?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() },
            addedAtEpochSeconds = parseIsoEpochSeconds(dto.created),
            genres = extractGenres(dto.genre, dto.genres),
            providerGuid = guid,
            externalGuids = listOfNotNull(guid),
            parentIndex = dto.discNumber?.takeIf { it > 0 },
            index = dto.track?.takeIf { it > 0 },
        )
    }

    fun toStreamMedia(
        entry: SubsonicNowPlayingEntryDto,
        sectionKey: String? = null,
    ): StreamMedia {
        val guid = musicBrainzGuid(entry.musicBrainzId)
        return StreamMedia(
            ratingKey = trackKey(entry.id),
            mediaType = MediaType.TRACK,
            title = entry.title.ifBlank { entry.id },
            parentTitle = entry.album?.takeIf { it.isNotBlank() },
            grandparentTitle = entry.artist?.takeIf { it.isNotBlank() },
            parentIndex = entry.discNumber?.takeIf { it > 0 },
            index = entry.track?.takeIf { it > 0 },
            year = entry.year?.takeIf { it > 0 },
            durationMs = entry.duration?.takeIf { it > 0 }?.toLong()?.times(MILLIS_PER_SECOND),
            thumbPath = artworkPathForCoverArtId(entry.coverArt ?: entry.albumId ?: entry.id),
            librarySectionId = sectionKey,
            providerGuid = guid,
            externalGuids = listOfNotNull(guid),
        )
    }

    fun toArtistDetails(dto: SubsonicArtistDetailDto): MediaItemDetails {
        val guid = musicBrainzGuid(dto.musicBrainzId)
        return MediaItemDetails(
            ratingKey = artistKey(dto.id),
            mediaType = MediaType.ARTIST,
            title = dto.name.ifBlank { dto.id },
            childCount = dto.albumCount ?: dto.album.size,
            thumbPath = artworkPathForCoverArtId(dto.coverArt ?: dto.id),
            externalGuids = listOfNotNull(guid),
        )
    }

    fun toAlbumDetails(dto: SubsonicAlbumDetailDto): MediaItemDetails {
        val guid = musicBrainzGuid(dto.musicBrainzId)
        val title = dto.name?.takeIf { it.isNotBlank() } ?: dto.title?.takeIf { it.isNotBlank() } ?: dto.id
        return MediaItemDetails(
            ratingKey = albumKey(dto.id),
            mediaType = MediaType.ALBUM,
            title = title,
            year = dto.year?.takeIf { it > 0 },
            durationMs = dto.duration?.takeIf { it > 0 }?.toLong()?.times(MILLIS_PER_SECOND),
            genres = extractGenres(dto.genre, dto.genres),
            addedAtEpochSeconds = parseIsoEpochSeconds(dto.created),
            parentRatingKey = dto.artistId?.takeIf { it.isNotBlank() }?.let(::artistKey),
            grandparentRatingKey = dto.artistId?.takeIf { it.isNotBlank() }?.let(::artistKey),
            parentTitle = dto.artist?.takeIf { it.isNotBlank() },
            grandparentTitle = dto.artist?.takeIf { it.isNotBlank() },
            childCount = dto.songCount ?: dto.song.size,
            leafCount = dto.songCount ?: dto.song.size,
            thumbPath = artworkPathForCoverArtId(dto.coverArt ?: dto.id),
            externalGuids = listOfNotNull(guid),
        )
    }

    fun toAlbumSummaryDetails(
        dto: SubsonicAlbumDto,
        sectionKey: String? = null,
    ): MediaItemDetails {
        val guid = musicBrainzGuid(dto.musicBrainzId)
        val title = dto.name?.takeIf { it.isNotBlank() } ?: dto.title?.takeIf { it.isNotBlank() } ?: dto.id
        return MediaItemDetails(
            ratingKey = albumKey(dto.id),
            mediaType = MediaType.ALBUM,
            title = title,
            year = dto.year?.takeIf { it > 0 },
            durationMs = dto.duration?.takeIf { it > 0 }?.toLong()?.times(MILLIS_PER_SECOND),
            genres = extractGenres(dto.genre, dto.genres),
            addedAtEpochSeconds = parseIsoEpochSeconds(dto.created),
            librarySectionId = sectionKey,
            parentRatingKey = dto.artistId?.takeIf { it.isNotBlank() }?.let(::artistKey),
            grandparentRatingKey = dto.artistId?.takeIf { it.isNotBlank() }?.let(::artistKey),
            parentTitle = dto.artist?.takeIf { it.isNotBlank() },
            grandparentTitle = dto.artist?.takeIf { it.isNotBlank() },
            childCount = dto.songCount,
            leafCount = dto.songCount,
            thumbPath = artworkPathForCoverArtId(dto.coverArt ?: dto.id),
            externalGuids = listOfNotNull(guid),
        )
    }

    fun toTrackDetails(
        dto: SubsonicChildDto,
        sectionKey: String? = null,
    ): MediaItemDetails {
        val guid = musicBrainzGuid(dto.musicBrainzId)
        val codec = dto.suffix?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        val hasTechnical = listOfNotNull(codec, dto.bitRate, dto.size, dto.channelCount).isNotEmpty()
        val technical =
            if (hasTechnical) {
                MediaTechnicalSpecs(
                    audioCodec = codec,
                    audioChannels = dto.channelCount?.takeIf { it > 0 },
                    container = codec,
                    bitrateKbps = dto.bitRate?.takeIf { it > 0 },
                    fileSizeBytes = dto.size?.takeIf { it > 0 },
                )
            } else {
                null
            }
        return MediaItemDetails(
            ratingKey = trackKey(dto.id),
            mediaType = MediaType.TRACK,
            title = dto.title.ifBlank { dto.id },
            year = dto.year?.takeIf { it > 0 },
            durationMs = dto.duration?.takeIf { it > 0 }?.toLong()?.times(MILLIS_PER_SECOND),
            genres = extractGenres(dto.genre, dto.genres),
            addedAtEpochSeconds = parseIsoEpochSeconds(dto.created),
            librarySectionId = sectionKey,
            parentRatingKey = dto.albumId?.takeIf { it.isNotBlank() }?.let(::albumKey),
            grandparentRatingKey = dto.artistId?.takeIf { it.isNotBlank() }?.let(::artistKey),
            parentTitle = dto.album?.takeIf { it.isNotBlank() },
            grandparentTitle = dto.artist?.takeIf { it.isNotBlank() },
            parentIndex = dto.discNumber?.takeIf { it > 0 },
            index = dto.track?.takeIf { it > 0 },
            thumbPath = artworkPathForCoverArtId(dto.coverArt ?: dto.albumId ?: dto.id),
            technical = technical,
            externalGuids = listOfNotNull(guid),
        )
    }

    fun extractGenres(
        primaryGenre: String?,
        genreList: List<SubsonicGenreRefDto>?,
    ): List<String> =
        buildList {
            primaryGenre?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
            genreList.orEmpty().forEach { ref ->
                ref.name.trim().takeIf { it.isNotEmpty() }?.let(::add)
            }
        }.distinct()

    fun parseIsoEpochSeconds(raw: String?): Long? =
        IsoTimestampParser.parseEpochSeconds(raw, allowUtcLocalDateTime = true)

    fun sha256Hex(input: String): String {
        val bytes = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(bytes.size * 2)
        for (b in bytes) {
            val value = b.toInt() and 0xFF
            sb.append(HEX_CHARS[value ushr 4])
            sb.append(HEX_CHARS[value and 0x0F])
        }
        return sb.toString()
    }

    private val HEX_CHARS = "0123456789abcdef".toCharArray()
}
