package app.hononeko.miru.adapter.subsonic

import app.hononeko.miru.domain.MiruJson
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonPrimitive

/**
 * Tolerant JSON codec for Subsonic / OpenSubsonic responses: coerces explicit `null` collections
 * and primitive fields from Go/PHP/Python servers (e.g. `"entry": null`, `"folder": null`) to
 * Kotlin defaults and accepts lenient string/number primitives.
 */
internal val SubsonicJson: Json =
    Json(MiruJson) {
        coerceInputValues = true
        isLenient = true
    }

/**
 * Accepts JSON strings, JSON numbers, or `null` (coerced to `""`) for Subsonic ID fields whose
 * wire type varies across servers (e.g. `"id": 1` vs `"id": "1"`).
 */
internal object FlexibleStringSerializer : KSerializer<String> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("SubsonicFlexibleString", PrimitiveKind.STRING)

    override fun deserialize(decoder: Decoder): String {
        val jsonDecoder = decoder as? JsonDecoder ?: return decoder.decodeString()
        val element = jsonDecoder.decodeJsonElement()
        return when (element) {
            is JsonNull -> ""
            is JsonPrimitive -> element.content
            else -> ""
        }
    }

    override fun serialize(
        encoder: Encoder,
        value: String,
    ) {
        encoder.encodeString(value)
    }
}

/**
 * Accepts JSON strings, JSON numbers, or `null` for optional Subsonic ID fields such as
 * `playerId` (`1`, `"1"`, or `"symfonium-pixel"`).
 */
internal object FlexibleNullableStringSerializer : KSerializer<String?> {
    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("SubsonicFlexibleNullableString", PrimitiveKind.STRING)

    override fun deserialize(decoder: Decoder): String? {
        val jsonDecoder = decoder as? JsonDecoder ?: return decoder.decodeString()
        val element = jsonDecoder.decodeJsonElement()
        return when (element) {
            is JsonNull -> null
            is JsonPrimitive -> element.content
            else -> null
        }
    }

    override fun serialize(
        encoder: Encoder,
        value: String?,
    ) {
        if (value == null) {
            encoder.encodeString("")
        } else {
            encoder.encodeString(value)
        }
    }
}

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
    val serverId: String? = null,
    val instanceId: String? = null,
    val openSubsonic: Boolean? = null,
    val error: SubsonicErrorDto? = null,
    val openSubsonicExtensions: List<OpenSubsonicExtensionDto>? = null,
    val tokenInfo: SubsonicTokenInfoDto? = null,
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
data class SubsonicTokenInfoDto(
    val username: String? = null,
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
    @Serializable(with = FlexibleStringSerializer::class)
    val id: String = "",
    @Serializable(with = FlexibleNullableStringSerializer::class)
    val parent: String? = null,
    val title: String = "",
    val album: String? = null,
    @Serializable(with = FlexibleNullableStringSerializer::class)
    val albumId: String? = null,
    val artist: String? = null,
    @Serializable(with = FlexibleNullableStringSerializer::class)
    val artistId: String? = null,
    val track: Int? = null,
    val discNumber: Int? = null,
    val year: Int? = null,
    val genre: String? = null,
    val genres: List<SubsonicGenreRefDto>? = null,
    @Serializable(with = FlexibleNullableStringSerializer::class)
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
    @Serializable(with = FlexibleNullableStringSerializer::class)
    val playerId: String? = null,
    val playerName: String? = null,
    val positionMs: Long? = null,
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
    val folder: List<@Serializable(with = FlexibleStringSerializer::class) String> = emptyList(),
)

@Serializable
data class SubsonicMusicFoldersDto(
    val musicFolder: List<SubsonicMusicFolderDto> = emptyList(),
)

@Serializable
data class SubsonicMusicFolderDto(
    @Serializable(with = FlexibleStringSerializer::class)
    val id: String = "",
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
    @Serializable(with = FlexibleStringSerializer::class)
    val id: String = "",
    val name: String = "",
    @Serializable(with = FlexibleNullableStringSerializer::class)
    val coverArt: String? = null,
    val albumCount: Int? = null,
    val musicBrainzId: String? = null,
)

@Serializable
data class SubsonicArtistDetailDto(
    @Serializable(with = FlexibleStringSerializer::class)
    val id: String = "",
    val name: String = "",
    @Serializable(with = FlexibleNullableStringSerializer::class)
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
    @Serializable(with = FlexibleStringSerializer::class)
    val id: String = "",
    val name: String? = null,
    val title: String? = null,
    val artist: String? = null,
    @Serializable(with = FlexibleNullableStringSerializer::class)
    val artistId: String? = null,
    @Serializable(with = FlexibleNullableStringSerializer::class)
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
    @Serializable(with = FlexibleStringSerializer::class)
    val id: String = "",
    val name: String? = null,
    val title: String? = null,
    val artist: String? = null,
    @Serializable(with = FlexibleNullableStringSerializer::class)
    val artistId: String? = null,
    @Serializable(with = FlexibleNullableStringSerializer::class)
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
    @Serializable(with = FlexibleStringSerializer::class)
    val id: String = "",
    @Serializable(with = FlexibleNullableStringSerializer::class)
    val parent: String? = null,
    val title: String = "",
    val album: String? = null,
    @Serializable(with = FlexibleNullableStringSerializer::class)
    val albumId: String? = null,
    val artist: String? = null,
    @Serializable(with = FlexibleNullableStringSerializer::class)
    val artistId: String? = null,
    val track: Int? = null,
    val discNumber: Int? = null,
    val year: Int? = null,
    val genre: String? = null,
    val genres: List<SubsonicGenreRefDto>? = null,
    @Serializable(with = FlexibleNullableStringSerializer::class)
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
