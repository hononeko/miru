package app.hononeko.miru.http

import app.hononeko.miru.analytics.cache.EncodedStatsPayload
import app.hononeko.miru.analytics.cache.StatsHttpResponse
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.path
import io.ktor.server.response.header
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondOutputStream
import io.ktor.server.response.respondText
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.encodeToStream
import kotlinx.serialization.serializer
import org.slf4j.LoggerFactory
import java.io.BufferedOutputStream

private const val JSON_STREAM_BUFFER_BYTES = 8_192

private val errorLogger = LoggerFactory.getLogger("app.hononeko.miru.http.ErrorMapper")

private val problemJsonFormat =
    Json {
        encodeDefaults = true
        explicitNulls = false
    }

/**
 * RFC 7807 / RFC 9457 Problem Details payload returned for all API errors.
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

fun MiruError.toHttpStatus(): HttpStatusCode =
    when (this) {
        is MiruError.ValidationError -> HttpStatusCode.BadRequest
        is MiruError.Unauthorized -> HttpStatusCode.Unauthorized
        is MiruError.Forbidden -> HttpStatusCode.Forbidden
        is MiruError.NotFound -> HttpStatusCode.NotFound
        is MiruError.Conflict -> HttpStatusCode.Conflict
        is MiruError.PayloadTooLarge -> HttpStatusCode.PayloadTooLarge
        is MiruError.TooManyRequests -> HttpStatusCode.TooManyRequests
        is MiruError.ServiceUnavailable -> HttpStatusCode.ServiceUnavailable
        is MiruError.UpstreamAuthError -> HttpStatusCode.BadGateway
        is MiruError.UpstreamUnavailable -> HttpStatusCode.BadGateway
        is MiruError.PersistenceError -> HttpStatusCode.InternalServerError
        is MiruError.InternalError -> HttpStatusCode.InternalServerError
    }

fun MiruError.toProblemDetails(instance: String? = null): ProblemDetails {
    val status = toHttpStatus()
    return when (this) {
        is MiruError.ValidationError ->
            ProblemDetails(
                type = "https://miru.hononeko.app/errors/validation",
                title = "Validation Error",
                status = status.value,
                detail = message,
                instance = instance,
                errors = fieldErrors.takeIf { it.isNotEmpty() },
            )

        is MiruError.Unauthorized ->
            ProblemDetails(
                type = "https://miru.hononeko.app/errors/unauthorized",
                title = "Unauthorized",
                status = status.value,
                detail = message,
                instance = instance,
            )

        is MiruError.Forbidden ->
            ProblemDetails(
                type = "https://miru.hononeko.app/errors/forbidden",
                title = "Forbidden",
                status = status.value,
                detail = message,
                instance = instance,
            )

        is MiruError.NotFound ->
            ProblemDetails(
                type = "https://miru.hononeko.app/errors/not-found",
                title = "Not Found",
                status = status.value,
                detail = message,
                instance = instance,
            )

        is MiruError.Conflict ->
            ProblemDetails(
                type = "https://miru.hononeko.app/errors/conflict",
                title = "Conflict",
                status = status.value,
                detail = message,
                instance = instance,
            )

        is MiruError.PayloadTooLarge ->
            ProblemDetails(
                type = "https://miru.hononeko.app/errors/payload-too-large",
                title = "Payload Too Large",
                status = status.value,
                detail = message,
                instance = instance,
                errors = field?.let { mapOf(it to "must be <= ${formatBinarySize(maxBytes)}") },
            )

        is MiruError.TooManyRequests ->
            ProblemDetails(
                type = "https://miru.hononeko.app/errors/too-many-requests",
                title = "Too Many Requests",
                status = status.value,
                detail = message,
                instance = instance,
            )

        is MiruError.ServiceUnavailable ->
            ProblemDetails(
                type = "https://miru.hononeko.app/errors/service-unavailable",
                title = "Service Unavailable",
                status = status.value,
                detail = message,
                instance = instance,
            )

        is MiruError.UpstreamAuthError ->
            ProblemDetails(
                type = "https://miru.hononeko.app/errors/upstream-auth",
                title = "Upstream Authentication Failed",
                status = status.value,
                detail = detail ?: "Authentication with upstream provider '$provider' failed",
                instance = instance,
            )

        is MiruError.UpstreamUnavailable ->
            ProblemDetails(
                type = "https://miru.hononeko.app/errors/upstream-unavailable",
                title = "Upstream Unavailable",
                status = status.value,
                detail = "Upstream provider '$provider' is currently unavailable",
                instance = instance,
            )

        is MiruError.PersistenceError ->
            ProblemDetails(
                type = "https://miru.hononeko.app/errors/persistence",
                title = "Internal Server Error",
                status = status.value,
                detail = "A database error occurred while processing the request",
                instance = instance,
            )

        is MiruError.InternalError ->
            ProblemDetails(
                type = "https://miru.hononeko.app/errors/internal",
                title = "Internal Server Error",
                status = status.value,
                detail = "An unexpected internal error occurred",
                instance = instance,
            )
    }
}

private const val BYTES_PER_KIB = 1024L

/** Formats [bytes] as a whole MiB, KiB, or byte count when exact, e.g. `256 MiB`. */
fun formatBinarySize(bytes: Long): String {
    val mib = BYTES_PER_KIB * BYTES_PER_KIB
    return when {
        bytes >= mib && bytes % mib == 0L -> "${bytes / mib} MiB"
        bytes >= BYTES_PER_KIB && bytes % BYTES_PER_KIB == 0L -> "${bytes / BYTES_PER_KIB} KiB"
        else -> "$bytes bytes"
    }
}

/** Logs the path only: the query can hold credentials, such as an API key or the code of a sign-in. */
suspend fun ApplicationCall.respondError(error: MiruError) {
    val status = error.toHttpStatus()
    when (error) {
        is MiruError.PersistenceError ->
            errorLogger.error("Persistence error during '{}' at {}: {}", error.operation, request.path(), error.message, error.cause)

        is MiruError.InternalError ->
            errorLogger.error("Internal error at {}: {}", request.path(), error.message, error.cause)

        is MiruError.UpstreamUnavailable ->
            errorLogger.warn("Upstream '{}' unavailable at {}: {}", error.provider, request.path(), error.message, error.cause)

        is MiruError.UpstreamAuthError ->
            errorLogger.warn("Upstream '{}' auth failure at {}: {}", error.provider, request.path(), error.message)

        else ->
            errorLogger.debug("Request error ({}) at {}: {}", status.value, request.path(), error.message)
    }

    val retryAfterSeconds =
        when (error) {
            is MiruError.TooManyRequests -> error.retryAfterSeconds
            is MiruError.ServiceUnavailable -> error.retryAfterSeconds
            else -> null
        }
    if (retryAfterSeconds != null) {
        response.header(HttpHeaders.RetryAfter, retryAfterSeconds.coerceAtLeast(1L).toString())
    }

    val problem = error.toProblemDetails(instance = request.path())
    respondText(
        text = problemJsonFormat.encodeToString(problem),
        contentType = ContentType.Application.ProblemJson,
        status = status,
    )
}

suspend inline fun <reified T : Any> ApplicationCall.respondEither(
    result: Either<MiruError, T>,
    successStatus: HttpStatusCode = HttpStatusCode.OK,
) {
    result.fold(
        ifLeft = { error -> respondError(error) },
        ifRight = { value -> respond(successStatus, value) },
    )
}

/**
 * Streams a JSON response directly into the HTTP [OutputStream] via [MiruJson.encodeToStream],
 * avoiding intermediate full-payload `String` and `ByteArray` allocations on high-volume endpoints.
 */
@OptIn(ExperimentalSerializationApi::class)
@PublishedApi
internal suspend fun <T : Any> ApplicationCall.respondJsonStream(
    serializer: KSerializer<T>,
    value: T,
    successStatus: HttpStatusCode = HttpStatusCode.OK,
) {
    respondOutputStream(contentType = ContentType.Application.Json, status = successStatus) {
        val buffered = BufferedOutputStream(this, JSON_STREAM_BUFFER_BYTES)
        MiruJson.encodeToStream(serializer, value, buffered)
        buffered.flush()
    }
}

/**
 * Responds with either an RFC 7807 error or a streamed UTF-8 JSON payload for high-volume analytics/history endpoints.
 */
suspend inline fun <reified T : Any> ApplicationCall.respondEitherStreaming(
    result: Either<MiruError, T>,
    successStatus: HttpStatusCode = HttpStatusCode.OK,
) {
    result.fold(
        ifLeft = { error -> respondError(error) },
        ifRight = { value -> respondJsonStream(serializer<T>(), value, successStatus) },
    )
}

/**
 * Responds with either an RFC 7807 error or a [StatsHttpResponse]: serves pre-gzipped JSON directly when
 * the client accepts gzip (skipping re-serialization and Ktor re-compression), streams gunzipped JSON when
 * the client does not accept gzip, or streams [StatsHttpResponse.Direct] directly via [MiruJson.encodeToStream]
 * without cloning the domain object graph into an intermediate DTO tree or full JSON `String`.
 */
suspend inline fun <reified T : Any> ApplicationCall.respondCachedStats(
    result: Either<MiruError, StatsHttpResponse<T>>,
    successStatus: HttpStatusCode = HttpStatusCode.OK,
) {
    result.fold(
        ifLeft = { error -> respondError(error) },
        ifRight = { stats ->
            when (stats) {
                is StatsHttpResponse.Direct -> respondJsonStream(serializer<T>(), stats.value, successStatus)
                is StatsHttpResponse.PreEncoded -> respondEncodedJson(stats.payload, successStatus)
            }
        },
    )
}

@PublishedApi
internal suspend fun ApplicationCall.respondEncodedJson(
    payload: EncodedStatsPayload,
    successStatus: HttpStatusCode = HttpStatusCode.OK,
) {
    val raw = payload.rawBytes
    if (raw != null) {
        respondBytes(bytes = raw, contentType = ContentType.Application.Json, status = successStatus)
        return
    }
    val gz = payload.gzipBytes ?: ByteArray(0)
    response.header(HttpHeaders.Vary, HttpHeaders.AcceptEncoding)
    if (acceptsGzipEncoding(request.headers[HttpHeaders.AcceptEncoding])) {
        response.header(HttpHeaders.ContentEncoding, "gzip")
        respondBytes(bytes = gz, contentType = ContentType.Application.Json, status = successStatus)
    } else {
        respondOutputStream(contentType = ContentType.Application.Json, status = successStatus) {
            payload.writeUncompressedTo(this)
        }
    }
}

/** RFC 9110 §12.5.3 `Accept-Encoding` check for gzip (`gzip` / `x-gzip` / `*`, respecting explicit `q=0`). */
internal fun acceptsGzipEncoding(acceptEncodingHeader: String?): Boolean {
    if (acceptEncodingHeader.isNullOrBlank()) return false
    var explicitGzipQ: Double? = null
    var wildcardQ: Double? = null
    for (rawPart in acceptEncodingHeader.split(',')) {
        val tokens = rawPart.split(';')
        val coding = tokens.firstOrNull()?.trim()?.lowercase() ?: continue
        if (coding != "gzip" && coding != "x-gzip" && coding != "*") continue
        val qValue = parseAcceptEncodingQ(tokens.drop(1))
        if (coding == "*") {
            wildcardQ = maxOf(wildcardQ ?: 0.0, qValue)
        } else {
            explicitGzipQ = if (explicitGzipQ == null) qValue else maxOf(explicitGzipQ, qValue)
        }
    }
    val effectiveQ = explicitGzipQ ?: wildcardQ ?: 0.0
    return effectiveQ > 0.0
}

private fun parseAcceptEncodingQ(params: List<String>): Double {
    for (param in params) {
        val parts = param.split('=', limit = 2)
        if (parts.size == 2 && parts[0].trim().equals("q", ignoreCase = true)) {
            val parsed = parts[1].trim().toDoubleOrNull() ?: return 0.0
            return if (parsed in 0.0..1.0) parsed else 0.0
        }
    }
    return 1.0
}
