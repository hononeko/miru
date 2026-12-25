package app.hononeko.miru.domain

import arrow.core.Either
import java.time.Instant
import java.time.LocalDateTime
import java.time.OffsetDateTime
import java.time.ZoneOffset

/**
 * Shared ISO-8601 / RFC-3339 timestamp parser used across media server adapters and clients.
 *
 * Accepts UTC instants (`2025-01-02T03:04:05Z`), explicit timezone offsets
 * (`2025-01-02T03:04:05+02:00`), and optionally offset-less local date-times interpreted as UTC
 * (`2025-01-02T03:04:05`).
 */
object IsoTimestampParser {
    fun parseInstant(
        raw: String?,
        allowUtcLocalDateTime: Boolean = false,
    ): Instant? {
        val trimmed = raw?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        return Either.catch { Instant.parse(trimmed) }.getOrNull()
            ?: Either.catch { OffsetDateTime.parse(trimmed).toInstant() }.getOrNull()
            ?: if (allowUtcLocalDateTime) {
                Either.catch { LocalDateTime.parse(trimmed).toInstant(ZoneOffset.UTC) }.getOrNull()
            } else {
                null
            }
    }

    fun parseEpochSeconds(
        raw: String?,
        allowUtcLocalDateTime: Boolean = false,
    ): Long? = parseInstant(raw, allowUtcLocalDateTime)?.epochSecond

    fun parseEpochMillis(
        raw: String?,
        allowUtcLocalDateTime: Boolean = false,
    ): Long? = parseInstant(raw, allowUtcLocalDateTime)?.toEpochMilli()

    fun parsePositiveEpochMillis(
        raw: String?,
        allowUtcLocalDateTime: Boolean = false,
    ): Long? = parseEpochMillis(raw, allowUtcLocalDateTime)?.takeIf { it > 0L }
}
