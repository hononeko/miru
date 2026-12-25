package app.hononeko.miru.config

import arrow.core.Either
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets

private val ALLOWED_SQLITE_URI_PARAMS = setOf("mode", "cache", "immutable")
private val DISALLOWED_POSTGRES_JDBC_PARAMS =
    setOf(
        "socketfactory",
        "socketfactoryarg",
        "sslfactory",
        "sslfactoryarg",
        "sslpasswordcallback",
        "authenticationpluginclassname",
        "loggerfile",
        "options",
    )

/**
 * Validated, normalized HTTP(S) origin (`scheme://host[:port]`) for CORS and CSRF origin matching.
 */
data class CorsOrigin(
    val scheme: String,
    val host: String,
    val port: Int?,
) {
    val defaultPort: Int
        get() = if (scheme == "https") DEFAULT_HTTPS_PORT else DEFAULT_HTTP_PORT

    val effectivePort: Int
        get() = port ?: defaultPort

    /** Canonical host[:port] omitting default ports (80/443), matching RFC 6454 / Ktor `allowHost`. */
    val canonicalHostPort: String
        get() = if (port == null || port == defaultPort) host else "$host:$port"

    /** Normalized origin string (`scheme://host` or `scheme://host:port` for non-default ports). */
    val normalized: String
        get() = "$scheme://$canonicalHostPort"

    fun matches(other: CorsOrigin): Boolean =
        scheme == other.scheme && host == other.host && effectivePort == other.effectivePort

    companion object {
        private const val DEFAULT_HTTP_PORT = 80
        private const val DEFAULT_HTTPS_PORT = 443
        private const val MAX_PORT = 65_535
        private val HOST_LABEL_CHAR_REGEX = Regex("^[a-z0-9.-]+$")

        /**
         * Strictly parses an origin string requiring an explicit `http://` or `https://` scheme
         * (case-insensitive) and a valid host (with optional numeric port `1..65535`).
         * Rejects wildcards (`*`), userinfo (`@`), paths/trailing slashes, queries, fragments,
         * whitespace, control characters, and backslashes.
         */
        fun parse(raw: String): CorsOrigin? {
            val trimmed = raw.trim()
            if (trimmed.isEmpty() || containsDisallowedOriginChar(trimmed)) return null

            val uri = Either.catch { URI(trimmed) }.getOrNull() ?: return null
            if (uri.isOpaque) return null

            val scheme = uri.scheme?.lowercase() ?: return null
            if (scheme != "http" && scheme != "https") return null
            if (hasDisallowedUriComponents(uri)) return null

            val rawAuthority = uri.rawAuthority ?: return null
            if ('@' in rawAuthority) return null

            val host = uri.host?.lowercase() ?: return null
            if (!isValidOriginHost(host)) return null

            val port = parseAuthorityPort(rawAuthority, host, uri.port) ?: return null
            return CorsOrigin(scheme = scheme, host = host, port = port.takeIf { it > 0 })
        }

        private fun hasDisallowedUriComponents(uri: URI): Boolean =
            uri.rawUserInfo != null ||
                !uri.rawPath.isNullOrEmpty() ||
                uri.rawQuery != null ||
                uri.rawFragment != null

        private fun containsDisallowedOriginChar(value: String): Boolean =
            value.any { ch -> ch.isWhitespace() || ch.code < 0x20 || ch.code == 0x7F || ch == '*' || ch == '\\' }

        private fun isValidOriginHost(host: String): Boolean {
            if (host.isBlank()) return false
            if (host.startsWith('[') && host.endsWith(']')) {
                val inner = host.substring(1, host.length - 1)
                return inner.isNotBlank() && '%' !in inner && ':' in inner
            }
            if (host.startsWith('.') || host.endsWith('.') || ".." in host) return false
            return HOST_LABEL_CHAR_REGEX.matches(host)
        }

        /** Returns `0` when no explicit port is present, `1..65535` when valid, or `null` when malformed. */
        private fun parseAuthorityPort(
            rawAuthority: String,
            normalizedHost: String,
            uriPort: Int,
        ): Int? {
            if (!rawAuthority.startsWith(normalizedHost, ignoreCase = true)) return null
            if (rawAuthority.length == normalizedHost.length) {
                return if (uriPort == -1) 0 else null
            }
            if (rawAuthority[normalizedHost.length] != ':') return null
            val portStr = rawAuthority.substring(normalizedHost.length + 1)
            if (portStr.isEmpty() || portStr.startsWith('0') || !portStr.all { it in '0'..'9' }) return null
            val parsedPort = portStr.toIntOrNull() ?: return null
            if (parsedPort !in 1..MAX_PORT || parsedPort != uriPort) return null
            return parsedPort
        }
    }
}

internal fun parseCorsAllowedOrigins(
    originsRaw: String,
    errors: MutableMap<String, String>,
): List<String> {
    if (originsRaw.isBlank()) return emptyList()
    val rawEntries = originsRaw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
    if (rawEntries.isEmpty()) {
        errors["MIRU_CORS_ALLOWED_ORIGINS"] =
            "must contain one or more explicit http:// or https:// origins without wildcards, paths, queries, or userinfo"
        return emptyList()
    }
    val normalized = mutableListOf<String>()
    val invalid = mutableListOf<String>()
    for (entry in rawEntries) {
        val parsed = CorsOrigin.parse(entry)
        if (parsed == null) {
            invalid += entry
        } else {
            normalized += parsed.normalized
        }
    }
    if (invalid.isNotEmpty()) {
        errors["MIRU_CORS_ALLOWED_ORIGINS"] =
            "contains invalid origin(s): ${invalid.joinToString(", ")} — each entry must be an explicit " +
            "http:// or https:// origin with a valid host (optional port) and no wildcards, userinfo, path, query, or fragment"
        return emptyList()
    }
    return normalized.distinct()
}

internal fun isValidHttpUrl(raw: String): Boolean =
    Either
        .catch {
            val uri = URI(raw)
            (uri.scheme == "http" || uri.scheme == "https") && !uri.host.isNullOrBlank()
        }.getOrNull() == true

internal fun containsControlChars(raw: String): Boolean = raw.any { it.code < 0x20 || it.code == 0x7F }

internal fun decodeQueryKey(rawKey: String): String =
    Either
        .catch { URLDecoder.decode(rawKey, StandardCharsets.UTF_8) }
        .fold(ifLeft = { rawKey }, ifRight = { it })
        .trim()
        .lowercase()

internal fun validateSqlitePath(path: String): String? {
    val trimmed = path.trim()
    if (trimmed.isEmpty()) {
        return "must not be blank when DB_ENGINE=sqlite"
    }
    if (containsControlChars(path)) {
        return "must not contain control characters"
    }
    val lower = trimmed.lowercase()
    if (lower.startsWith(":resource:")) {
        return "must not use sqlite-jdbc :resource: specifiers"
    }
    if (lower == ":memory:") {
        return null
    }
    if (lower.startsWith("file:")) {
        val queryIdx = trimmed.indexOf('?')
        if (queryIdx >= 0) {
            val query = trimmed.substring(queryIdx + 1).substringBefore('#')
            val unsupported =
                query
                    .split('&')
                    .filter { it.isNotEmpty() }
                    .map { decodeQueryKey(it.substringBefore('=')) }
                    .firstOrNull { it.isEmpty() || it !in ALLOWED_SQLITE_URI_PARAMS }
            if (unsupported != null) {
                return "contains unsupported SQLite URI query parameter '$unsupported'"
            }
        }
        return null
    }
    return if ('?' in trimmed || ';' in trimmed) {
        "must not contain '?' or ';' in a filesystem path"
    } else {
        null
    }
}

internal fun validatePostgresJdbcUrl(
    url: String,
    isReadUrl: Boolean,
): String? {
    if (url.isBlank() || !url.startsWith("jdbc:postgresql://")) {
        return if (isReadUrl) {
            "must be a valid jdbc:postgresql:// URL when set"
        } else {
            "must be a valid jdbc:postgresql:// URL when DB_ENGINE=postgres"
        }
    }
    if (containsControlChars(url)) {
        return "must not contain control characters"
    }
    val queryIdx = url.indexOf('?')
    if (queryIdx >= 0) {
        val query = url.substring(queryIdx + 1).substringBefore('#')
        val disallowed =
            query
                .split('&')
                .filter { it.isNotEmpty() }
                .map { decodeQueryKey(it.substringBefore('=')) }
                .firstOrNull { it in DISALLOWED_POSTGRES_JDBC_PARAMS }
        if (disallowed != null) {
            return "contains disallowed PostgreSQL JDBC parameter '$disallowed'"
        }
    }
    return null
}

internal fun parseBoundedInt(
    envKey: String,
    hoconPath: String,
    default: Int,
    min: Int,
    max: Int,
    get: (String, String, String?) -> String?,
    errors: MutableMap<String, String>,
): Int {
    val raw = get(envKey, hoconPath, null) ?: return default
    val parsed = raw.toIntOrNull()
    if (parsed == null || parsed !in min..max) {
        errors[envKey] = "must be an integer between $min and $max"
        return default
    }
    return parsed
}

internal fun parseOptionalBoundedInt(
    envKey: String,
    hoconPath: String,
    min: Int,
    max: Int,
    get: (String, String, String?) -> String?,
    errors: MutableMap<String, String>,
): Int? {
    val raw = get(envKey, hoconPath, null) ?: return null
    val parsed = raw.toIntOrNull()
    if (parsed == null || parsed !in min..max) {
        errors[envKey] = "must be an integer between $min and $max"
        return null
    }
    return parsed
}

internal fun parseBooleanFlag(
    envKey: String,
    hoconPath: String,
    default: Boolean,
    get: (String, String, String?) -> String?,
    errors: MutableMap<String, String>,
): Boolean {
    val raw = get(envKey, hoconPath, null) ?: return default
    return raw.toBooleanStrictOrNull().also { parsed ->
        if (parsed == null) {
            errors[envKey] = "must be 'true' or 'false'"
        }
    } ?: default
}

internal fun parseCsvSet(raw: String?): Set<String> =
    raw
        .orEmpty()
        .split(',')
        .map { it.trim() }
        .filter { it.isNotEmpty() }
        .toSet()
