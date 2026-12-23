package app.hononeko.miru.domain

/**
 * Canonical provider-agnostic validation for media item `ratingKey` identifiers across HTTP
 * routes, metadata lookups, and artwork proxying.
 *
 * Allows alphanumeric characters, underscores, hyphens, periods, and colons (used by prefixed
 * provider keys such as `artist:<id>`, `album:<id>`, `track:<id>`, or `movie:<id>`) while
 * forbidding path traversal (`..`), path separators, whitespace, and control characters.
 */
object MediaRatingKey {
    const val MAX_LENGTH = 256
    private val VALID_REGEX = Regex("^[A-Za-z0-9_.:-]{1,$MAX_LENGTH}$")

    fun isValid(raw: String): Boolean =
        raw.isNotEmpty() &&
            VALID_REGEX.matches(raw) &&
            ".." !in raw

    const val VALIDATION_HINT = "must be 1..$MAX_LENGTH characters matching [A-Za-z0-9_.:-] without '..'"
}
