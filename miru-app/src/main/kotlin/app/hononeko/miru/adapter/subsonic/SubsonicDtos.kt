package app.hononeko.miru.adapter.subsonic

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class SubsonicEnvelope(
    @SerialName("subsonic-response")
    val response: SubsonicResponse,
)

@Serializable
data class SubsonicResponse(
    val status: String = "",
    val version: String? = null,
    val type: String? = null,
    val serverVersion: String? = null,
    val openSubsonic: Boolean? = null,
    val error: SubsonicErrorDto? = null,
    val openSubsonicExtensions: List<OpenSubsonicExtensionDto>? = null,
    val nowPlaying: SubsonicNowPlayingDto? = null,
    val users: SubsonicUsersDto? = null,
    val user: SubsonicUserDto? = null,
    val musicFolders: SubsonicMusicFoldersDto? = null,
    val artists: SubsonicArtistsDto? = null,
    val artist: SubsonicArtistDetailDto? = null,
    val albumList2: SubsonicAlbumListDto? = null,
    val album: SubsonicAlbumDetailDto? = null,
    val song: SubsonicChildDto? = null,
)

@Serializable
data class SubsonicErrorDto(
    val code: Int = 0,
    val message: String? = null,
)

@Serializable
data class OpenSubsonicExtensionDto(
    val name: String = "",
    val versions: List<Int> = emptyList(),
)

@Serializable
data class SubsonicGenreRefDto(
    val name: String = "",
)

@Serializable
data class SubsonicNowPlayingDto(
    val entry: List<SubsonicNowPlayingEntryDto> = emptyList(),
)

@Serializable
data class SubsonicNowPlayingEntryDto(
    val id: String = "",
    val parent: String? = null,
    val title: String = "",
    val album: String? = null,
    val albumId: String? = null,
    val artist: String? = null,
    val artistId: String? = null,
    val track: Int? = null,
    val discNumber: Int? = null,
    val year: Int? = null,
    val genre: String? = null,
    val genres: List<SubsonicGenreRefDto>? = null,
    val coverArt: String? = null,
    val size: Long? = null,
    val contentType: String? = null,
    val suffix: String? = null,
    val transcodedContentType: String? = null,
    val transcodedSuffix: String? = null,
    val duration: Int? = null,
    val bitRate: Int? = null,
    val channelCount: Int? = null,
    val musicBrainzId: String? = null,
    val username: String = "",
    val minutesAgo: Int? = null,
    val playerId: Int? = null,
    val playerName: String? = null,
    val position: Long? = null,
    val state: String? = null,
)

@Serializable
data class SubsonicUsersDto(
    val user: List<SubsonicUserDto> = emptyList(),
)

@Serializable
data class SubsonicUserDto(
    val username: String = "",
    val email: String? = null,
    val adminRole: Boolean = false,
    val folder: List<Int> = emptyList(),
)

@Serializable
data class SubsonicMusicFoldersDto(
    val musicFolder: List<SubsonicMusicFolderDto> = emptyList(),
)

@Serializable
data class SubsonicMusicFolderDto(
    val id: Int = 0,
    val name: String? = null,
)

@Serializable
data class SubsonicArtistsDto(
    val index: List<SubsonicArtistIndexDto> = emptyList(),
)

@Serializable
data class SubsonicArtistIndexDto(
    val name: String = "",
    val artist: List<SubsonicArtistDto> = emptyList(),
)

@Serializable
data class SubsonicArtistDto(
    val id: String = "",
    val name: String = "",
    val coverArt: String? = null,
    val albumCount: Int? = null,
    val musicBrainzId: String? = null,
)

@Serializable
data class SubsonicArtistDetailDto(
    val id: String = "",
    val name: String = "",
    val coverArt: String? = null,
    val albumCount: Int? = null,
    val musicBrainzId: String? = null,
    val album: List<SubsonicAlbumDto> = emptyList(),
)

@Serializable
data class SubsonicAlbumListDto(
    val album: List<SubsonicAlbumDto> = emptyList(),
)

@Serializable
data class SubsonicAlbumDto(
    val id: String = "",
    val name: String? = null,
    val title: String? = null,
    val artist: String? = null,
    val artistId: String? = null,
    val coverArt: String? = null,
    val songCount: Int? = null,
    val duration: Int? = null,
    val created: String? = null,
    val year: Int? = null,
    val genre: String? = null,
    val genres: List<SubsonicGenreRefDto>? = null,
    val musicBrainzId: String? = null,
)

@Serializable
data class SubsonicAlbumDetailDto(
    val id: String = "",
    val name: String? = null,
    val title: String? = null,
    val artist: String? = null,
    val artistId: String? = null,
    val coverArt: String? = null,
    val songCount: Int? = null,
    val duration: Int? = null,
    val created: String? = null,
    val year: Int? = null,
    val genre: String? = null,
    val genres: List<SubsonicGenreRefDto>? = null,
    val musicBrainzId: String? = null,
    val song: List<SubsonicChildDto> = emptyList(),
)

@Serializable
data class SubsonicChildDto(
    val id: String = "",
    val parent: String? = null,
    val title: String = "",
    val album: String? = null,
    val albumId: String? = null,
    val artist: String? = null,
    val artistId: String? = null,
    val track: Int? = null,
    val discNumber: Int? = null,
    val year: Int? = null,
    val genre: String? = null,
    val genres: List<SubsonicGenreRefDto>? = null,
    val coverArt: String? = null,
    val size: Long? = null,
    val contentType: String? = null,
    val suffix: String? = null,
    val duration: Int? = null,
    val bitRate: Int? = null,
    val channelCount: Int? = null,
    val created: String? = null,
    val musicBrainzId: String? = null,
)
