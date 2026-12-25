package app.hononeko.miru.domain

import arrow.core.Either
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

private const val DEFAULT_MAX_ERROR_LENGTH = 500
private const val DEFAULT_ERROR_FALLBACK = "Unknown error"
private const val ASCII_SPACE = 0x20
private const val ASCII_DEL = 0x7F

/** Pure URL redaction helper stripping credentials, query strings, and fragments for safe logging/toString. */
object UrlRedactor {
    private val USERINFO_AUTHORITY_REGEX =
        Regex("""((?:https?|wss?)://)([^/\s?#]*:[^/\s?]*|[^/\s?#]+)@""", RegexOption.IGNORE_CASE)
    private val HTTP_URL_IN_TEXT_REGEX = Regex("""https?://[^\s"'<>]+""")
    private val WHITESPACE_CONTROL_REGEX = Regex("""[\r\n\t]+""")

    /**
     * Matches secret query/log parameters (`X-Plex-Token`, `X-Emby-Token`, `X-MediaBrowser-Token`,
     * `X-Api-Key`, `apiKey`, `api_key`, `jwt`, `token`, `access_token`, `password`, `auth`, `t`,
     * `s`, `p`) at parameter boundaries (`?`, `&`, `;`, whitespace, or start of string) so
     * non-secret parameters and prose words are preserved.
     */
    private val SENSITIVE_QUERY_PARAM_REGEX =
        Regex(
            """(^|[?&;\s])((?i:x-plex-token|x-emby-token|x-mediabrowser-token|x-api-key|""" +
                """apiKey|api_key|access_token|password|token|jwt|auth|t|s|p))=([^&\s;#"<>']+)""",
        )

    fun redactUrl(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return ""
        val scrubbed = trimmed.replace(USERINFO_AUTHORITY_REGEX, "$1***@")
        return Either
            .catch {
                val uri = URI(scrubbed)
                val scheme = uri.scheme
                val host = uri.host
                if (scheme.isNullOrBlank() || host.isNullOrBlank()) {
                    redactFallbackUrl(scrubbed)
                } else {
                    buildString {
                        append(scheme).append("://")
                        if (!uri.rawUserInfo.isNullOrEmpty()) {
                            append("***@")
                        }
                        append(host)
                        if (uri.port != -1) {
                            append(':').append(uri.port)
                        }
                        append(uri.rawPath.orEmpty())
                        if (!uri.rawQuery.isNullOrEmpty()) {
                            append("?***")
                        }
                    }
                }
            }.fold(
                ifLeft = { redactFallbackUrl(scrubbed) },
                ifRight = { it },
            )
    }

    /**
     * Scrubs sensitive query-parameter values (`apiKey`, `t`, `s`, `p`, `jwt`) and URL userinfo
     * (`user:pass@`) from a URL or free-form error string while keeping non-secret query params
     * readable for diagnostics.
     */
    fun redactQuerySecrets(raw: String): String {
        if (raw.isEmpty()) return raw
        val withoutUserInfo = raw.replace(USERINFO_AUTHORITY_REGEX, "$1***@")
        return withoutUserInfo.replace(SENSITIVE_QUERY_PARAM_REGEX, "$1$2=***")
    }

    /**
     * Redacts URL userinfo, sensitive query-parameter secrets (`apiKey`, `t`, `s`, `p`, `jwt`),
     * and any explicit [extraSecrets] literals from free-form error messages or log strings.
     */
    fun sanitizeErrorText(
        raw: String,
        extraSecrets: Collection<String> = emptyList(),
    ): String {
        if (raw.isEmpty()) return raw
        var sanitized = redactQuerySecrets(raw)
        for (secret in extraSecrets) {
            if (secret.isNotEmpty()) {
                sanitized = sanitized.replace(secret, "***")
                val formEncoded = URLEncoder.encode(secret, StandardCharsets.UTF_8)
                if (formEncoded.isNotEmpty() && formEncoded != secret) {
                    sanitized = sanitized.replace(formEncoded, "***")
                    val percentEncoded = formEncoded.replace("+", "%20")
                    if (percentEncoded != formEncoded) {
                        sanitized = sanitized.replace(percentEncoded, "***")
                    }
                }
            }
        }
        return sanitized
    }

    /**
     * Sanitizes a free-form error message for persistence or UI/log exposure by redacting explicit
     * [secretsToRedact], scrubbing embedded HTTP(S) URLs, stripping control characters, collapsing
     * whitespace, and bounding output length. Returns [fallback] when [raw] is null/blank and
     * [sanitizedEmptyFallback] when stripping leaves an empty string.
     */
    fun sanitizeErrorMessage(
        raw: String?,
        fallback: String = DEFAULT_ERROR_FALLBACK,
        secretsToRedact: Collection<String> = emptyList(),
        sanitizedEmptyFallback: String = fallback,
        maxLength: Int = DEFAULT_MAX_ERROR_LENGTH,
    ): String {
        var cleaned = raw.orEmpty().trim()
        if (cleaned.isEmpty()) return fallback
        for (secret in secretsToRedact) {
            if (secret.isNotBlank()) {
                cleaned = cleaned.replace(secret, "***")
            }
        }
        cleaned = cleaned.replace(HTTP_URL_IN_TEXT_REGEX) { match -> redactUrl(match.value) }
        cleaned = cleaned.replace(WHITESPACE_CONTROL_REGEX, " ")
        cleaned = cleaned.filterNot { it.code < ASCII_SPACE || it.code == ASCII_DEL }.trim()
        if (cleaned.isEmpty()) return sanitizedEmptyFallback
        return if (cleaned.length <= maxLength) cleaned else cleaned.take(maxLength - 1) + "…"
    }

    private fun redactFallbackUrl(raw: String): String {
        val scrubbedAuthority = raw.replace(USERINFO_AUTHORITY_REGEX, "$1***@")
        val noFragment = scrubbedAuthority.substringBefore('#')
        val queryIdx = noFragment.indexOf('?')
        val beforeQuery = if (queryIdx >= 0) noFragment.substring(0, queryIdx) else noFragment
        return if (queryIdx >= 0) "$beforeQuery?***" else beforeQuery
    }
}
