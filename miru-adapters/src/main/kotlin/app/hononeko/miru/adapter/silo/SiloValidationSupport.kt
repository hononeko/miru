package app.hononeko.miru.adapter.silo

import app.hononeko.miru.adapter.http.MAX_ARTWORK_DIMENSION
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import java.util.Locale

private const val SILO_ASCII_SPACE = 0x20
private const val SILO_ASCII_DEL = 0x7F

internal fun validateSiloId(
    id: String,
    fieldName: String,
): Either<MiruError.ValidationError, String> =
    either {
        val trimmed = id.trim()
        ensure(
            trimmed.isNotEmpty() &&
                !hasSiloControlChars(id) &&
                '/' !in trimmed &&
                '\\' !in trimmed &&
                ".." !in trimmed,
        ) {
            MiruError.ValidationError(
                message = "Invalid $fieldName",
                fieldErrors = mapOf(fieldName to "must be a non-empty identifier without path separators"),
            )
        }
        trimmed
    }

internal fun validateSiloArtworkParams(
    path: String,
    width: Int?,
    height: Int?,
): Either<MiruError.ValidationError, Unit> =
    either {
        validateSiloArtworkPath(path).map {}.bind()
        if (width != null) {
            ensure(width in 1..MAX_ARTWORK_DIMENSION) {
                MiruError.ValidationError(
                    message = "Invalid artwork width",
                    fieldErrors = mapOf("width" to "must be between 1 and $MAX_ARTWORK_DIMENSION"),
                )
            }
        }
        if (height != null) {
            ensure(height in 1..MAX_ARTWORK_DIMENSION) {
                MiruError.ValidationError(
                    message = "Invalid artwork height",
                    fieldErrors = mapOf("height" to "must be between 1 and $MAX_ARTWORK_DIMENSION"),
                )
            }
        }
    }

internal fun validateSiloArtworkPath(path: String): Either<MiruError.ValidationError, String> =
    either {
        val trimmed = path.trim()
        val lower = trimmed.lowercase(Locale.ROOT)
        val invalid =
            trimmed.isEmpty() ||
                !trimmed.startsWith("/") ||
                trimmed.startsWith("//") ||
                '\\' in trimmed ||
                hasSiloControlChars(trimmed) ||
                ".." in lower ||
                "%2e" in lower ||
                "%2f" in lower ||
                "%5c" in lower
        ensure(!invalid) {
            MiruError.ValidationError(
                message = "Invalid artwork path",
                fieldErrors = mapOf("path" to "must be a safe relative path starting with '/'"),
            )
        }
        trimmed
    }

internal fun hasSiloControlChars(value: String): Boolean =
    value.any { ch -> ch.code < SILO_ASCII_SPACE || ch.code == SILO_ASCII_DEL }
