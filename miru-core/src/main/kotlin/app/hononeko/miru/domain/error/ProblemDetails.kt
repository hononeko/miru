package app.hononeko.miru.domain.error

import kotlinx.serialization.Serializable

private const val HTTP_STATUS_BAD_REQUEST = 400
private const val HTTP_STATUS_UNAUTHORIZED = 401
private const val HTTP_STATUS_FORBIDDEN = 403
private const val HTTP_STATUS_NOT_FOUND = 404
private const val HTTP_STATUS_CONFLICT = 409
private const val HTTP_STATUS_PAYLOAD_TOO_LARGE = 413
private const val HTTP_STATUS_UNSUPPORTED_MEDIA_TYPE = 415
private const val HTTP_STATUS_TOO_MANY_REQUESTS = 429
private const val HTTP_STATUS_INTERNAL_SERVER_ERROR = 500
private const val HTTP_STATUS_BAD_GATEWAY = 502
private const val HTTP_STATUS_SERVICE_UNAVAILABLE = 503
private const val BYTES_PER_KIB = 1024L

/**
 * RFC 7807 / RFC 9457 Problem Details payload returned for all API errors and background job failures.
 */
@Serializable
data class ProblemDetails(
    val type: String,
    val title: String,
    val status: Int,
    val detail: String,
    val instance: String? = null,
    val errors: Map<String, String>? = null,
)

/** Maps a domain [MiruError] to its canonical HTTP status code integer without requiring Ktor. */
fun MiruError.toHttpStatusCode(): Int =
    when (this) {
        is MiruError.ValidationError -> HTTP_STATUS_BAD_REQUEST
        is MiruError.Unauthorized -> HTTP_STATUS_UNAUTHORIZED
        is MiruError.Forbidden -> HTTP_STATUS_FORBIDDEN
        is MiruError.NotFound -> HTTP_STATUS_NOT_FOUND
        is MiruError.Conflict -> HTTP_STATUS_CONFLICT
        is MiruError.PayloadTooLarge -> HTTP_STATUS_PAYLOAD_TOO_LARGE
        is MiruError.UnsupportedMediaType -> HTTP_STATUS_UNSUPPORTED_MEDIA_TYPE
        is MiruError.TooManyRequests -> HTTP_STATUS_TOO_MANY_REQUESTS
        is MiruError.ServiceUnavailable -> HTTP_STATUS_SERVICE_UNAVAILABLE
        is MiruError.UpstreamAuthError -> HTTP_STATUS_BAD_GATEWAY
        is MiruError.UpstreamUnavailable -> HTTP_STATUS_BAD_GATEWAY
        is MiruError.PersistenceError -> HTTP_STATUS_INTERNAL_SERVER_ERROR
        is MiruError.InternalError -> HTTP_STATUS_INTERNAL_SERVER_ERROR
    }

/** Formats [bytes] as a whole MiB, KiB, or byte count when exact, e.g. `256 MiB`. */
fun formatBinarySize(bytes: Long): String {
    val mib = BYTES_PER_KIB * BYTES_PER_KIB
    return when {
        bytes >= mib && bytes % mib == 0L -> "${bytes / mib} MiB"
        bytes >= BYTES_PER_KIB && bytes % BYTES_PER_KIB == 0L -> "${bytes / BYTES_PER_KIB} KiB"
        else -> "$bytes bytes"
    }
}

fun MiruError.toProblemDetails(instance: String? = null): ProblemDetails {
    val status = toHttpStatusCode()
    return when (this) {
        is MiruError.ValidationError ->
            ProblemDetails(
                type = "https://miru.hononeko.app/errors/validation",
                title = "Validation Error",
                status = status,
                detail = message,
                instance = instance,
                errors = fieldErrors.takeIf { it.isNotEmpty() },
            )

        is MiruError.Unauthorized ->
            ProblemDetails(
                type = "https://miru.hononeko.app/errors/unauthorized",
                title = "Unauthorized",
                status = status,
                detail = message,
                instance = instance,
            )

        is MiruError.Forbidden ->
            ProblemDetails(
                type = "https://miru.hononeko.app/errors/forbidden",
                title = "Forbidden",
                status = status,
                detail = message,
                instance = instance,
            )

        is MiruError.NotFound ->
            ProblemDetails(
                type = "https://miru.hononeko.app/errors/not-found",
                title = "Not Found",
                status = status,
                detail = message,
                instance = instance,
            )

        is MiruError.Conflict ->
            ProblemDetails(
                type = "https://miru.hononeko.app/errors/conflict",
                title = "Conflict",
                status = status,
                detail = message,
                instance = instance,
            )

        is MiruError.PayloadTooLarge ->
            ProblemDetails(
                type = "https://miru.hononeko.app/errors/payload-too-large",
                title = "Payload Too Large",
                status = status,
                detail = message,
                instance = instance,
                errors = field?.let { mapOf(it to "must be <= ${formatBinarySize(maxBytes)}") },
            )

        is MiruError.UnsupportedMediaType ->
            ProblemDetails(
                type = "https://miru.hononeko.app/errors/unsupported-media-type",
                title = "Unsupported Media Type",
                status = status,
                detail = message,
                instance = instance,
            )

        is MiruError.TooManyRequests ->
            ProblemDetails(
                type = "https://miru.hononeko.app/errors/too-many-requests",
                title = "Too Many Requests",
                status = status,
                detail = message,
                instance = instance,
            )

        is MiruError.ServiceUnavailable ->
            ProblemDetails(
                type = "https://miru.hononeko.app/errors/service-unavailable",
                title = "Service Unavailable",
                status = status,
                detail = message,
                instance = instance,
            )

        is MiruError.UpstreamAuthError ->
            ProblemDetails(
                type = "https://miru.hononeko.app/errors/upstream-auth",
                title = "Upstream Authentication Failed",
                status = status,
                detail = detail ?: "Authentication with upstream provider '$provider' failed",
                instance = instance,
            )

        is MiruError.UpstreamUnavailable ->
            ProblemDetails(
                type = "https://miru.hononeko.app/errors/upstream-unavailable",
                title = "Upstream Unavailable",
                status = status,
                detail = "Upstream provider '$provider' is currently unavailable",
                instance = instance,
            )

        is MiruError.PersistenceError ->
            ProblemDetails(
                type = "https://miru.hononeko.app/errors/persistence",
                title = "Internal Server Error",
                status = status,
                detail = "A database error occurred while processing the request",
                instance = instance,
            )

        is MiruError.InternalError ->
            ProblemDetails(
                type = "https://miru.hononeko.app/errors/internal",
                title = "Internal Server Error",
                status = status,
                detail = "An unexpected internal error occurred",
                instance = instance,
            )
    }
}
