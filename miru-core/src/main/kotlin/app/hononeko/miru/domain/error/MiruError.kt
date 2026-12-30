package app.hononeko.miru.domain.error

/**
 * Bounded classification for [MiruError.UpstreamUnavailable] failures so callers can distinguish
 * unconfigured runtimes, unsupported capabilities, oversized payloads, timeouts, and transient
 * transport/server failures without matching prose error messages.
 */
enum class UpstreamFailureReason {
    UNSPECIFIED,
    NOT_CONFIGURED,
    UNSUPPORTED_CAPABILITY,
    PAYLOAD_TOO_LARGE,
    RATE_LIMITED,
    SERVER_ERROR,
    TIMEOUT,
    NETWORK_ERROR,
    CLIENT_ERROR,
    INVALID_RESPONSE,
}

/**
 * Bounded classification for [MiruError.UpstreamAuthError] so callers can distinguish invalid or
 * revoked credentials (`401`) from valid but scope-restricted API keys (`403`, e.g. Silo
 * `admin:monitor:read`) without matching prose error messages.
 */
enum class UpstreamAuthReason {
    UNSPECIFIED,
    INVALID_CREDENTIALS,
    INSUFFICIENT_SCOPE,
}

/**
 * Typed domain error hierarchy for Arrow-kt [arrow.core.Either] / [arrow.core.raise.Raise] error handling.
 *
 * Adapters, repositories, and services return `Either<MiruError, T>` instead of throwing domain
 * exceptions, and HTTP routes map every variant to an RFC 7807 Problem Details response.
 */
sealed interface MiruError {
    val message: String

    data class ValidationError(
        override val message: String,
        val fieldErrors: Map<String, String> = emptyMap(),
    ) : MiruError

    data class Unauthorized(
        override val message: String = "Authentication required",
    ) : MiruError

    data class Forbidden(
        override val message: String = "Insufficient permissions",
    ) : MiruError

    data class NotFound(
        val resource: String,
        val id: String? = null,
        override val message: String = if (id != null) "$resource '$id' was not found" else "$resource was not found",
    ) : MiruError

    data class Conflict(
        override val message: String,
    ) : MiruError

    /** A request body (such as an uploaded file) exceeds the largest size Miru accepts, [maxBytes]. */
    data class PayloadTooLarge(
        val maxBytes: Long,
        override val message: String,
        val field: String? = null,
    ) : MiruError

    data class UnsupportedMediaType(
        override val message: String,
    ) : MiruError

    data class TooManyRequests(
        override val message: String = "Too many requests; please try again later",
        val retryAfterSeconds: Long = 60L,
    ) : MiruError

    data class ServiceUnavailable(
        override val message: String = "Service temporarily unavailable; please retry shortly",
        val retryAfterSeconds: Long = 2L,
    ) : MiruError

    /** [detail] replaces the generic explanation in API responses, so it must be safe to show to clients. */
    data class UpstreamAuthError(
        val provider: String,
        override val message: String,
        val detail: String? = null,
        val reason: UpstreamAuthReason = UpstreamAuthReason.UNSPECIFIED,
        val httpStatusCode: Int? = null,
    ) : MiruError

    data class UpstreamUnavailable(
        val provider: String,
        override val message: String,
        val cause: Throwable? = null,
        val reason: UpstreamFailureReason = UpstreamFailureReason.UNSPECIFIED,
        val httpStatusCode: Int? = null,
    ) : MiruError {
        val isNotConfigured: Boolean
            get() = reason == UpstreamFailureReason.NOT_CONFIGURED

        /**
         * Returns `true` when fetching a full-resolution upstream image failed for a size/client
         * reason that may succeed when retried with server-side dimension constraints (never for
         * timeouts, network errors, HTTP 429, or HTTP 5xx failures).
         */
        val isResizableFallbackCandidate: Boolean
            get() =
                reason == UpstreamFailureReason.PAYLOAD_TOO_LARGE ||
                    reason == UpstreamFailureReason.CLIENT_ERROR
    }

    data class PersistenceError(
        val operation: String,
        override val message: String,
        val cause: Throwable? = null,
        val isUniqueViolation: Boolean = false,
    ) : MiruError

    data class InternalError(
        override val message: String,
        val cause: Throwable? = null,
    ) : MiruError
}
