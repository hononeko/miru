package app.hononeko.miru.persistence.model

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import java.util.Locale

/**
 * Validation, normalization, and deterministic collision-free generation for persistent,
 * URL-safe `media_servers.slug` identifiers.
 */
object MediaServerSlug {
    const val MAX_LENGTH = 63
    const val FIELD_NAME = "slug"
    private const val FALLBACK_BASE = "server"
    private const val RESERVED_SUFFIX = "-server"

    val RESERVED_SLUGS: Set<String> =
        setOf(
            "api",
            "healthz",
            "readyz",
            "tautulli",
            "admin",
            "all",
            "default",
            "info",
        )

    private val CANONICAL_REGEX = Regex("^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$")
    private val NON_SLUG_CHARS = Regex("[^a-z0-9]+")

    /**
     * Validates and canonicalizes a user-supplied media server slug.
     *
     * Leading/trailing whitespace is trimmed and ASCII letters are lowercased before enforcing the
     * canonical format (`^[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?$`) and rejecting reserved route segments.
     */
    fun validate(raw: String?): Either<MiruError.ValidationError, String> =
        either {
            if (raw == null) {
                raise(validationError("must not be empty"))
            }
            ensure(raw.none { it.isISOControl() }) {
                validationError("must not contain control characters")
            }
            val normalized = raw.trim().lowercase(Locale.ROOT)
            ensure(normalized.isNotEmpty()) {
                validationError("must not be empty")
            }
            ensure(normalized.length <= MAX_LENGTH) {
                validationError("must be at most $MAX_LENGTH characters")
            }
            ensure(CANONICAL_REGEX.matches(normalized)) {
                validationError("must contain only lowercase letters, digits, and internal hyphens")
            }
            ensure(normalized !in RESERVED_SLUGS) {
                validationError("'$normalized' is reserved and cannot be used")
            }
            normalized
        }

    /**
     * Derives a canonical, non-reserved base slug from a server's display [name], falling back to
     * [serverType] and finally `"server"` when normalization produces an empty string.
     */
    fun baseSlug(
        name: String?,
        serverType: String? = null,
    ): String {
        val rawBase =
            slugify(name).ifEmpty {
                slugify(serverType).ifEmpty { FALLBACK_BASE }
            }
        return if (rawBase in RESERVED_SLUGS) {
            "$rawBase$RESERVED_SUFFIX"
        } else {
            rawBase
        }
    }

    /**
     * Generates a unique canonical slug for a new server given [existingSlugs], appending `-2`, `-3`, ...
     * on collision while staying within [MAX_LENGTH] characters.
     */
    fun generateUnique(
        name: String?,
        serverType: String?,
        existingSlugs: Set<String>,
    ): String {
        val base = baseSlug(name, serverType)
        if (base !in existingSlugs) {
            return base
        }
        var suffix = 2
        while (true) {
            val suffixStr = "-$suffix"
            val maxBaseLen = (MAX_LENGTH - suffixStr.length).coerceAtLeast(1)
            val truncatedBase = base.take(maxBaseLen).trimEnd('-').ifEmpty { FALLBACK_BASE }
            val candidate = "$truncatedBase$suffixStr"
            if (candidate !in existingSlugs) {
                return candidate
            }
            suffix += 1
        }
    }

    private fun slugify(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return NON_SLUG_CHARS
            .replace(raw.lowercase(Locale.ROOT), "-")
            .trim('-')
            .take(MAX_LENGTH)
            .trimEnd('-')
    }

    private fun validationError(reason: String): MiruError.ValidationError =
        MiruError.ValidationError(
            message = "Invalid slug: $reason",
            fieldErrors = mapOf(FIELD_NAME to reason),
        )
}
