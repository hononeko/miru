package app.hononeko.miru.adapter

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.MediaServerRecord
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

/**
 * Validation, normalization, and media item deep-link construction for browser-reachable
 * [MediaServerRecord.externalUrl] values.
 */
object MediaServerExternalUrl {
    const val MAX_LENGTH = 2_048
    private const val FIELD_NAME = "externalUrl"

    fun validate(raw: String?): Either<MiruError.ValidationError, String?> =
        either {
            if (raw == null) return@either null
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return@either null

            ensure(trimmed.length <= MAX_LENGTH) {
                validationError("must be at most $MAX_LENGTH characters")
            }
            ensure(trimmed.none { it.isWhitespace() || Character.isSpaceChar(it) || it.isISOControl() }) {
                validationError("must not contain whitespace or control characters")
            }
            ensure('?' !in trimmed && '#' !in trimmed) {
                validationError("must not contain a query string or fragment")
            }

            val normalized = trimmed.trimEnd('/')
            val uri =
                Either.catch { URI(normalized) }.getOrNull()
                    ?: raise(validationError("must be a valid http:// or https:// URL"))

            val scheme = uri.scheme?.lowercase()
            ensure(!uri.isOpaque && (scheme == "http" || scheme == "https")) {
                validationError("must use http:// or https://")
            }
            ensure(!uri.host.isNullOrBlank()) {
                validationError("must include a valid host")
            }
            ensure(uri.rawUserInfo == null && uri.userInfo == null && uri.rawAuthority?.contains('@') != true) {
                validationError("must not contain embedded credentials")
            }
            ensure(uri.rawQuery == null && uri.rawFragment == null) {
                validationError("must not contain a query string or fragment")
            }

            normalized
        }

    fun buildMediaItemUrl(
        server: MediaServerRecord?,
        ratingKey: String,
        provider: MediaServerProvider?,
    ): String? {
        if (server == null || provider == null || !provider.capabilities.supportsDeepLinks) return null
        val normalizedExternalUrl = validate(server.externalUrl).getOrNull() ?: return null
        val trimmedRatingKey = ratingKey.trim()
        if (trimmedRatingKey.isEmpty()) return null

        return provider.buildMediaItemUrl(
            externalUrl = normalizedExternalUrl,
            machineId = server.machineId,
            ratingKey = trimmedRatingKey,
        )
    }

    fun encodeComponent(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")

    private fun validationError(reason: String): MiruError.ValidationError =
        MiruError.ValidationError(
            message = "Invalid external URL: $reason",
            fieldErrors = mapOf(FIELD_NAME to reason),
        )
}
