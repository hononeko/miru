package app.hononeko.miru.http

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import io.ktor.http.Parameters

/**
 * Shared typed query-parameter and boolean/integer parsing helpers for `:miru-api` route modules.
 */
internal fun parseBooleanValue(
    name: String,
    raw: String,
    message: String = "Invalid query parameter '$name'",
    fieldError: String = "must be 'true' or 'false'",
): Either<MiruError.ValidationError, Boolean> =
    when (raw.trim().lowercase()) {
        "true" -> Either.Right(true)
        "false" -> Either.Right(false)
        else ->
            Either.Left(
                MiruError.ValidationError(
                    message = message,
                    fieldErrors = mapOf(name to fieldError),
                ),
            )
    }

internal fun parseOptionalBooleanParam(
    params: Parameters,
    name: String,
    message: String = "Invalid query parameter '$name'",
    fieldError: String = "must be 'true' or 'false'",
): Either<MiruError.ValidationError, Boolean?> {
    val raw = params[name]?.trim()?.takeIf { it.isNotEmpty() } ?: return Either.Right(null)
    return parseBooleanValue(name = name, raw = raw, message = message, fieldError = fieldError)
}

internal fun parseBooleanQueryParam(
    params: Parameters,
    name: String,
    defaultValue: Boolean,
    message: String = "Invalid query parameter '$name'",
    fieldError: String = "must be 'true' or 'false'",
): Either<MiruError.ValidationError, Boolean> =
    parseOptionalBooleanParam(params = params, name = name, message = message, fieldError = fieldError)
        .map { it ?: defaultValue }

internal fun parseIntQueryParam(
    params: Parameters,
    name: String,
    defaultValue: Int,
    message: String = "Invalid query parameter '$name'",
    fieldError: String = "must be a valid integer",
): Either<MiruError.ValidationError, Int> =
    either {
        val raw = params[name]?.trim()?.takeIf { it.isNotEmpty() } ?: return@either defaultValue
        raw.toIntOrNull()
            ?: raise(
                MiruError.ValidationError(
                    message = message,
                    fieldErrors = mapOf(name to fieldError),
                ),
            )
    }

internal fun parseOptionalLongParam(
    params: Parameters,
    name: String,
    message: String = "Invalid query parameter '$name'",
    fieldError: String = "must be a valid 64-bit integer",
): Either<MiruError.ValidationError, Long?> =
    either {
        val raw = params[name]?.trim()?.takeIf { it.isNotEmpty() } ?: return@either null
        raw.toLongOrNull()
            ?: raise(
                MiruError.ValidationError(
                    message = message,
                    fieldErrors = mapOf(name to fieldError),
                ),
            )
    }

internal fun parsePositiveLongParam(
    raw: String?,
    name: String,
    message: String = "Invalid $name parameter",
    fieldError: String = "must be a positive integer",
): Either<MiruError.ValidationError, Long> =
    either {
        val parsed = raw?.trim()?.toLongOrNull()
        ensure(parsed != null && parsed > 0L) {
            MiruError.ValidationError(
                message = message,
                fieldErrors = mapOf(name to fieldError),
            )
        }
        parsed
    }
