package app.hononeko.miru.adapter.navidrome

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement

@Serializable
data class NavidromeLoginRequestDto(
    val username: String,
    val password: String,
) {
    override fun toString(): String = "NavidromeLoginRequestDto(username=$username, password=***)"
}

@Serializable
data class NavidromeLoginResponseDto(
    val id: String = "",
    val username: String = "",
    val name: String? = null,
    val isAdmin: Boolean = false,
    val token: String = "",
    val subsonicSalt: String? = null,
    val subsonicToken: String? = null,
) {
    override fun toString(): String =
        "NavidromeLoginResponseDto(id=$id, username=$username, isAdmin=$isAdmin, token=***, subsonicToken=***)"
}

@Serializable
data class NavidromeKeepAliveDto(
    val response: String = "",
    val id: String? = null,
)

@Serializable
data class NavidromeGenreDto(
    val id: String? = null,
    val name: String = "",
)

@Serializable
data class NavidromeUserLibraryDto(
    val id: Int = 0,
    val name: String? = null,
)

@Serializable
data class NavidromeUserDto(
    val id: String = "",
    val userName: String = "",
    val name: String? = null,
    val email: String? = null,
    val isAdmin: Boolean = false,
    val libraries: List<NavidromeUserLibraryDto>? = null,
)

@Serializable
data class NavidromeArtistDto(
    val id: String = "",
    val name: String = "",
    val albumCount: Int? = null,
    val songCount: Int? = null,
    val size: Long? = null,
    val genres: List<NavidromeGenreDto>? = null,
    val mbzArtistId: String? = null,
    val smallImageUrl: String? = null,
    val mediumImageUrl: String? = null,
    val largeImageUrl: String? = null,
)

@Serializable
data class NavidromeAlbumDto(
    val id: String = "",
    val name: String = "",
    val artist: String? = null,
    val artistId: String? = null,
    val albumArtist: String? = null,
    val albumArtistId: String? = null,
    val songCount: Int? = null,
    val duration: Double? = null,
    val size: Long? = null,
    val minYear: Int? = null,
    val maxYear: Int? = null,
    val genre: String? = null,
    val genres: List<NavidromeGenreDto>? = null,
    val createdAt: String? = null,
    val mbzAlbumId: String? = null,
    val mbzReleaseId: String? = null,
    val mbzReleaseGroupId: String? = null,
    val coverArtId: String? = null,
    val libraryId: Int? = null,
)

@Serializable
data class NavidromeSongDto(
    val id: String = "",
    val title: String = "",
    val album: String? = null,
    val albumId: String? = null,
    val artist: String? = null,
    val artistId: String? = null,
    val albumArtist: String? = null,
    val albumArtistId: String? = null,
    val trackNumber: Int? = null,
    val discNumber: Int? = null,
    val year: Int? = null,
    val size: Long? = null,
    val suffix: String? = null,
    val duration: Double? = null,
    val bitRate: Int? = null,
    val channels: Int? = null,
    val genre: String? = null,
    val genres: List<NavidromeGenreDto>? = null,
    val createdAt: String? = null,
    val mbzRecordingID: String? = null,
    val mbzRecordingId: String? = null,
    val mbzReleaseTrackId: String? = null,
    val mbzTrackId: String? = null,
    val mbzReleaseId: String? = null,
    val mbzAlbumId: String? = null,
    val mbzArtistId: String? = null,
    val libraryId: Int? = null,
)

@Serializable
data class NavidromeScanProgressEventDto(
    val scanning: Boolean = false,
    val count: Int? = null,
    val folderCount: Int? = null,
    val elapsedTime: Long? = null,
    val elapsed: Long? = null,
    val error: String? = null,
)

@Serializable
data class NavidromeServerStartEventDto(
    val startTime: String? = null,
    val version: String? = null,
)

@Serializable
data class NavidromeRefreshResourceEventDto(
    val artist: List<String>? = null,
    val album: List<String>? = null,
    val song: List<String>? = null,
    val playlist: List<String>? = null,
    @SerialName("*")
    val all: JsonElement? = null,
)

@Serializable
data class NavidromeNowPlayingCountEventDto(
    val count: Int? = null,
)
