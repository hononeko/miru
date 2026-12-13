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

private val JELLYFIN_PROVIDER_SCHEME_MAP =
    mapOf(
        "tmdb" to "tmdb",
        "themoviedb" to "tmdb",
        "tvdb" to "tvdb",
        "thetvdb" to "tvdb",
        "imdb" to "imdb",
        "mbid" to "mbid",
        "musicbrainztrack" to "mbid",
        "musicbrainzrecording" to "mbid",
        "musicbrainzreleasegroup" to "mbid",
        "musicbrainzalbum" to "mbid",
        "musicbrainzartist" to "mbid",
        "musicbrainzalbumartist" to "mbid",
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

    fun fromJellyfinProviderIds(providerIds: Map<String, String>?): List<String> {
        if (providerIds.isNullOrEmpty()) return emptyList()
        val normalized = ArrayList<String>(providerIds.size)
        for ((rawKey, rawVal) in providerIds) {
            val scheme = JELLYFIN_PROVIDER_SCHEME_MAP[rawKey.trim().lowercase(Locale.ROOT)] ?: continue
            val value = normalizeProviderValue(scheme, rawVal.trim().trim('/')) ?: continue
            normalized += "$scheme://$value"
        }
        return normalized
            .distinct()
            .sortedWith(compareBy<String>({ schemeRank(it) }, { it }))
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
