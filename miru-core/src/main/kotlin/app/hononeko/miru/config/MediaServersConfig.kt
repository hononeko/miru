package app.hononeko.miru.config

import app.hononeko.miru.adapter.MediaServerExternalUrl
import app.hononeko.miru.adapter.MediaServerProviderCatalog
import app.hononeko.miru.adapter.ServerAuthMethod
import app.hononeko.miru.adapter.ServerCredentials
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.MediaServerSlug
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import java.util.Locale

private const val MEDIA_SERVER_ENV_PREFIX = "MEDIA_SERVER_"
private const val MIN_POLL_INTERVAL_SECONDS = 5
private const val MAX_TOKEN_LENGTH = 4096
private const val MAX_USERNAME_LENGTH = 256
private const val MAX_NAME_LENGTH = 128
private const val ASCII_SPACE = 0x20
private const val ASCII_DEL = 0x7F
private const val UPGRADE_GUIDE_REF = "See docs/upgrading/2.0.md"

private val VALID_SERVER_KEY_REGEX = Regex("^[A-Z0-9]+(?:_[A-Z0-9]+)*$")

private enum class DeclaredServerField(
    val suffix: String,
) {
    REQUEST_TIMEOUT_SECONDS("_REQUEST_TIMEOUT_SECONDS"),
    POLL_INTERVAL_SECONDS("_POLL_INTERVAL_SECONDS"),
    ALLOW_SELF_LINKING("_ALLOW_SELF_LINKING"),
    WEBSOCKET_ENABLED("_WEBSOCKET_ENABLED"),
    CLIENT_IDENTIFIER("_CLIENT_IDENTIFIER"),
    EXTERNAL_URL("_EXTERNAL_URL"),
    USERNAME("_USERNAME"),
    PASSWORD("_PASSWORD"),
    TOKEN("_TOKEN"),
    TYPE("_TYPE"),
    SLUG("_SLUG"),
    NAME("_NAME"),
    URL("_URL"),
}

private val FIELDS_LONGEST_FIRST = DeclaredServerField.entries.sortedByDescending { it.suffix.length }

private val REMOVED_V1_SERVER_ENV_VARS: Map<String, String> =
    linkedMapOf(
        "PLEX_URL" to
            "removed in Miru 2.0; use MEDIA_SERVER_<KEY>_TYPE=plex, MEDIA_SERVER_<KEY>_URL, and " +
            "MEDIA_SERVER_<KEY>_TOKEN (or connect from Admin UI). $UPGRADE_GUIDE_REF",
        "PLEX_TOKEN" to
            "removed in Miru 2.0; use MEDIA_SERVER_<KEY>_TYPE=plex, MEDIA_SERVER_<KEY>_URL, and " +
            "MEDIA_SERVER_<KEY>_TOKEN (or connect from Admin UI). $UPGRADE_GUIDE_REF",
        "PLEX_POLL_INTERVAL_SECONDS" to
            "removed in Miru 2.0; use MEDIA_SERVERS_POLL_INTERVAL_SECONDS (global) or " +
            "MEDIA_SERVER_<KEY>_POLL_INTERVAL_SECONDS (per server). $UPGRADE_GUIDE_REF",
        "PLEX_WEBSOCKET_ENABLED" to
            "removed in Miru 2.0; use MEDIA_SERVERS_WEBSOCKET_ENABLED (global) or " +
            "MEDIA_SERVER_<KEY>_WEBSOCKET_ENABLED (per server). $UPGRADE_GUIDE_REF",
        "PLEX_CLIENT_IDENTIFIER" to
            "removed in Miru 2.0; use MEDIA_SERVER_<KEY>_CLIENT_IDENTIFIER (optional). $UPGRADE_GUIDE_REF",
        "JELLYFIN_URL" to
            "removed in Miru 2.0; use MEDIA_SERVER_<KEY>_TYPE=jellyfin, MEDIA_SERVER_<KEY>_URL, and " +
            "MEDIA_SERVER_<KEY>_TOKEN (or connect from Admin UI). $UPGRADE_GUIDE_REF",
        "JELLYFIN_API_KEY" to
            "removed in Miru 2.0; use MEDIA_SERVER_<KEY>_TYPE=jellyfin, MEDIA_SERVER_<KEY>_URL, and " +
            "MEDIA_SERVER_<KEY>_TOKEN (or connect from Admin UI). $UPGRADE_GUIDE_REF",
        "JELLYFIN_POLL_INTERVAL_SECONDS" to
            "removed in Miru 2.0; use MEDIA_SERVERS_POLL_INTERVAL_SECONDS (global) or " +
            "MEDIA_SERVER_<KEY>_POLL_INTERVAL_SECONDS (per server). $UPGRADE_GUIDE_REF",
        "JELLYFIN_WEBSOCKET_ENABLED" to
            "removed in Miru 2.0; use MEDIA_SERVERS_WEBSOCKET_ENABLED (global) or " +
            "MEDIA_SERVER_<KEY>_WEBSOCKET_ENABLED (per server). $UPGRADE_GUIDE_REF",
        "JELLYFIN_CLIENT_IDENTIFIER" to
            "removed in Miru 2.0; use MEDIA_SERVER_<KEY>_CLIENT_IDENTIFIER (optional). $UPGRADE_GUIDE_REF",
    )

/**
 * Category-level opt-in feature flags for music and Live TV capabilities.
 */
data class MediaServerFeaturesConfig(
    val music: Boolean = false,
    val liveTv: Boolean = false,
)

/**
 * A declaratively configured media server declared via keyed `MEDIA_SERVER_<KEY>_*` environment variables.
 */
data class DeclaredMediaServerConfig(
    val key: String,
    val serverType: String,
    val baseUrl: String,
    val credentials: ServerCredentials,
    val name: String? = null,
    val slug: String? = null,
    val externalUrl: String? = null,
    val pollIntervalSeconds: Int? = null,
    val requestTimeoutSeconds: Int? = null,
    val websocketEnabled: Boolean? = null,
    val clientIdentifier: String? = null,
    val allowSelfLinking: Boolean = false,
) {
    /** Raw secret value derived from [credentials] for legacy token-only callers. */
    val token: String
        get() = credentials.secretValue()

    constructor(
        key: String,
        serverType: String,
        baseUrl: String,
        token: String,
        name: String? = null,
        slug: String? = null,
        externalUrl: String? = null,
        pollIntervalSeconds: Int? = null,
        requestTimeoutSeconds: Int? = null,
        websocketEnabled: Boolean? = null,
        clientIdentifier: String? = null,
        allowSelfLinking: Boolean = false,
    ) : this(
        key = key,
        serverType = serverType,
        baseUrl = baseUrl,
        credentials = ServerCredentials.Token(token),
        name = name,
        slug = slug,
        externalUrl = externalUrl,
        pollIntervalSeconds = pollIntervalSeconds,
        requestTimeoutSeconds = requestTimeoutSeconds,
        websocketEnabled = websocketEnabled,
        clientIdentifier = clientIdentifier,
        allowSelfLinking = allowSelfLinking,
    )

    override fun toString(): String =
        "DeclaredMediaServerConfig(key=$key, serverType=$serverType, baseUrl=$baseUrl, " +
            "credentials=$credentials, name=$name, slug=$slug, externalUrl=$externalUrl, " +
            "pollIntervalSeconds=$pollIntervalSeconds, requestTimeoutSeconds=$requestTimeoutSeconds, " +
            "websocketEnabled=$websocketEnabled, clientIdentifier=$clientIdentifier, allowSelfLinking=$allowSelfLinking)"
}

/**
 * Global media server defaults, server limit, category feature flags, Plex.tv discovery base URL,
 * and optional keyed declarative server definitions (`MEDIA_SERVER_<KEY>_*`).
 */
data class MediaServersConfig(
    val pollIntervalSeconds: Int = DEFAULT_POLL_INTERVAL_SECONDS,
    val requestTimeoutSeconds: Int = DEFAULT_REQUEST_TIMEOUT_SECONDS,
    val websocketEnabled: Boolean = true,
    val maxServers: Int = DEFAULT_MAX_SERVERS,
    val plexTvBaseUrl: String = DEFAULT_PLEX_TV_BASE_URL,
    val servers: List<DeclaredMediaServerConfig> = emptyList(),
    val features: MediaServerFeaturesConfig = MediaServerFeaturesConfig(),
) {
    companion object {
        const val DEFAULT_POLL_INTERVAL_SECONDS = 20
        const val DEFAULT_REQUEST_TIMEOUT_SECONDS = 15
        const val MIN_REQUEST_TIMEOUT_SECONDS = 5
        const val MAX_REQUEST_TIMEOUT_SECONDS = 120
        const val DEFAULT_MAX_SERVERS = 10
        const val MIN_MAX_SERVERS = 1
        const val MAX_MAX_SERVERS = 50
        const val DEFAULT_PLEX_TV_BASE_URL = "https://plex.tv"
    }
}

internal fun parseMediaServersConfig(
    env: Map<String, String>,
    get: (String, String, String?) -> String?,
    isValidHttpUrl: (String) -> Boolean,
    errors: MutableMap<String, String>,
    supportedServerTypes: Set<String>? = null,
): MediaServersConfig {
    rejectRemovedV1ServerEnvVars(env, errors)

    val pollRaw =
        get("MEDIA_SERVERS_POLL_INTERVAL_SECONDS", "miru.mediaServers.pollIntervalSeconds", null)
            ?: MediaServersConfig.DEFAULT_POLL_INTERVAL_SECONDS.toString()
    val pollSeconds = pollRaw.toIntOrNull()
    if (pollSeconds == null || pollSeconds < MIN_POLL_INTERVAL_SECONDS) {
        errors["MEDIA_SERVERS_POLL_INTERVAL_SECONDS"] = "must be an integer >= $MIN_POLL_INTERVAL_SECONDS"
    }

    val timeoutRaw =
        get("MEDIA_SERVERS_REQUEST_TIMEOUT_SECONDS", "miru.mediaServers.requestTimeoutSeconds", null)
            ?: MediaServersConfig.DEFAULT_REQUEST_TIMEOUT_SECONDS.toString()
    val requestTimeoutSeconds = timeoutRaw.toIntOrNull()
    if (requestTimeoutSeconds == null ||
        requestTimeoutSeconds !in MediaServersConfig.MIN_REQUEST_TIMEOUT_SECONDS..MediaServersConfig.MAX_REQUEST_TIMEOUT_SECONDS
    ) {
        errors["MEDIA_SERVERS_REQUEST_TIMEOUT_SECONDS"] =
            "must be an integer between ${MediaServersConfig.MIN_REQUEST_TIMEOUT_SECONDS} and " +
            "${MediaServersConfig.MAX_REQUEST_TIMEOUT_SECONDS}"
    }

    val wsRaw = get("MEDIA_SERVERS_WEBSOCKET_ENABLED", "miru.mediaServers.websocketEnabled", null) ?: "true"
    val wsEnabled = wsRaw.toBooleanStrictOrNull()
    if (wsEnabled == null) {
        errors["MEDIA_SERVERS_WEBSOCKET_ENABLED"] = "must be 'true' or 'false'"
    }

    val maxRaw =
        get("MIRU_MAX_MEDIA_SERVERS", "miru.mediaServers.maxServers", null)
            ?: MediaServersConfig.DEFAULT_MAX_SERVERS.toString()
    val maxServers = maxRaw.toIntOrNull()
    if (maxServers == null || maxServers !in MediaServersConfig.MIN_MAX_SERVERS..MediaServersConfig.MAX_MAX_SERVERS) {
        errors["MIRU_MAX_MEDIA_SERVERS"] =
            "must be an integer between ${MediaServersConfig.MIN_MAX_SERVERS} and ${MediaServersConfig.MAX_MAX_SERVERS}"
    }

    val plexTvBaseUrl =
        (get("PLEX_TV_BASE_URL", "miru.mediaServers.plexTvBaseUrl", null) ?: MediaServersConfig.DEFAULT_PLEX_TV_BASE_URL)
            .trimEnd('/')
    if (!isValidHttpUrl(plexTvBaseUrl)) {
        errors["PLEX_TV_BASE_URL"] = "must be a valid http:// or https:// URL"
    }

    val musicRaw = get("ENABLE_MUSIC", "miru.mediaServers.features.music.enabled", null) ?: "false"
    val musicEnabled = musicRaw.toBooleanStrictOrNull()
    if (musicEnabled == null) {
        errors["ENABLE_MUSIC"] = "must be 'true' or 'false'"
    }

    val liveTvRaw = get("ENABLE_LIVE_TV", "miru.mediaServers.features.liveTv.enabled", null) ?: "false"
    val liveTvEnabled = liveTvRaw.toBooleanStrictOrNull()
    if (liveTvEnabled == null) {
        errors["ENABLE_LIVE_TV"] = "must be 'true' or 'false'"
    }

    val features =
        MediaServerFeaturesConfig(
            music = musicEnabled ?: false,
            liveTv = liveTvEnabled ?: false,
        )
    val enabledMediaFeatures =
        buildSet {
            if (features.music) add(MiruFeature.MUSIC)
            if (features.liveTv) add(MiruFeature.LIVE_TV)
        }
    val effectiveSupportedTypes =
        supportedServerTypes ?: MediaServerProviderCatalog.enabledServerTypes(enabledMediaFeatures)

    val effectiveMaxServers = maxServers ?: MediaServersConfig.DEFAULT_MAX_SERVERS
    val declaredServers =
        parseDeclaredServers(
            env = env,
            isValidHttpUrl = isValidHttpUrl,
            supportedServerTypes = effectiveSupportedTypes,
            enabledMediaFeatures = enabledMediaFeatures,
            enforceFeatureFlags = supportedServerTypes == null,
            errors = errors,
        )
    if (declaredServers.size > effectiveMaxServers) {
        errors["MIRU_MAX_MEDIA_SERVERS"] =
            "declared ${declaredServers.size} MEDIA_SERVER_* server(s), which exceeds MIRU_MAX_MEDIA_SERVERS ($effectiveMaxServers)"
    }

    return MediaServersConfig(
        pollIntervalSeconds = pollSeconds ?: MediaServersConfig.DEFAULT_POLL_INTERVAL_SECONDS,
        requestTimeoutSeconds = requestTimeoutSeconds ?: MediaServersConfig.DEFAULT_REQUEST_TIMEOUT_SECONDS,
        websocketEnabled = wsEnabled ?: true,
        maxServers = effectiveMaxServers,
        plexTvBaseUrl = plexTvBaseUrl,
        servers = declaredServers,
        features = features,
    )
}

private fun rejectRemovedV1ServerEnvVars(
    env: Map<String, String>,
    errors: MutableMap<String, String>,
) {
    // Scan env.entries directly rather than env[key] so RecordingEnvMap tests only track active config keys.
    for ((key, rawValue) in env.entries) {
        if (rawValue.isBlank()) continue
        val message = REMOVED_V1_SERVER_ENV_VARS[key] ?: continue
        errors[key] = message
    }
}

private fun parseDeclaredServers(
    env: Map<String, String>,
    isValidHttpUrl: (String) -> Boolean,
    supportedServerTypes: Set<String>,
    enabledMediaFeatures: Set<MiruFeature>,
    enforceFeatureFlags: Boolean,
    errors: MutableMap<String, String>,
): List<DeclaredMediaServerConfig> {
    val fieldsByKey = linkedMapOf<String, MutableMap<DeclaredServerField, String>>()
    val validSuffixesText = DeclaredServerField.entries.joinToString(", ") { it.suffix }

    for ((envName, rawValue) in env.entries.sortedBy { it.key }) {
        if (!envName.startsWith(MEDIA_SERVER_ENV_PREFIX) || rawValue.isBlank()) continue
        val remainder = envName.removePrefix(MEDIA_SERVER_ENV_PREFIX)
        val matchedField = FIELDS_LONGEST_FIRST.firstOrNull { remainder.endsWith(it.suffix) }
        if (matchedField == null) {
            errors[envName] = "unknown MEDIA_SERVER_* property; valid suffixes are: $validSuffixesText"
            continue
        }
        val serverKey = remainder.removeSuffix(matchedField.suffix)
        if (!VALID_SERVER_KEY_REGEX.matches(serverKey)) {
            errors[envName] =
                "invalid server key '$serverKey'; use uppercase letters, digits, and single underscores (e.g. MEDIA_SERVER_HOME_URL)"
            continue
        }
        fieldsByKey.getOrPut(serverKey) { linkedMapOf() }[matchedField] = rawValue
    }

    val seenSlugs = linkedMapOf<String, String>()
    val seenTypeUrls = linkedMapOf<Pair<String, String>, String>()
    val parsedServers = mutableListOf<DeclaredMediaServerConfig>()

    val normalizedSupportedTypes = supportedServerTypes.mapTo(linkedSetOf()) { it.trim().lowercase(Locale.ROOT) }
    for ((serverKey, fields) in fieldsByKey) {
        val parsed =
            parseSingleDeclaredServer(
                serverKey = serverKey,
                fields = fields,
                isValidHttpUrl = isValidHttpUrl,
                supportedServerTypes = normalizedSupportedTypes,
                enabledMediaFeatures = enabledMediaFeatures,
                enforceFeatureFlags = enforceFeatureFlags,
                seenSlugs = seenSlugs,
                seenTypeUrls = seenTypeUrls,
                errors = errors,
            )
        if (parsed != null) {
            parsedServers += parsed
        }
    }

    return parsedServers
}

@Suppress("CyclomaticComplexMethod")
private fun parseSingleDeclaredServer(
    serverKey: String,
    fields: Map<DeclaredServerField, String>,
    isValidHttpUrl: (String) -> Boolean,
    supportedServerTypes: Set<String>,
    enabledMediaFeatures: Set<MiruFeature>,
    enforceFeatureFlags: Boolean,
    seenSlugs: MutableMap<String, String>,
    seenTypeUrls: MutableMap<Pair<String, String>, String>,
    errors: MutableMap<String, String>,
): DeclaredMediaServerConfig? {
    fun varName(field: DeclaredServerField): String = "$MEDIA_SERVER_ENV_PREFIX$serverKey${field.suffix}"

    var valid = true
    val rawType = fields[DeclaredServerField.TYPE]?.trim()?.lowercase(Locale.ROOT).orEmpty()
    if (rawType !in supportedServerTypes) {
        val requiredFeature =
            if (enforceFeatureFlags) MediaServerProviderCatalog.requiredFeatureFor(rawType) else null
        if (requiredFeature != null && requiredFeature !in enabledMediaFeatures) {
            val envFlag = requiredFeature.envVar ?: requiredFeature.name
            errors[varName(DeclaredServerField.TYPE)] =
                "server type '$rawType' requires ${requiredFeature.displayName} to be enabled (set $envFlag=true)"
        } else {
            errors[varName(DeclaredServerField.TYPE)] =
                "is required and must be one of: ${supportedServerTypes.joinToString(", ")}"
        }
        valid = false
    }

    val rawUrl = fields[DeclaredServerField.URL]?.trim()?.trimEnd('/').orEmpty()
    if (rawUrl.isEmpty() || !isValidHttpUrl(rawUrl)) {
        errors[varName(DeclaredServerField.URL)] = "is required and must be a valid http:// or https:// URL"
        valid = false
    }

    val credentials = parseDeclaredCredentials(serverKey, rawType, fields, errors)
    if (credentials == null) {
        valid = false
    }

    val name = parseDeclaredName(varName(DeclaredServerField.NAME), fields[DeclaredServerField.NAME], errors)
    val slug = parseDeclaredSlug(varName(DeclaredServerField.SLUG), serverKey, fields[DeclaredServerField.SLUG], seenSlugs, errors)
    val externalUrl = parseDeclaredExternalUrl(varName(DeclaredServerField.EXTERNAL_URL), fields[DeclaredServerField.EXTERNAL_URL], errors)
    val pollIntervalSeconds =
        parseDeclaredPollInterval(
            varName(DeclaredServerField.POLL_INTERVAL_SECONDS),
            fields[DeclaredServerField.POLL_INTERVAL_SECONDS],
            errors,
        )
    val requestTimeoutSeconds =
        parseDeclaredRequestTimeout(
            varName(DeclaredServerField.REQUEST_TIMEOUT_SECONDS),
            fields[DeclaredServerField.REQUEST_TIMEOUT_SECONDS],
            errors,
        )
    val websocketEnabled =
        parseDeclaredWebsocketEnabled(
            varName(DeclaredServerField.WEBSOCKET_ENABLED),
            fields[DeclaredServerField.WEBSOCKET_ENABLED],
            errors,
        )
    val allowSelfLinking =
        parseDeclaredAllowSelfLinking(
            envName = varName(DeclaredServerField.ALLOW_SELF_LINKING),
            serverType = rawType,
            raw = fields[DeclaredServerField.ALLOW_SELF_LINKING],
            errors = errors,
        )
    val clientIdentifier = fields[DeclaredServerField.CLIENT_IDENTIFIER]?.trim()?.takeIf { it.isNotEmpty() }

    if (valid) {
        val typeUrlKey = rawType to rawUrl.lowercase(Locale.ROOT)
        val previousKey = seenTypeUrls.putIfAbsent(typeUrlKey, serverKey)
        if (previousKey != null) {
            errors[varName(DeclaredServerField.URL)] =
                "duplicate $rawType server URL (already declared by MEDIA_SERVER_${previousKey}_URL)"
            valid = false
        }
    }

    return if (valid && credentials != null) {
        DeclaredMediaServerConfig(
            key = serverKey,
            serverType = rawType,
            baseUrl = rawUrl,
            credentials = credentials,
            name = name,
            slug = slug,
            externalUrl = externalUrl,
            pollIntervalSeconds = pollIntervalSeconds,
            requestTimeoutSeconds = requestTimeoutSeconds,
            websocketEnabled = websocketEnabled,
            clientIdentifier = clientIdentifier,
            allowSelfLinking = allowSelfLinking,
        )
    } else {
        null
    }
}

@Suppress("CyclomaticComplexMethod")
private fun parseDeclaredCredentials(
    serverKey: String,
    serverType: String,
    fields: Map<DeclaredServerField, String>,
    errors: MutableMap<String, String>,
): ServerCredentials? {
    fun varName(field: DeclaredServerField): String = "$MEDIA_SERVER_ENV_PREFIX$serverKey${field.suffix}"

    val rawToken = fields[DeclaredServerField.TOKEN]
    val rawUsername = fields[DeclaredServerField.USERNAME]
    val rawPassword = fields[DeclaredServerField.PASSWORD]

    val hasToken = rawToken != null
    val hasUsernameOrPassword = rawUsername != null || rawPassword != null
    val supportedAuthMethods =
        if (serverType.isNotEmpty()) {
            MediaServerProviderCatalog.supportedAuthMethodsFor(serverType)
        } else {
            setOf(ServerAuthMethod.TOKEN)
        }

    if (hasToken && hasUsernameOrPassword) {
        errors[varName(DeclaredServerField.TOKEN)] =
            "cannot be combined with ${varName(DeclaredServerField.USERNAME)} or ${varName(DeclaredServerField.PASSWORD)}"
        return null
    }

    if (hasUsernameOrPassword) {
        if (ServerAuthMethod.USERNAME_PASSWORD !in supportedAuthMethods) {
            val targetVar =
                if (rawUsername != null) varName(DeclaredServerField.USERNAME) else varName(DeclaredServerField.PASSWORD)
            errors[targetVar] =
                "username/password authentication is not supported for server type '$serverType'; use ${varName(DeclaredServerField.TOKEN)}"
            return null
        }
        var valid = true
        val trimmedUsername = rawUsername.orEmpty().trim()
        if (trimmedUsername.isEmpty() || trimmedUsername.length > MAX_USERNAME_LENGTH || hasControlChars(rawUsername.orEmpty())) {
            errors[varName(DeclaredServerField.USERNAME)] =
                "is required and must be 1..$MAX_USERNAME_LENGTH characters without control characters"
            valid = false
        }
        val passwordValue = rawPassword.orEmpty()
        if (passwordValue.isEmpty() || passwordValue.length > MAX_TOKEN_LENGTH || hasControlChars(passwordValue)) {
            errors[varName(DeclaredServerField.PASSWORD)] =
                "is required and must be 1..$MAX_TOKEN_LENGTH characters without control characters"
            valid = false
        }
        return if (valid) ServerCredentials.UsernamePassword(username = trimmedUsername, password = passwordValue) else null
    }

    if (hasToken && ServerAuthMethod.TOKEN !in supportedAuthMethods) {
        errors[varName(DeclaredServerField.TOKEN)] =
            "token authentication is not supported for server type '$serverType'; " +
            "use ${varName(DeclaredServerField.USERNAME)} and ${varName(DeclaredServerField.PASSWORD)}"
        return null
    }

    val tokenText = rawToken.orEmpty()
    val trimmedToken = tokenText.trim()
    val invalidToken = trimmedToken.isEmpty() || trimmedToken.length > MAX_TOKEN_LENGTH || hasControlChars(tokenText)
    if (invalidToken) {
        errors[varName(DeclaredServerField.TOKEN)] =
            if (ServerAuthMethod.USERNAME_PASSWORD in supportedAuthMethods && !hasToken) {
                "is required (or provide ${varName(DeclaredServerField.USERNAME)} and ${varName(DeclaredServerField.PASSWORD)})"
            } else {
                "is required and must be 1..$MAX_TOKEN_LENGTH characters without control characters"
            }
        return null
    }
    return ServerCredentials.Token(trimmedToken)
}

private fun parseDeclaredName(
    envName: String,
    raw: String?,
    errors: MutableMap<String, String>,
): String? {
    if (raw == null) return null
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    if (trimmed.length > MAX_NAME_LENGTH || hasControlChars(raw)) {
        errors[envName] = "must be at most $MAX_NAME_LENGTH characters without control characters"
        return null
    }
    return trimmed
}

private fun parseDeclaredSlug(
    envName: String,
    serverKey: String,
    raw: String?,
    seenSlugs: MutableMap<String, String>,
    errors: MutableMap<String, String>,
): String? {
    if (raw == null) return null
    return MediaServerSlug.validate(raw).fold(
        ifLeft = { err ->
            errors[envName] = err.fieldErrors["slug"] ?: err.message
            null
        },
        ifRight = { normalized ->
            val previous = seenSlugs.putIfAbsent(normalized, serverKey)
            if (previous != null) {
                errors[envName] = "duplicate slug '$normalized' (already declared by MEDIA_SERVER_${previous}_SLUG)"
                null
            } else {
                normalized
            }
        },
    )
}

private fun parseDeclaredExternalUrl(
    envName: String,
    raw: String?,
    errors: MutableMap<String, String>,
): String? {
    if (raw == null) return null
    return MediaServerExternalUrl.validate(raw).fold(
        ifLeft = { err ->
            errors[envName] = err.fieldErrors["externalUrl"] ?: err.message
            null
        },
        ifRight = { it },
    )
}

private fun parseDeclaredPollInterval(
    envName: String,
    raw: String?,
    errors: MutableMap<String, String>,
): Int? {
    if (raw == null) return null
    val parsed = raw.trim().toIntOrNull()
    if (parsed == null || parsed < MIN_POLL_INTERVAL_SECONDS) {
        errors[envName] = "must be an integer >= $MIN_POLL_INTERVAL_SECONDS"
        return null
    }
    return parsed
}

private fun parseDeclaredRequestTimeout(
    envName: String,
    raw: String?,
    errors: MutableMap<String, String>,
): Int? {
    if (raw == null) return null
    val parsed = raw.trim().toIntOrNull()
    if (parsed == null ||
        parsed !in MediaServersConfig.MIN_REQUEST_TIMEOUT_SECONDS..MediaServersConfig.MAX_REQUEST_TIMEOUT_SECONDS
    ) {
        errors[envName] =
            "must be an integer between ${MediaServersConfig.MIN_REQUEST_TIMEOUT_SECONDS} and " +
            "${MediaServersConfig.MAX_REQUEST_TIMEOUT_SECONDS}"
        return null
    }
    return parsed
}

private fun parseDeclaredWebsocketEnabled(
    envName: String,
    raw: String?,
    errors: MutableMap<String, String>,
): Boolean? {
    if (raw == null) return null
    val parsed = raw.trim().toBooleanStrictOrNull()
    if (parsed == null) {
        errors[envName] = "must be 'true' or 'false'"
        return null
    }
    return parsed
}

private fun parseDeclaredAllowSelfLinking(
    envName: String,
    serverType: String,
    raw: String?,
    errors: MutableMap<String, String>,
): Boolean {
    if (raw == null) return false
    val parsed = raw.trim().toBooleanStrictOrNull()
    if (parsed == null) {
        errors[envName] = "must be 'true' or 'false'"
        return false
    }
    if (parsed && serverType.isNotEmpty() && !MediaServerProviderCatalog.supportsSelfLinking(serverType)) {
        errors[envName] = "self-service account linking is not supported for server type '$serverType'"
        return false
    }
    return parsed
}

private fun hasControlChars(value: String): Boolean =
    value.any { ch -> ch.code < ASCII_SPACE || ch.code == ASCII_DEL }

/**
 * Loads media-server feature flags (`ENABLE_MUSIC`, `ENABLE_LIVE_TV`) from [env] and optional
 * [hocon] fallback without requiring full HTTP/auth startup configuration (used by CLI importers).
 */
fun loadEnabledMediaFeatures(
    env: Map<String, String> = System.getenv(),
    hocon: ConfigSource? = null,
): Either<MiruError.ValidationError, Set<MiruFeature>> =
    either {
        val errors = linkedMapOf<String, String>()
        val musicRaw =
            env["ENABLE_MUSIC"]?.takeIf { it.isNotBlank() }?.trim()
                ?: hocon?.stringOrNull("miru.mediaServers.features.music.enabled")?.trim()?.takeIf { it.isNotBlank() }
                ?: "false"
        val musicEnabled = musicRaw.toBooleanStrictOrNull()
        if (musicEnabled == null) {
            errors["ENABLE_MUSIC"] = "must be 'true' or 'false'"
        }

        val liveTvRaw =
            env["ENABLE_LIVE_TV"]?.takeIf { it.isNotBlank() }?.trim()
                ?: hocon?.stringOrNull("miru.mediaServers.features.liveTv.enabled")?.trim()?.takeIf { it.isNotBlank() }
                ?: "false"
        val liveTvEnabled = liveTvRaw.toBooleanStrictOrNull()
        if (liveTvEnabled == null) {
            errors["ENABLE_LIVE_TV"] = "must be 'true' or 'false'"
        }

        ensure(errors.isEmpty()) {
            MiruError.ValidationError(
                message = "Invalid application configuration (${errors.size} error(s))",
                fieldErrors = errors.toMap(),
            )
        }
        buildSet {
            if (musicEnabled == true) add(MiruFeature.MUSIC)
            if (liveTvEnabled == true) add(MiruFeature.LIVE_TV)
        }
    }
