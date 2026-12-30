package app.hononeko.miru.config

import app.hononeko.miru.adapter.MediaServerExternalUrl
import app.hononeko.miru.adapter.MediaServerUrlSafety
import app.hononeko.miru.integration.SeerrConfigSpec
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

private const val SEERR_API_KEY_MAX_LENGTH = 1_024

internal fun parseSeerrIntegrationConfig(
    get: (envKey: String, hoconPath: String, fallbackEnvKey: String?) -> String?,
    errors: MutableMap<String, String>,
): SeerrIntegrationConfig {
    val enabled =
        parseBooleanValue(
            envKey = "ENABLE_SEERR_INTEGRATION",
            raw = get("ENABLE_SEERR_INTEGRATION", "miru.integrations.seerr.enabled", null),
            default = false,
            errors = errors,
        )
    val rawUrl = get("SEERR_URL", "miru.integrations.seerr.url", null)
    val rawApiKey = get("SEERR_API_KEY", "miru.integrations.seerr.apiKey", null)
    val rawExternalUrl = get("SEERR_EXTERNAL_URL", "miru.integrations.seerr.externalUrl", null)
    val rawShowToViewers = get("SEERR_SHOW_EXTERNAL_URL_TO_VIEWERS", "miru.integrations.seerr.showExternalUrlToViewers", null)
    val rawRequestsEnabled = get("SEERR_REQUESTS_ENABLED", "miru.integrations.seerr.requestsEnabled", null)
    val rawIssuesEnabled = get("SEERR_ISSUES_ENABLED", "miru.integrations.seerr.issuesEnabled", null)

    val declaredKeys =
        listOfNotNull(
            "SEERR_URL".takeIf { rawUrl != null },
            "SEERR_API_KEY".takeIf { rawApiKey != null },
            "SEERR_EXTERNAL_URL".takeIf { rawExternalUrl != null },
            "SEERR_SHOW_EXTERNAL_URL_TO_VIEWERS".takeIf { rawShowToViewers != null },
            "SEERR_REQUESTS_ENABLED".takeIf { rawRequestsEnabled != null },
            "SEERR_ISSUES_ENABLED".takeIf { rawIssuesEnabled != null },
        )

    if (declaredKeys.isEmpty()) {
        return SeerrIntegrationConfig(enabled = enabled)
    }

    if (!enabled) {
        for (key in declaredKeys) {
            errors[key] = "requires Seerr integration to be enabled (set ENABLE_SEERR_INTEGRATION=true)"
        }
        return SeerrIntegrationConfig(enabled = false)
    }

    val normalizedUrl = validateDeclaredSeerrUrl(rawUrl, errors)
    val normalizedApiKey = validateDeclaredSeerrApiKey(rawApiKey, errors)
    val normalizedExternalUrl =
        rawExternalUrl?.let { raw ->
            MediaServerExternalUrl.validate(raw).fold(
                ifLeft = { err ->
                    errors["SEERR_EXTERNAL_URL"] = err.fieldErrors["externalUrl"] ?: err.message
                    null
                },
                ifRight = { it },
            )
        }
    val showToViewers =
        parseBooleanValue("SEERR_SHOW_EXTERNAL_URL_TO_VIEWERS", rawShowToViewers, false, errors)
    val requestsEnabled =
        parseBooleanValue("SEERR_REQUESTS_ENABLED", rawRequestsEnabled, true, errors)
    val issuesEnabled =
        parseBooleanValue("SEERR_ISSUES_ENABLED", rawIssuesEnabled, true, errors)

    if (showToViewers && rawExternalUrl == null) {
        errors["SEERR_SHOW_EXTERNAL_URL_TO_VIEWERS"] = "requires SEERR_EXTERNAL_URL to be set when true"
    }

    validateDeclaredSeerrConfigObject(
        externalUrl = normalizedExternalUrl,
        showToViewers = showToViewers,
        requestsEnabled = requestsEnabled,
        issuesEnabled = issuesEnabled,
        errors = errors,
    )

    return SeerrIntegrationConfig(
        enabled = true,
        url = normalizedUrl,
        apiKey = normalizedApiKey,
        externalUrl = normalizedExternalUrl,
        showExternalUrlToViewers = normalizedExternalUrl != null && showToViewers,
        requestsEnabled = requestsEnabled,
        issuesEnabled = issuesEnabled,
        isDeclared = true,
    )
}

private fun validateDeclaredSeerrUrl(
    rawUrl: String?,
    errors: MutableMap<String, String>,
): String? {
    if (rawUrl == null) {
        errors["SEERR_URL"] = "is required when declaring Seerr via SEERR_* environment variables"
        return null
    }
    return MediaServerUrlSafety.validateBaseUrlSyntax(rawUrl = rawUrl, fieldName = "baseUrl").fold(
        ifLeft = { err ->
            errors["SEERR_URL"] = err.fieldErrors["baseUrl"] ?: err.message
            null
        },
        ifRight = { it },
    )
}

private fun validateDeclaredSeerrApiKey(
    rawApiKey: String?,
    errors: MutableMap<String, String>,
): String? {
    if (rawApiKey == null) {
        errors["SEERR_API_KEY"] = "is required when declaring Seerr via SEERR_* environment variables"
        return null
    }
    val trimmed = rawApiKey.trim()
    if (trimmed.isEmpty() || trimmed.length > SEERR_API_KEY_MAX_LENGTH || trimmed.any { it.isISOControl() }) {
        errors["SEERR_API_KEY"] = "must be between 1 and $SEERR_API_KEY_MAX_LENGTH printable characters"
        return null
    }
    return trimmed
}

private fun validateDeclaredSeerrConfigObject(
    externalUrl: String?,
    showToViewers: Boolean,
    requestsEnabled: Boolean,
    issuesEnabled: Boolean,
    errors: MutableMap<String, String>,
) {
    val fields = LinkedHashMap<String, JsonElement>()
    if (externalUrl != null) {
        fields[SeerrConfigSpec.KEY_EXTERNAL_URL] = JsonPrimitive(externalUrl)
        fields[SeerrConfigSpec.KEY_SHOW_EXTERNAL_URL_TO_VIEWERS] = JsonPrimitive(showToViewers)
    }
    if (!requestsEnabled) {
        fields[SeerrConfigSpec.KEY_REQUESTS_ENABLED] = JsonPrimitive(false)
    }
    if (!issuesEnabled) {
        fields[SeerrConfigSpec.KEY_ISSUES_ENABLED] = JsonPrimitive(false)
    }
    SeerrConfigSpec.validateConfigObject(JsonObject(fields)).onLeft { err ->
        for ((field, msg) in err.fieldErrors) {
            val envKey =
                when (field) {
                    SeerrConfigSpec.KEY_EXTERNAL_URL -> "SEERR_EXTERNAL_URL"
                    SeerrConfigSpec.KEY_SHOW_EXTERNAL_URL_TO_VIEWERS -> "SEERR_SHOW_EXTERNAL_URL_TO_VIEWERS"
                    SeerrConfigSpec.KEY_REQUESTS_ENABLED -> "SEERR_REQUESTS_ENABLED"
                    SeerrConfigSpec.KEY_ISSUES_ENABLED -> "SEERR_ISSUES_ENABLED"
                    else -> "ENABLE_SEERR_INTEGRATION"
                }
            errors.putIfAbsent(envKey, msg)
        }
    }
}

private fun parseBooleanValue(
    envKey: String,
    raw: String?,
    default: Boolean,
    errors: MutableMap<String, String>,
): Boolean {
    if (raw == null) return default
    val parsed = raw.toBooleanStrictOrNull()
    if (parsed == null) {
        errors[envKey] = "must be 'true' or 'false'"
        return default
    }
    return parsed
}
