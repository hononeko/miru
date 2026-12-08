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
                runCatching { URI(normalized) }.getOrNull()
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
    ): String? {
        val normalizedExternalUrl = validate(server?.externalUrl).getOrNull() ?: return null
        val trimmedRatingKey = ratingKey.trim()
        if (trimmedRatingKey.isEmpty()) return null

        return when (server?.serverType?.lowercase()) {
            "jellyfin" -> buildJellyfinItemUrl(normalizedExternalUrl, server.machineId, trimmedRatingKey)
            "plex" -> buildPlexItemUrl(normalizedExternalUrl, server.machineId, trimmedRatingKey)
            "silo" -> buildSiloItemUrl(normalizedExternalUrl, trimmedRatingKey)
            else -> null
        }
    }

    private fun buildSiloItemUrl(
        externalUrl: String,
        ratingKey: String,
    ): String = "$externalUrl/item/${encodeComponent(ratingKey)}"

    private fun buildJellyfinItemUrl(
        externalUrl: String,
        machineId: String,
        ratingKey: String,
    ): String {
        val base = "$externalUrl/web/#/details?id=${encodeComponent(ratingKey)}"
        val trimmedMachineId = machineId.trim()
        return if (trimmedMachineId.isNotEmpty()) {
            "$base&serverId=${encodeComponent(trimmedMachineId)}"
        } else {
            base
        }
    }

    private fun buildPlexItemUrl(
        externalUrl: String,
        machineId: String,
        ratingKey: String,
    ): String? {
        val trimmedMachineId = machineId.trim()
        if (trimmedMachineId.isEmpty()) return null
        val host = runCatching { URI(externalUrl).host }.getOrNull()
        val encodedMachineId = encodeComponent(trimmedMachineId)
        val encodedRatingKey = encodeComponent(ratingKey)
        val detailsSuffix = "server/$encodedMachineId/details?key=%2Flibrary%2Fmetadata%2F$encodedRatingKey"
        return if (host.equals("app.plex.tv", ignoreCase = true)) {
            "https://app.plex.tv/desktop/#!/$detailsSuffix"
        } else {
            "$externalUrl/web/index.html#!/$detailsSuffix"
        }
    }

    private fun encodeComponent(value: String): String =
        URLEncoder.encode(value, StandardCharsets.UTF_8).replace("+", "%20")

    private fun validationError(reason: String): MiruError.ValidationError =
        MiruError.ValidationError(
            message = "Invalid external URL: $reason",
            fieldErrors = mapOf(FIELD_NAME to reason),
        )
}
