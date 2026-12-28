package app.hononeko.miru.integration

import app.hononeko.miru.adapter.MediaServerExternalUrl
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.domain.MediaProviderGuid
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.raise.either
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * Non-secret Seerr settings stored inside `external_integrations.config_json` (MRU-264).
 */
data class SeerrConfigSettings(
    val externalUrl: String? = null,
    val showExternalUrlToViewers: Boolean = false,
    val allowTriage: Boolean = true,
)

/**
 * Explicit schema & allowlist validator for Seerr's `external_integrations.config_json` payload.
 */
object SeerrConfigSpec : ExternalIntegrationConfigSpec {
    internal const val KEY_EXTERNAL_URL = "externalUrl"
    internal const val KEY_SHOW_EXTERNAL_URL_TO_VIEWERS = "showExternalUrlToViewers"
    internal const val KEY_ALLOW_TRIAGE = "allowTriage"

    override val type: IntegrationType = IntegrationType.SEERR
    override val requiredFeature: MiruFeature = MiruFeature.SEERR_INTEGRATION
    override val secretFieldName: String = "apiKey"
    override val secretDisplayName: String = "Seerr API key"
    override val allowedConfigKeys: Set<String> =
        setOf(KEY_EXTERNAL_URL, KEY_SHOW_EXTERNAL_URL_TO_VIEWERS, KEY_ALLOW_TRIAGE)

    override fun validateConfigObject(obj: JsonObject): Either<MiruError.ValidationError, JsonObject> =
        either {
            val normalized = LinkedHashMap<String, JsonElement>()

            val externalUrlElement = obj[KEY_EXTERNAL_URL]
            val normalizedExternalUrl =
                when (externalUrlElement) {
                    null, JsonNull -> null
                    is JsonPrimitive -> {
                        if (!externalUrlElement.isString) {
                            raise(
                                MiruError.ValidationError(
                                    message = "Invalid Seerr externalUrl configuration",
                                    fieldErrors = mapOf(KEY_EXTERNAL_URL to "must be a string"),
                                ),
                            )
                        }
                        MediaServerExternalUrl.validate(externalUrlElement.content).bind()
                    }
                    else ->
                        raise(
                            MiruError.ValidationError(
                                message = "Invalid Seerr externalUrl configuration",
                                fieldErrors = mapOf(KEY_EXTERNAL_URL to "must be a string"),
                            ),
                        )
                }

            val showToViewersElement = obj[KEY_SHOW_EXTERNAL_URL_TO_VIEWERS]
            val showToViewers =
                when (showToViewersElement) {
                    null, JsonNull -> false
                    is JsonPrimitive ->
                        if (showToViewersElement.isString) {
                            raise(
                                MiruError.ValidationError(
                                    message = "Invalid Seerr showExternalUrlToViewers configuration",
                                    fieldErrors = mapOf(KEY_SHOW_EXTERNAL_URL_TO_VIEWERS to "must be a boolean"),
                                ),
                            )
                        } else {
                            showToViewersElement.booleanOrNull
                                ?: raise(
                                    MiruError.ValidationError(
                                        message = "Invalid Seerr showExternalUrlToViewers configuration",
                                        fieldErrors = mapOf(KEY_SHOW_EXTERNAL_URL_TO_VIEWERS to "must be a boolean"),
                                    ),
                                )
                        }
                    else ->
                        raise(
                            MiruError.ValidationError(
                                message = "Invalid Seerr showExternalUrlToViewers configuration",
                                fieldErrors = mapOf(KEY_SHOW_EXTERNAL_URL_TO_VIEWERS to "must be a boolean"),
                            ),
                        )
                }

            val allowTriage =
                parseBooleanField(
                    element = obj[KEY_ALLOW_TRIAGE],
                    fieldName = KEY_ALLOW_TRIAGE,
                    defaultValue = true,
                ).bind()

            if (normalizedExternalUrl != null) {
                normalized[KEY_EXTERNAL_URL] = JsonPrimitive(normalizedExternalUrl)
                normalized[KEY_SHOW_EXTERNAL_URL_TO_VIEWERS] = JsonPrimitive(showToViewers)
            }
            if (!allowTriage) {
                normalized[KEY_ALLOW_TRIAGE] = JsonPrimitive(false)
            }
            JsonObject(normalized)
        }

    private fun parseBooleanField(
        element: JsonElement?,
        fieldName: String,
        defaultValue: Boolean,
    ): Either<MiruError.ValidationError, Boolean> =
        either {
            when (element) {
                null, JsonNull -> defaultValue
                is JsonPrimitive ->
                    if (element.isString) {
                        raise(
                            MiruError.ValidationError(
                                message = "Invalid Seerr $fieldName configuration",
                                fieldErrors = mapOf(fieldName to "must be a boolean"),
                            ),
                        )
                    } else {
                        element.booleanOrNull
                            ?: raise(
                                MiruError.ValidationError(
                                    message = "Invalid Seerr $fieldName configuration",
                                    fieldErrors = mapOf(fieldName to "must be a boolean"),
                                ),
                            )
                    }
                else ->
                    raise(
                        MiruError.ValidationError(
                            message = "Invalid Seerr $fieldName configuration",
                            fieldErrors = mapOf(fieldName to "must be a boolean"),
                        ),
                    )
            }
        }
}

/**
 * Safe parser and serializer for Seerr's `external_integrations.config_json` payload.
 *
 * Clearing [SeerrConfigSettings.externalUrl] always resets [SeerrConfigSettings.showExternalUrlToViewers]
 * to `false` so internal `baseUrl` values never leak into browser links and stale viewer opt-ins
 * cannot reactivate unexpectedly.
 */
object SeerrConfigJson {
    fun parse(configJson: String?): SeerrConfigSettings {
        val trimmed = configJson?.trim()?.takeIf { it.isNotEmpty() } ?: return SeerrConfigSettings()
        val obj =
            Either
                .catch { MiruJson.parseToJsonElement(trimmed) }
                .getOrNull() as? JsonObject
                ?: return SeerrConfigSettings()

        val rawExternalUrl = (obj[SeerrConfigSpec.KEY_EXTERNAL_URL] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val externalUrl = MediaServerExternalUrl.validate(rawExternalUrl).getOrNull()
        val rawShowToViewers =
            (obj[SeerrConfigSpec.KEY_SHOW_EXTERNAL_URL_TO_VIEWERS] as? JsonPrimitive)?.booleanOrNull == true
        val rawAllowTriage =
            (obj[SeerrConfigSpec.KEY_ALLOW_TRIAGE] as? JsonPrimitive)?.booleanOrNull ?: true
        return SeerrConfigSettings(
            externalUrl = externalUrl,
            showExternalUrlToViewers = externalUrl != null && rawShowToViewers,
            allowTriage = rawAllowTriage,
        )
    }

    /** Serializes strictly the allowlisted Seerr non-secret config settings. */
    fun serialize(settings: SeerrConfigSettings): String {
        val fields = LinkedHashMap<String, JsonElement>()
        val normalizedExternalUrl = MediaServerExternalUrl.validate(settings.externalUrl).getOrNull()
        if (normalizedExternalUrl != null) {
            fields[SeerrConfigSpec.KEY_EXTERNAL_URL] = JsonPrimitive(normalizedExternalUrl)
            fields[SeerrConfigSpec.KEY_SHOW_EXTERNAL_URL_TO_VIEWERS] = JsonPrimitive(settings.showExternalUrlToViewers)
        }
        if (!settings.allowTriage) {
            fields[SeerrConfigSpec.KEY_ALLOW_TRIAGE] = JsonPrimitive(false)
        }
        return JsonObject(fields).toString()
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
