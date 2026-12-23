package app.hononeko.miru.adapter.navidrome

import app.hononeko.miru.adapter.LibraryItemInfo
import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaTechnicalSpecs
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.MediaUser
import app.hononeko.miru.adapter.MediaUserLibraryAccess
import app.hononeko.miru.adapter.subsonic.SubsonicMapper
import java.util.Locale
import kotlin.math.roundToLong

/**
 * Pure mapper converting Navidrome native `/api/` DTOs into canonical Miru domain models with
 * full file sizes (`size` bytes for Storage ROI), genres, bitrates, and `mbid://` GUIDs.
 */
object NavidromeMapper {
    private const val MILLIS_PER_SECOND = 1_000.0

    fun toMediaUser(dto: NavidromeUserDto): MediaUser {
        val username = dto.userName.trim().ifEmpty { dto.id.trim() }
        val display = dto.name?.trim()?.takeIf { it.isNotEmpty() } ?: username
        return MediaUser(
            externalId = username,
            username = username,
            displayName = display,
            email = dto.email?.trim()?.takeIf { it.isNotEmpty() },
            isAdmin = dto.isAdmin,
        )
    }

    fun toUserLibraryAccess(dto: NavidromeUserDto): MediaUserLibraryAccess {
        val username = dto.userName.trim().ifEmpty { dto.id.trim() }
        val libs = dto.libraries
        val sectionKeys =
            libs
                .orEmpty()
                .mapNotNull { it.id.takeIf { id -> id > 0 }?.toString() }
                .toSet()
        return MediaUserLibraryAccess(
            externalUserId = username,
            // Older Navidrome (< 0.58) omits `libraries` completely -> treat as unrestricted.
            allLibraries = dto.isAdmin || libs == null,
            sectionKeys = if (dto.isAdmin) emptySet() else sectionKeys,
        )
    }

    fun toArtistLibraryItem(
        dto: NavidromeArtistDto,
        sectionKey: String,
    ): LibraryItemInfo {
        val guid = SubsonicMapper.musicBrainzGuid(dto.mbzArtistId)
        return LibraryItemInfo(
            ratingKey = SubsonicMapper.artistKey(dto.id),
            sectionKey = sectionKey,
            mediaType = MediaType.ARTIST,
            title = dto.name.ifBlank { dto.id },
            thumbPath = SubsonicMapper.artworkPathForCoverArtId("ar-${dto.id}"),
            fileSizeBytes = dto.size?.takeIf { it > 0 },
            genres = extractGenres(null, dto.genres),
            providerGuid = guid,
            externalGuids = listOfNotNull(guid),
        )
    }

    fun toAlbumLibraryItem(
        dto: NavidromeAlbumDto,
        sectionKey: String,
    ): LibraryItemInfo {
        val guid =
            SubsonicMapper.musicBrainzGuid(dto.mbzReleaseId ?: dto.mbzAlbumId ?: dto.mbzReleaseGroupId)
        val artistName = dto.albumArtist?.takeIf { it.isNotBlank() } ?: dto.artist?.takeIf { it.isNotBlank() }
        val artistId = dto.albumArtistId?.takeIf { it.isNotBlank() } ?: dto.artistId?.takeIf { it.isNotBlank() }
        val year = dto.maxYear?.takeIf { it > 0 } ?: dto.minYear?.takeIf { it > 0 }
        val coverArtId = dto.coverArtId?.takeIf { it.isNotBlank() } ?: "al-${dto.id}"
        return LibraryItemInfo(
            ratingKey = SubsonicMapper.albumKey(dto.id),
            sectionKey = dto.libraryId?.takeIf { it > 0 }?.toString() ?: sectionKey,
            mediaType = MediaType.ALBUM,
            title = dto.name.ifBlank { dto.id },
            parentTitle = artistName,
            grandparentTitle = artistName,
            grandparentRatingKey = artistId?.let(SubsonicMapper::artistKey),
            year = year,
            thumbPath = SubsonicMapper.artworkPathForCoverArtId(coverArtId),
            durationMs = durationToMs(dto.duration),
            fileSizeBytes = dto.size?.takeIf { it > 0 },
            addedAtEpochSeconds = SubsonicMapper.parseIsoEpochSeconds(dto.createdAt),
            genres = extractGenres(dto.genre, dto.genres),
            providerGuid = guid,
            externalGuids = listOfNotNull(guid),
        )
    }

    fun toTrackLibraryItem(
        dto: NavidromeSongDto,
        sectionKey: String,
    ): LibraryItemInfo {
        val guid =
            SubsonicMapper.musicBrainzGuid(
                dto.mbzRecordingID ?: dto.mbzRecordingId ?: dto.mbzReleaseTrackId ?: dto.mbzTrackId,
            )
        val artistGuid = SubsonicMapper.musicBrainzGuid(dto.mbzArtistId)
        val artistName = dto.artist?.takeIf { it.isNotBlank() } ?: dto.albumArtist?.takeIf { it.isNotBlank() }
        val artistId = dto.artistId?.takeIf { it.isNotBlank() } ?: dto.albumArtistId?.takeIf { it.isNotBlank() }
        val coverArtId = dto.albumId?.takeIf { it.isNotBlank() }?.let { "al-$it" } ?: "mf-${dto.id}"
        return LibraryItemInfo(
            ratingKey = SubsonicMapper.trackKey(dto.id),
            sectionKey = dto.libraryId?.takeIf { it > 0 }?.toString() ?: sectionKey,
            mediaType = MediaType.TRACK,
            title = dto.title.ifBlank { dto.id },
            parentTitle = dto.album?.takeIf { it.isNotBlank() },
            grandparentTitle = artistName,
            grandparentRatingKey = artistId?.let(SubsonicMapper::artistKey),
            year = dto.year?.takeIf { it > 0 },
            thumbPath = SubsonicMapper.artworkPathForCoverArtId(coverArtId),
            durationMs = durationToMs(dto.duration),
            fileSizeBytes = dto.size?.takeIf { it > 0 },
            audioCodec = dto.suffix?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() },
            addedAtEpochSeconds = SubsonicMapper.parseIsoEpochSeconds(dto.createdAt),
            genres = extractGenres(dto.genre, dto.genres),
            providerGuid = guid,
            externalGuids = listOfNotNull(guid),
            grandparentProviderGuid = artistGuid,
            grandparentExternalGuids = listOfNotNull(artistGuid),
            parentIndex = dto.discNumber?.takeIf { it > 0 },
            index = dto.trackNumber?.takeIf { it > 0 },
        )
    }

    fun toArtistDetails(
        dto: NavidromeArtistDto,
        sectionKey: String? = null,
    ): MediaItemDetails {
        val guid = SubsonicMapper.musicBrainzGuid(dto.mbzArtistId)
        return MediaItemDetails(
            ratingKey = SubsonicMapper.artistKey(dto.id),
            mediaType = MediaType.ARTIST,
            title = dto.name.ifBlank { dto.id },
            genres = extractGenres(null, dto.genres),
            librarySectionId = sectionKey,
            childCount = dto.albumCount,
            leafCount = dto.songCount,
            thumbPath = SubsonicMapper.artworkPathForCoverArtId("ar-${dto.id}"),
            externalGuids = listOfNotNull(guid),
        )
    }

    fun toAlbumDetails(
        dto: NavidromeAlbumDto,
        sectionKey: String? = null,
    ): MediaItemDetails {
        val guid =
            SubsonicMapper.musicBrainzGuid(dto.mbzReleaseId ?: dto.mbzAlbumId ?: dto.mbzReleaseGroupId)
        val artistName = dto.albumArtist?.takeIf { it.isNotBlank() } ?: dto.artist?.takeIf { it.isNotBlank() }
        val artistId = dto.albumArtistId?.takeIf { it.isNotBlank() } ?: dto.artistId?.takeIf { it.isNotBlank() }
        val year = dto.maxYear?.takeIf { it > 0 } ?: dto.minYear?.takeIf { it > 0 }
        val coverArtId = dto.coverArtId?.takeIf { it.isNotBlank() } ?: "al-${dto.id}"
        return MediaItemDetails(
            ratingKey = SubsonicMapper.albumKey(dto.id),
            mediaType = MediaType.ALBUM,
            title = dto.name.ifBlank { dto.id },
            year = year,
            durationMs = durationToMs(dto.duration),
            genres = extractGenres(dto.genre, dto.genres),
            addedAtEpochSeconds = SubsonicMapper.parseIsoEpochSeconds(dto.createdAt),
            librarySectionId = dto.libraryId?.takeIf { it > 0 }?.toString() ?: sectionKey,
            parentRatingKey = artistId?.let(SubsonicMapper::artistKey),
            grandparentRatingKey = artistId?.let(SubsonicMapper::artistKey),
            parentTitle = artistName,
            grandparentTitle = artistName,
            childCount = dto.songCount,
            leafCount = dto.songCount,
            thumbPath = SubsonicMapper.artworkPathForCoverArtId(coverArtId),
            technical = dto.size?.takeIf { it > 0 }?.let { MediaTechnicalSpecs(fileSizeBytes = it) },
            externalGuids = listOfNotNull(guid),
        )
    }

    fun toTrackDetails(
        dto: NavidromeSongDto,
        sectionKey: String? = null,
    ): MediaItemDetails {
        val guid =
            SubsonicMapper.musicBrainzGuid(
                dto.mbzRecordingID ?: dto.mbzRecordingId ?: dto.mbzReleaseTrackId ?: dto.mbzTrackId,
            )
        val codec = dto.suffix?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        val hasTech = listOfNotNull(codec, dto.bitRate, dto.size, dto.channels).isNotEmpty()
        val technical =
            if (hasTech) {
                MediaTechnicalSpecs(
                    audioCodec = codec,
                    audioChannels = dto.channels?.takeIf { it > 0 },
                    container = codec,
                    bitrateKbps = dto.bitRate?.takeIf { it > 0 },
                    fileSizeBytes = dto.size?.takeIf { it > 0 },
                )
            } else {
                null
            }
        val artistName = dto.artist?.takeIf { it.isNotBlank() } ?: dto.albumArtist?.takeIf { it.isNotBlank() }
        val artistId = dto.artistId?.takeIf { it.isNotBlank() } ?: dto.albumArtistId?.takeIf { it.isNotBlank() }
        val coverArtId = dto.albumId?.takeIf { it.isNotBlank() }?.let { "al-$it" } ?: "mf-${dto.id}"
        return MediaItemDetails(
            ratingKey = SubsonicMapper.trackKey(dto.id),
            mediaType = MediaType.TRACK,
            title = dto.title.ifBlank { dto.id },
            year = dto.year?.takeIf { it > 0 },
            durationMs = durationToMs(dto.duration),
            genres = extractGenres(dto.genre, dto.genres),
            addedAtEpochSeconds = SubsonicMapper.parseIsoEpochSeconds(dto.createdAt),
            librarySectionId = dto.libraryId?.takeIf { it > 0 }?.toString() ?: sectionKey,
            parentRatingKey = dto.albumId?.takeIf { it.isNotBlank() }?.let(SubsonicMapper::albumKey),
            grandparentRatingKey = artistId?.let(SubsonicMapper::artistKey),
            parentTitle = dto.album?.takeIf { it.isNotBlank() },
            grandparentTitle = artistName,
            parentIndex = dto.discNumber?.takeIf { it > 0 },
            index = dto.trackNumber?.takeIf { it > 0 },
            thumbPath = SubsonicMapper.artworkPathForCoverArtId(coverArtId),
            technical = technical,
            externalGuids = listOfNotNull(guid),
        )
    }

    private fun extractGenres(
        primaryGenre: String?,
        genreList: List<NavidromeGenreDto>?,
    ): List<String> =
        buildList {
            primaryGenre?.trim()?.takeIf { it.isNotEmpty() }?.let(::add)
            genreList.orEmpty().forEach { ref ->
                ref.name.trim().takeIf { it.isNotEmpty() }?.let(::add)
            }
        }.distinct()

    private fun durationToMs(seconds: Double?): Long? =
        seconds?.takeIf { it > 0.0 }?.let { (it * MILLIS_PER_SECOND).roundToLong() }
}
