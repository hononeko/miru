package app.hononeko.miru.domain

import java.text.Normalizer
import java.util.Locale

private val SCHEME_PRIORITY =
    mapOf(
        "tmdb" to 0,
        "tvdb" to 1,
        "imdb" to 2,
        "mbid" to 3,
    )

private data class JellyfinProviderMapping(
    val scheme: String,
    val keyPriority: Int,
)

private val JELLYFIN_VIDEO_PROVIDER_MAP =
    mapOf(
        "tmdb" to JellyfinProviderMapping("tmdb", 0),
        "themoviedb" to JellyfinProviderMapping("tmdb", 1),
        "tvdb" to JellyfinProviderMapping("tvdb", 0),
        "thetvdb" to JellyfinProviderMapping("tvdb", 1),
        "imdb" to JellyfinProviderMapping("imdb", 0),
    )

private val JELLYFIN_TRACK_PROVIDER_MAP =
    mapOf(
        "musicbrainzrecording" to JellyfinProviderMapping("mbid", 0),
        "musicbrainztrack" to JellyfinProviderMapping("mbid", 1),
        "mbid" to JellyfinProviderMapping("mbid", 2),
    )

private val JELLYFIN_ALBUM_PROVIDER_MAP =
    mapOf(
        "musicbrainzalbum" to JellyfinProviderMapping("mbid", 0),
        "musicbrainzreleasegroup" to JellyfinProviderMapping("mbid", 1),
        "mbid" to JellyfinProviderMapping("mbid", 2),
    )

private val JELLYFIN_ARTIST_PROVIDER_MAP =
    mapOf(
        "musicbrainzartist" to JellyfinProviderMapping("mbid", 0),
        "musicbrainzalbumartist" to JellyfinProviderMapping("mbid", 1),
        "mbid" to JellyfinProviderMapping("mbid", 2),
    )

private val JELLYFIN_TRACK_GRANDPARENT_ARTIST_MAP =
    mapOf(
        "musicbrainzalbumartist" to JellyfinProviderMapping("mbid", 0),
        "musicbrainzartist" to JellyfinProviderMapping("mbid", 1),
    )

private val JELLYFIN_UNSCOPED_PROVIDER_MAP =
    JELLYFIN_VIDEO_PROVIDER_MAP +
        mapOf(
            "mbid" to JellyfinProviderMapping("mbid", 0),
            "musicbrainzrecording" to JellyfinProviderMapping("mbid", 1),
            "musicbrainztrack" to JellyfinProviderMapping("mbid", 2),
            "musicbrainzalbum" to JellyfinProviderMapping("mbid", 3),
            "musicbrainzreleasegroup" to JellyfinProviderMapping("mbid", 4),
            "musicbrainzartist" to JellyfinProviderMapping("mbid", 5),
            "musicbrainzalbumartist" to JellyfinProviderMapping("mbid", 6),
        )

private val PLEX_LEGACY_SCHEME_MAP =
    mapOf(
        "tmdb" to "tmdb",
        "themoviedb" to "tmdb",
        "com.plexapp.agents.themoviedb" to "tmdb",
        "tvdb" to "tvdb",
        "thetvdb" to "tvdb",
        "com.plexapp.agents.thetvdb" to "tvdb",
        "imdb" to "imdb",
        "com.plexapp.agents.imdb" to "imdb",
        "mbid" to "mbid",
        "musicbrainz" to "mbid",
        "com.plexapp.agents.musicbrainz" to "mbid",
    )

private const val MAX_GUID_LENGTH = 160

/**
 * Normalizes external media provider identifiers from Plex (`Guid[]`, `guid`, `grandparentGuid`) and
 * Jellyfin (`ProviderIds`) into canonical `<scheme>://<id>` strings (`tmdb://`, `tvdb://`, `imdb://`, `mbid://`).
 */
object MediaProviderGuid {
    /**
     * Parses a user- or API-supplied external media identifier into canonical `<scheme>://<id>` form.
     * Accepts both `<scheme>://<id>` (e.g. `tmdb://1399`, `imdb://tt0944947`) and `<scheme>:<id>`
     * shorthand (e.g. `tmdb:1399`, `imdb:tt0944947`) for supported canonical schemes.
     */
    fun parseLookupInput(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_GUID_LENGTH } ?: return null
        normalize(trimmed)?.let { return it }
        val colonIdx = trimmed.indexOf(':')
        if (colonIdx <= 0 || trimmed.contains("://")) return null
        val scheme = trimmed.substring(0, colonIdx).lowercase(Locale.ROOT)
        if (scheme !in SCHEME_PRIORITY) return null
        val rest = trimmed.substring(colonIdx + 1)
        if (rest.startsWith("/")) return null
        return normalize("$scheme://$rest")
    }

    fun normalize(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() && it.length <= MAX_GUID_LENGTH } ?: return null
        val sepIdx = trimmed.indexOf("://")
        if (sepIdx <= 0) return null
        val rawScheme = trimmed.substring(0, sepIdx).lowercase(Locale.ROOT)
        val canonicalScheme = PLEX_LEGACY_SCHEME_MAP[rawScheme] ?: return null
        val afterScheme =
            trimmed
                .substring(sepIdx + 3)
                .substringBefore('?')
                .substringBefore('#')
                .trim()
                .trim('/')
        if (afterScheme.isEmpty()) return null
        val normalizedId = normalizeProviderValue(canonicalScheme, afterScheme) ?: return null
        return "$canonicalScheme://$normalizedId"
    }

    fun normalizeAll(rawGuids: Iterable<String?>): List<String> =
        rawGuids
            .mapNotNull(::normalize)
            .distinct()
            .sortedWith(compareBy<String>({ schemeRank(it) }, { it }))

    fun selectPrimary(normalizedGuids: Collection<String>): String? =
        normalizedGuids.minWithOrNull(compareBy<String>({ schemeRank(it) }, { it }))

    /**
     * Selects the primary GUID from a collection that is already ordered by preference within the
     * same scheme (for example, `MusicBrainzRecording` ahead of `MusicBrainzTrack`).
     */
    fun selectPrimaryOrdered(normalizedGuids: Collection<String>): String? =
        normalizedGuids.minByOrNull(::schemeRank)

    fun fromPlexGuids(
        primaryGuid: String?,
        guidEntries: Iterable<String?>?,
    ): List<String> {
        val candidates = ArrayList<String?>()
        if (guidEntries != null) {
            for (entry in guidEntries) {
                candidates += entry
            }
        }
        if (primaryGuid != null) {
            candidates += primaryGuid
        }
        return normalizeAll(candidates)
    }

    fun extractShowGuid(
        grandparentGuid: String?,
        episodeGuid: String? = null,
    ): String? {
        normalize(grandparentGuid)?.let { return stripEpisodePath(it) }
        val epNorm = normalize(episodeGuid) ?: return null
        // Legacy Plex episode agent URIs encode show/season/episode as e.g. tvdb://81189/1/2.
        return if (epNorm.substringAfter("://").contains('/')) {
            stripEpisodePath(epNorm)
        } else {
            null
        }
    }

    /**
     * Extracts canonical `<scheme>://<id>` GUIDs from Jellyfin `ProviderIds`, scoped by [mediaType]
     * when provided so album/artist MusicBrainz IDs on tracks never leak into the track's own
     * entity GUIDs (and vice versa). When [mediaType] is `null` or blank, all recognized schemes
     * are extracted for legacy callers.
     */
    fun fromJellyfinProviderIds(
        providerIds: Map<String, String>?,
        mediaType: String? = null,
    ): List<String> {
        val normalizedType = mediaType?.trim()?.lowercase(Locale.ROOT)?.takeIf { it.isNotEmpty() }
        val mapping =
            when (normalizedType) {
                null -> JELLYFIN_UNSCOPED_PROVIDER_MAP
                "track" -> JELLYFIN_TRACK_PROVIDER_MAP
                "album" -> JELLYFIN_ALBUM_PROVIDER_MAP
                "artist" -> JELLYFIN_ARTIST_PROVIDER_MAP
                else -> JELLYFIN_VIDEO_PROVIDER_MAP
            }
        return extractJellyfinGuids(providerIds, mapping)
    }

    /**
     * Extracts canonical artist `mbid://` GUIDs (`MusicBrainzAlbumArtist` preferred over
     * `MusicBrainzArtist`) from a Jellyfin track's `ProviderIds` for grandparent artist linking.
     */
    fun extractJellyfinArtistGuids(providerIds: Map<String, String>?): List<String> =
        extractJellyfinGuids(providerIds, JELLYFIN_TRACK_GRANDPARENT_ARTIST_MAP)

    private fun extractJellyfinGuids(
        providerIds: Map<String, String>?,
        mapping: Map<String, JellyfinProviderMapping>,
    ): List<String> {
        if (providerIds.isNullOrEmpty()) return emptyList()
        val candidates = ArrayList<Pair<Int, String>>(providerIds.size)
        for ((rawKey, rawVal) in providerIds) {
            val mapped = mapping[rawKey.trim().lowercase(Locale.ROOT)] ?: continue
            val value = normalizeProviderValue(mapped.scheme, rawVal.trim().trim('/')) ?: continue
            candidates += mapped.keyPriority to "${mapped.scheme}://$value"
        }
        return candidates
            .sortedWith(compareBy<Pair<Int, String>>({ schemeRank(it.second) }, { it.first }, { it.second }))
            .map { it.second }
            .distinct()
    }

    private fun normalizeProviderValue(
        scheme: String,
        rawValue: String,
    ): String? {
        val cleaned = rawValue.trim().trim('/').lowercase(Locale.ROOT)
        if (cleaned.isEmpty() || cleaned.any { it.isWhitespace() }) return null
        return when (scheme) {
            "imdb" -> cleaned.takeIf { it.startsWith("tt") && it.length > 2 }
            else -> cleaned
        }
    }

    private fun stripEpisodePath(canonicalGuid: String): String {
        val scheme = canonicalGuid.substringBefore("://")
        val value = canonicalGuid.substringAfter("://").substringBefore('/')
        return "$scheme://$value"
    }

    private fun schemeRank(guid: String): Int =
        SCHEME_PRIORITY[guid.substringBefore("://")] ?: Int.MAX_VALUE
}

/**
 * Deterministic ASCII-folded, lowercased, trimmed title key for Canonical Media Graph lookups.
 * Strips Latin combining diacritics via Unicode NFD (`Pokémon` -> `pokemon`, `Amélie` -> `amelie`,
 * `Über Show` -> `uber show`, `Björk` -> `bjork`) while preserving non-Latin scripts (`日本語`, `Кино`)
 * in deterministic lowercased UTF-8 so indexed equality lookups work identically on SQLite and PostgreSQL.
 */
fun foldTitleForGraph(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return ""
    val decomposed = Normalizer.normalize(trimmed, Normalizer.Form.NFD)
    val sb = StringBuilder(decomposed.length)
    for (ch in decomposed) {
        if (Character.getType(ch) != Character.NON_SPACING_MARK.toInt()) {
            sb.append(ch)
        }
    }
    return sb.toString().lowercase(Locale.ROOT)
}
