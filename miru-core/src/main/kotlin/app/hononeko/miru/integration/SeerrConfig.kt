package app.hononeko.miru.integration

import app.hononeko.miru.adapter.MediaServerExternalUrl
import app.hononeko.miru.domain.MediaProviderGuid
import app.hononeko.miru.domain.MiruJson
import arrow.core.Either
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * Non-secret Seerr settings stored inside `external_integrations.config_json` (MRU-264).
 */
data class SeerrConfigSettings(
    val externalUrl: String? = null,
    val showExternalUrlToViewers: Boolean = false,
)

/**
 * Safe parser and serializer for Seerr's `external_integrations.config_json` payload.
 *
 * Clearing [SeerrConfigSettings.externalUrl] always resets [SeerrConfigSettings.showExternalUrlToViewers]
 * to `false` so internal `baseUrl` values never leak into browser links and stale viewer opt-ins
 * cannot reactivate unexpectedly.
 */
object SeerrConfigJson {
    private const val KEY_EXTERNAL_URL = "externalUrl"
    private const val KEY_SHOW_EXTERNAL_URL_TO_VIEWERS = "showExternalUrlToViewers"

    fun parse(configJson: String?): SeerrConfigSettings {
        val trimmed = configJson?.trim()?.takeIf { it.isNotEmpty() } ?: return SeerrConfigSettings()
        val obj =
            Either
                .catch { MiruJson.parseToJsonElement(trimmed) }
                .getOrNull() as? JsonObject
                ?: return SeerrConfigSettings()

        val rawExternalUrl = (obj[KEY_EXTERNAL_URL] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val externalUrl = MediaServerExternalUrl.validate(rawExternalUrl).getOrNull()
        val rawShowToViewers = (obj[KEY_SHOW_EXTERNAL_URL_TO_VIEWERS] as? JsonPrimitive)?.booleanOrNull == true
        return SeerrConfigSettings(
            externalUrl = externalUrl,
            showExternalUrlToViewers = externalUrl != null && rawShowToViewers,
        )
    }

    fun mergeInto(
        existingConfigJson: String?,
        settings: SeerrConfigSettings,
    ): String {
        val existingObj =
            existingConfigJson
                ?.trim()
                ?.takeIf { it.isNotEmpty() }
                ?.let { raw -> Either.catch { MiruJson.parseToJsonElement(raw) }.getOrNull() as? JsonObject }

        val merged = LinkedHashMap<String, JsonElement>()
        if (existingObj != null) {
            for ((key, value) in existingObj) {
                if (key != KEY_EXTERNAL_URL && key != KEY_SHOW_EXTERNAL_URL_TO_VIEWERS) {
                    merged[key] = value
                }
            }
        }

        val normalizedExternalUrl = MediaServerExternalUrl.validate(settings.externalUrl).getOrNull()
        if (normalizedExternalUrl != null) {
            merged[KEY_EXTERNAL_URL] = JsonPrimitive(normalizedExternalUrl)
            merged[KEY_SHOW_EXTERNAL_URL_TO_VIEWERS] = JsonPrimitive(settings.showExternalUrlToViewers)
        }
        return JsonObject(merged).toString()
    }
}

/**
 * Browser deep-link builder and TMDB ID extraction helpers for Seerr titles (MRU-264).
 */
object SeerrDeepLinkUrl {
    private const val TMDB_PREFIX = "tmdb://"

    fun buildTitleUrl(
        externalUrl: String?,
        mediaType: ExternalMediaType,
        tmdbId: Long?,
    ): String? {
        if (tmdbId == null || tmdbId <= 0L) return null
        val normalizedExternalUrl = MediaServerExternalUrl.validate(externalUrl).getOrNull() ?: return null
        val pathSegment =
            when (mediaType) {
                ExternalMediaType.MOVIE -> "movie"
                ExternalMediaType.TV -> "tv"
            }
        return "$normalizedExternalUrl/$pathSegment/$tmdbId"
    }

    fun extractTmdbId(guids: Iterable<String?>): Long? = guids.firstNotNullOfOrNull(::extractTmdbIdFromGuid)

    fun extractTmdbIdFromGuid(rawGuid: String?): Long? {
        val normalized = MediaProviderGuid.normalize(rawGuid) ?: return null
        if (!normalized.startsWith(TMDB_PREFIX)) return null
        val idPart = normalized.removePrefix(TMDB_PREFIX).substringBefore('/')
        return idPart.toLongOrNull()?.takeIf { it > 0L }
    }
}
