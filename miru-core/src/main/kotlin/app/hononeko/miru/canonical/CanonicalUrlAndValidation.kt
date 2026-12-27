package app.hononeko.miru.canonical

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Pure URL normalization and percent-encoding helpers for canonical deep-links and upstream mirror
 * references. Enforces strict `http://` / `https://` allowlisting with zero embedded credentials or
 * control characters so untrusted upstream payloads can never inject `javascript:` or `data:` URLs.
 */
object CanonicalExternalUrl {
    const val MAX_URL_LENGTH = 2_048

    /** Validates a browser-reachable base URL (no query string or fragment, trailing `/` stripped). */
    fun normalizeBaseUrl(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf(String::isNotEmpty) ?: return null
        if (trimmed.length > MAX_URL_LENGTH) return null
        if (hasUnsafeChars(trimmed) || '?' in trimmed || '#' in trimmed) return null
        val normalized = trimmed.trimEnd('/')
        val uri = parseSafeHttpUri(normalized) ?: return null
        if (uri.rawQuery != null || uri.rawFragment != null) return null
        return normalized
    }

    /** Validates an upstream item deep-link URL (`http://` or `https://`; query strings allowed). */
    fun normalizeDeepLinkUrl(raw: String?): String? {
        val trimmed = raw?.trim()?.takeIf(String::isNotEmpty) ?: return null
        if (trimmed.length > MAX_URL_LENGTH) return null
        if (hasUnsafeChars(trimmed)) return null
        parseSafeHttpUri(trimmed) ?: return null
        return trimmed
    }

    /** Percent-encodes a single URL path or query component using UTF-8. */
    fun encodeComponent(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")

    private fun hasUnsafeChars(value: String): Boolean =
        value.any { it.isWhitespace() || Character.isSpaceChar(it) || it.isISOControl() }

    private fun parseSafeHttpUri(value: String): URI? {
        val uri = Either.catch { URI(value) }.getOrNull() ?: return null
        val scheme = uri.scheme?.lowercase()
        if (uri.isOpaque || (scheme != "http" && scheme != "https")) return null
        if (uri.host.isNullOrBlank()) return null
        if (uri.rawUserInfo != null || uri.userInfo != null || uri.rawAuthority?.contains('@') == true) {
            return null
        }
        return uri
    }
}

/**
 * Shared pre-request input validation rules for canonical request and issue providers so invalid
 * IDs, cursors, page sizes, or reason/note fields fail fast with [MiruError.ValidationError] before
 * issuing any upstream HTTP call.
 */
object CanonicalInputValidation {
    const val MAX_EXTERNAL_ID_LENGTH = 128
    const val MAX_CURSOR_LENGTH = 4_096
    const val MAX_REASON_LENGTH = 2_000

    fun validateExternalId(
        rawId: String,
        fieldName: String,
    ): Either<MiruError.ValidationError, String> =
        either {
            val trimmed = rawId.trim()
            ensure(
                trimmed.isNotEmpty() &&
                    trimmed.length <= MAX_EXTERNAL_ID_LENGTH &&
                    !hasControlChars(rawId) &&
                    '/' !in trimmed &&
                    '\\' !in trimmed &&
                    ".." !in trimmed &&
                    '?' !in trimmed &&
                    '#' !in trimmed,
            ) {
                MiruError.ValidationError(
                    message = "Invalid $fieldName",
                    fieldErrors = mapOf(fieldName to "must be a non-empty identifier without path separators or control characters"),
                )
            }
            trimmed
        }

    fun validatePageSize(
        pageSize: Int,
        maxPageSize: Int,
    ): Either<MiruError.ValidationError, Int> =
        either {
            ensure(pageSize > 0) {
                MiruError.ValidationError(
                    message = "Invalid pageSize",
                    fieldErrors = mapOf("pageSize" to "must be a positive integer"),
                )
            }
            pageSize.coerceAtMost(maxPageSize)
        }

    fun validateOpaqueCursor(cursor: String?): Either<MiruError.ValidationError, String?> =
        either {
            if (cursor == null) return@either null
            val trimmed = cursor.trim()
            ensure(
                trimmed.isNotEmpty() &&
                    trimmed.length <= MAX_CURSOR_LENGTH &&
                    !hasControlChars(cursor) &&
                    trimmed.none { it.isWhitespace() || Character.isSpaceChar(it) },
            ) {
                MiruError.ValidationError(
                    message = "Invalid pagination cursor",
                    fieldErrors = mapOf("cursor" to "must be a non-empty cursor without whitespace or control characters"),
                )
            }
            trimmed
        }

    fun validateOptionalText(
        rawText: String?,
        fieldName: String,
        maxLength: Int = MAX_REASON_LENGTH,
    ): Either<MiruError.ValidationError, String?> =
        either {
            if (rawText == null) return@either null
            val trimmed = rawText.trim()
            if (trimmed.isEmpty()) return@either null
            ensure(trimmed.length <= maxLength) {
                MiruError.ValidationError(
                    message = "Invalid $fieldName",
                    fieldErrors = mapOf(fieldName to "must be at most $maxLength characters"),
                )
            }
            ensure(trimmed.none { ch -> ch.isISOControl() && ch != '\n' && ch != '\r' && ch != '\t' }) {
                MiruError.ValidationError(
                    message = "Invalid $fieldName",
                    fieldErrors = mapOf(fieldName to "must not contain control characters"),
                )
            }
            trimmed
        }

    private fun hasControlChars(value: String): Boolean = value.any { it.isISOControl() }
}
