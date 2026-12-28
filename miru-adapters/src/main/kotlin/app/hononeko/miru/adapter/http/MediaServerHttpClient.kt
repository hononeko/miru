package app.hononeko.miru.adapter.http

import app.hononeko.miru.domain.BlockedOutboundHostException
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamAuthReason
import app.hononeko.miru.domain.error.UpstreamFailureReason
import arrow.core.Either
import arrow.core.left
import arrow.core.raise.either
import arrow.core.right
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.network.sockets.ConnectTimeoutException
import io.ktor.client.network.sockets.SocketTimeoutException
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.ResponseException
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.prepareRequest
import io.ktor.client.request.request
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.delay
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import org.slf4j.LoggerFactory
import java.net.URI
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicLong

internal const val DEFAULT_MEDIA_SERVER_REQUEST_TIMEOUT_MS = 15_000L
internal const val DEFAULT_MEDIA_SERVER_CONNECT_TIMEOUT_MS = 5_000L
internal const val DEFAULT_WS_PING_INTERVAL_MS = 30_000L
private const val REDIRECT_STATUS_MIN = 300
private const val REDIRECT_STATUS_MAX = 399
private const val SERVER_ERROR_STATUS_MIN = 500
private const val MILLIS_PER_SECOND = 1_000L
private const val DEFAULT_RATE_LIMIT_BASE_DELAY_MS = 500L
private const val DEFAULT_RATE_LIMIT_MAX_DELAY_MS = 15_000L
private const val DEFAULT_RATE_LIMIT_MIN_DELAY_MS = 100L
private const val MAX_RATE_LIMIT_BACKOFF_SHIFT = 4

/**
 * Policy controlling how HTTP `403 Forbidden` responses from an upstream media server are mapped
 * into [MiruError]:
 * - [UPSTREAM_AUTH]: treat 403 as an upstream credential/scope rejection ([MiruError.UpstreamAuthError]),
 *   used by Plex, Jellyfin, Silo, and Dispatcharr.
 * - [FORBIDDEN]: treat 403 as a permission denial ([MiruError.Forbidden]), used by Subsonic and
 *   Navidrome so non-admin accounts can cleanly fall back to self-scoped endpoints.
 */
enum class ForbiddenErrorPolicy {
    UPSTREAM_AUTH,
    FORBIDDEN,
}

/**
 * Builds a hardened Ktor REST [HttpClient] for media server adapters with transport redirects
 * disabled, optional [ServerOriginGuard], consistent connect/request/socket timeouts, and optional
 * JSON content negotiation.
 */
fun createMediaServerRestHttpClient(
    engine: HttpClientEngine? = null,
    requestTimeoutMs: Long = DEFAULT_MEDIA_SERVER_REQUEST_TIMEOUT_MS,
    connectTimeoutMs: Long = DEFAULT_MEDIA_SERVER_CONNECT_TIMEOUT_MS,
    allowedOrigins: Set<ServerOrigin>? = null,
    installJsonNegotiation: Boolean = false,
): HttpClient =
    createHardenedMediaServerHttpClient(
        engine = engine,
        connectTimeoutMs = connectTimeoutMs,
    ) {
        expectSuccess = false
        followRedirects = false
        if (allowedOrigins != null) {
            install(ServerOriginGuard) {
                this.allowedOrigins = allowedOrigins
            }
        }
        if (installJsonNegotiation) {
            install(ContentNegotiation) {
                json(MiruJson)
            }
        }
        install(HttpTimeout) {
            requestTimeoutMillis = requestTimeoutMs
            connectTimeoutMillis = connectTimeoutMs
            socketTimeoutMillis = requestTimeoutMs
        }
    }

/**
 * Builds a hardened long-lived Ktor WebSocket [HttpClient] with [WebSockets] ping keepalives and
 * optional [ServerOriginGuard]. Intentionally omits [HttpTimeout] so healthy notification sockets
 * are never terminated by a REST request timeout.
 */
fun createMediaServerWebSocketClient(
    engine: HttpClientEngine? = null,
    allowedOrigins: Set<ServerOrigin>? = null,
    connectTimeoutMs: Long = DEFAULT_SHARED_CONNECT_TIMEOUT_MS,
    pingIntervalMs: Long = DEFAULT_WS_PING_INTERVAL_MS,
): HttpClient =
    createHardenedMediaServerHttpClient(
        engine = engine,
        connectTimeoutMs = connectTimeoutMs,
    ) {
        expectSuccess = false
        followRedirects = false
        if (allowedOrigins != null) {
            install(ServerOriginGuard) {
                this.allowedOrigins = allowedOrigins
            }
        }
        install(WebSockets) {
            pingIntervalMillis = pingIntervalMs
        }
    }

/** Rewrites an `http(s)` base URL into its matching `ws(s)` URL with [pathAndQuery] appended. */
internal fun toWebSocketUrl(
    baseUrl: String,
    pathAndQuery: String,
): String {
    val trimmed = baseUrl.trimEnd('/')
    val uri = URI(trimmed)
    val wsScheme = if (uri.scheme.equals("https", ignoreCase = true)) "wss" else "ws"
    return "$wsScheme${trimmed.substring(uri.scheme.length)}$pathAndQuery"
}

/**
 * Computes a bounded retry delay in milliseconds from an HTTP `Retry-After` header (supporting both
 * positive delta-seconds and RFC-1123 HTTP-date values) or falls back to capped exponential backoff.
 */
fun parseRetryAfterDelayMs(
    retryAfterHeader: String?,
    attempt: Int,
    nowMs: Long = System.currentTimeMillis(),
    baseDelayMs: Long = DEFAULT_RATE_LIMIT_BASE_DELAY_MS,
    maxDelayMs: Long = DEFAULT_RATE_LIMIT_MAX_DELAY_MS,
    minDelayMs: Long = DEFAULT_RATE_LIMIT_MIN_DELAY_MS,
): Long {
    val trimmed = retryAfterHeader?.trim()?.takeIf { it.isNotEmpty() }
    val parsedSeconds = trimmed?.toLongOrNull()
    val rawDelayMs =
        when {
            parsedSeconds != null && parsedSeconds > 0L ->
                parsedSeconds.coerceAtMost(maxDelayMs / MILLIS_PER_SECOND) * MILLIS_PER_SECOND

            trimmed != null -> {
                val dateDeltaMs =
                    Either
                        .catch { ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli() }
                        .getOrNull()
                        ?.let { targetMs -> targetMs - nowMs }
                if (dateDeltaMs != null && dateDeltaMs > 0L) {
                    dateDeltaMs.coerceAtMost(maxDelayMs)
                } else {
                    baseDelayMs shl attempt.coerceIn(0, MAX_RATE_LIMIT_BACKOFF_SHIFT)
                }
            }

            else -> baseDelayMs shl attempt.coerceIn(0, MAX_RATE_LIMIT_BACKOFF_SHIFT)
        }
    return rawDelayMs.coerceIn(minDelayMs, maxDelayMs)
}

/**
 * Maps a non-success upstream HTTP status code into a typed [MiruError] with consistent `401`,
 * `403`, `404`, `429`, `3xx`, and `5xx` semantics.
 */
fun mapMediaServerHttpError(
    provider: String,
    displayName: String,
    status: HttpStatusCode,
    operation: String,
    notFoundResource: String,
    notFoundId: String? = null,
    forbiddenPolicy: ForbiddenErrorPolicy = ForbiddenErrorPolicy.UPSTREAM_AUTH,
): MiruError =
    when {
        status == HttpStatusCode.Unauthorized ->
            MiruError.UpstreamAuthError(
                provider = provider,
                message = "$displayName rejected authentication during $operation (HTTP ${status.value})",
                reason = UpstreamAuthReason.INVALID_CREDENTIALS,
                httpStatusCode = status.value,
            )

        status == HttpStatusCode.Forbidden ->
            when (forbiddenPolicy) {
                ForbiddenErrorPolicy.UPSTREAM_AUTH ->
                    MiruError.UpstreamAuthError(
                        provider = provider,
                        message = "$displayName rejected authentication during $operation (HTTP ${status.value})",
                        reason = UpstreamAuthReason.INSUFFICIENT_SCOPE,
                        httpStatusCode = status.value,
                    )

                ForbiddenErrorPolicy.FORBIDDEN ->
                    MiruError.Forbidden(
                        message = "$displayName denied access during $operation (HTTP ${status.value})",
                    )
            }

        status == HttpStatusCode.NotFound ->
            MiruError.NotFound(
                resource = notFoundResource,
                id = notFoundId,
            )

        status == HttpStatusCode.PayloadTooLarge ->
            MiruError.UpstreamUnavailable(
                provider = provider,
                message = "$displayName rejected payload size during $operation (HTTP ${status.value})",
                reason = UpstreamFailureReason.PAYLOAD_TOO_LARGE,
                httpStatusCode = status.value,
            )

        status == HttpStatusCode.TooManyRequests ->
            MiruError.UpstreamUnavailable(
                provider = provider,
                message = "$displayName rate-limited $operation (HTTP ${status.value})",
                reason = UpstreamFailureReason.RATE_LIMITED,
                httpStatusCode = status.value,
            )

        status.value in REDIRECT_STATUS_MIN..REDIRECT_STATUS_MAX ->
            MiruError.UpstreamUnavailable(
                provider = provider,
                message = "$displayName returned unexpected redirect (HTTP ${status.value}) during $operation",
                reason = UpstreamFailureReason.INVALID_RESPONSE,
                httpStatusCode = status.value,
            )

        status.value >= SERVER_ERROR_STATUS_MIN ->
            MiruError.UpstreamUnavailable(
                provider = provider,
                message = "$displayName returned HTTP ${status.value} during $operation",
                reason = UpstreamFailureReason.SERVER_ERROR,
                httpStatusCode = status.value,
            )

        else ->
            MiruError.UpstreamUnavailable(
                provider = provider,
                message = "$displayName returned HTTP ${status.value} during $operation",
                reason = UpstreamFailureReason.CLIENT_ERROR,
                httpStatusCode = status.value,
            )
    }

/**
 * Shared HTTP execution helper for media server adapters enforcing:
 * - Pre-credential [ServerOrigin] validation via explicit [Either] before any headers are attached,
 * - Optional HTTP `429 Retry-After` cooldown & retry loops,
 * - Consistent status-to-[MiruError] mapping, and
 * - Sanitized error reporting that never attaches raw exception `cause` instances containing tokens or URLs.
 */
@Suppress("LongParameterList")
class MediaServerHttpClient(
    val provider: String,
    val displayName: String,
    val httpClient: HttpClient,
    val allowedOrigins: Set<ServerOrigin>,
    val forbiddenPolicy: ForbiddenErrorPolicy = ForbiddenErrorPolicy.UPSTREAM_AUTH,
    val sanitizeMessage: (String?) -> String = { it.orEmpty() },
    val applyDefaultHeaders: HttpRequestBuilder.() -> Unit = {},
    val maxRateLimitRetries: Int = 0,
    val rateLimitBaseDelayMs: Long = DEFAULT_RATE_LIMIT_BASE_DELAY_MS,
    val rateLimitMaxDelayMs: Long = DEFAULT_RATE_LIMIT_MAX_DELAY_MS,
    val rateLimitMinDelayMs: Long = DEFAULT_RATE_LIMIT_MIN_DELAY_MS,
    val enableGlobalRateLimitCooldown: Boolean = true,
    val clockMs: () -> Long = System::currentTimeMillis,
    val sleepMs: suspend (Long) -> Unit = { delay(it) },
    val json: Json = MiruJson,
) {
    private val logger = LoggerFactory.getLogger(MediaServerHttpClient::class.java)
    private val rateLimitUntilMs = AtomicLong(0L)

    suspend fun awaitRateLimitCooldown() {
        if (!enableGlobalRateLimitCooldown) return
        val remainingMs = rateLimitUntilMs.get() - clockMs()
        if (remainingMs > 0L) {
            sleepMs(remainingMs.coerceAtMost(rateLimitMaxDelayMs))
        }
    }

    fun recordRateLimitCooldown(delayMs: Long) {
        if (!enableGlobalRateLimitCooldown) return
        val target = clockMs() + delayMs
        rateLimitUntilMs.accumulateAndGet(target) { current, proposed -> maxOf(current, proposed) }
    }

    fun computeRateLimitDelayMs(
        retryAfterHeader: String?,
        attempt: Int,
    ): Long =
        parseRetryAfterDelayMs(
            retryAfterHeader = retryAfterHeader,
            attempt = attempt,
            nowMs = clockMs(),
            baseDelayMs = rateLimitBaseDelayMs,
            maxDelayMs = rateLimitMaxDelayMs,
            minDelayMs = rateLimitMinDelayMs,
        )

    fun mapStatusError(
        status: HttpStatusCode,
        operation: String,
        notFoundResource: String,
        notFoundId: String? = null,
    ): MiruError =
        mapMediaServerHttpError(
            provider = provider,
            displayName = displayName,
            status = status,
            operation = operation,
            notFoundResource = notFoundResource,
            notFoundId = notFoundId,
            forbiddenPolicy = forbiddenPolicy,
        )

    fun mapTransportError(
        error: Throwable,
        operation: String,
        notFoundResource: String,
        notFoundId: String? = null,
        mapStatus: (HttpStatusCode) -> MiruError? = { null },
    ): MiruError =
        when (error) {
            is ServerOriginViolationException ->
                MiruError.UpstreamUnavailable(
                    provider = provider,
                    message = "$displayName request blocked during $operation: ${sanitizeMessage(error.message)}",
                    cause = null,
                    reason = UpstreamFailureReason.CLIENT_ERROR,
                )

            is BlockedOutboundHostException ->
                MiruError.UpstreamUnavailable(
                    provider = provider,
                    message = "$displayName request blocked during $operation: ${sanitizeMessage(error.message)}",
                    cause = null,
                    reason =
                        if (error.error is MiruError.ValidationError) {
                            UpstreamFailureReason.CLIENT_ERROR
                        } else {
                            UpstreamFailureReason.NETWORK_ERROR
                        },
                )

            is ResponseException ->
                mapStatus(error.response.status)
                    ?: mapStatusError(error.response.status, operation, notFoundResource, notFoundId)

            else ->
                MiruError.UpstreamUnavailable(
                    provider = provider,
                    message = "$displayName request failed during $operation: ${sanitizeMessage(error.message ?: error::class.simpleName)}",
                    cause = null,
                    reason = if (isTimeoutThrowable(error)) UpstreamFailureReason.TIMEOUT else UpstreamFailureReason.NETWORK_ERROR,
                )
        }

    /**
     * Executes an HTTP request after validating [url] against [allowedOrigins], honoring any
     * configured `429 Retry-After` retries, and returning the raw [HttpResponse] for callers that
     * inspect status codes or headers directly.
     */
    suspend fun executeRaw(
        url: String,
        method: HttpMethod = HttpMethod.Get,
        operation: String,
        notFoundResource: String = operation,
        notFoundId: String? = null,
        includeDefaultHeaders: Boolean = true,
        mapStatus: (HttpStatusCode) -> MiruError? = { null },
        onRateLimitWait: (Long) -> Unit = {},
        configure: HttpRequestBuilder.() -> Unit = {},
    ): Either<MiruError, HttpResponse> {
        var attempt = 0
        while (true) {
            awaitRateLimitCooldown()
            val validatedUrl =
                ensureHttpOriginAllowed(
                    rawUrl = url,
                    allowedOrigins = allowedOrigins,
                    provider = provider,
                    operation = operation,
                    sanitizeMessage = sanitizeMessage,
                ).fold(ifLeft = { return it.left() }, ifRight = { it })

            val response =
                Either
                    .catch {
                        httpClient.request(validatedUrl) {
                            this.method = method
                            if (includeDefaultHeaders) {
                                applyDefaultHeaders()
                            }
                            configure()
                        }
                    }.fold(
                        ifLeft = { err ->
                            return mapTransportError(err, operation, notFoundResource, notFoundId, mapStatus).left()
                        },
                        ifRight = { it },
                    )

            if (response.status == HttpStatusCode.TooManyRequests && attempt < maxRateLimitRetries) {
                val delayMs = computeRateLimitDelayMs(response.headers[HttpHeaders.RetryAfter], attempt)
                cancelResponseBodyQuietly(response)
                recordRateLimitCooldown(delayMs)
                onRateLimitWait(delayMs)
                attempt++
                logger.debug(
                    "{} rate-limited {} (HTTP 429); retrying attempt {}/{} after {}ms",
                    displayName,
                    operation,
                    attempt,
                    maxRateLimitRetries,
                    delayMs,
                )
                sleepMs(delayMs)
                continue
            }
            return response.right()
        }
    }

    /** Executes an HTTP request and maps any non-2xx status into a typed [MiruError]. */
    suspend fun executeRequest(
        url: String,
        method: HttpMethod = HttpMethod.Get,
        operation: String,
        notFoundResource: String,
        notFoundId: String? = null,
        includeDefaultHeaders: Boolean = true,
        mapStatus: (HttpStatusCode) -> MiruError? = { null },
        configure: HttpRequestBuilder.() -> Unit = {},
    ): Either<MiruError, HttpResponse> =
        executeRaw(
            url = url,
            method = method,
            operation = operation,
            notFoundResource = notFoundResource,
            notFoundId = notFoundId,
            includeDefaultHeaders = includeDefaultHeaders,
            mapStatus = mapStatus,
            configure = configure,
        ).fold(
            ifLeft = { it.left() },
            ifRight = { response ->
                if (response.status.isSuccess()) {
                    response.right()
                } else {
                    val mapped =
                        mapStatus(response.status)
                            ?: mapStatusError(response.status, operation, notFoundResource, notFoundId)
                    mapped.left()
                }
            },
        )

    /** Reads [response] text safely without propagating unsanitized transport exception causes. */
    suspend fun readBodyText(
        response: HttpResponse,
        operation: String,
    ): Either<MiruError, String> =
        Either
            .catch { response.bodyAsText() }
            .mapLeft { err ->
                val detail = sanitizeMessage(err.message ?: err::class.simpleName)
                MiruError.UpstreamUnavailable(
                    provider = provider,
                    message = "Failed reading $displayName response during $operation: $detail",
                    cause = null,
                    reason = if (isTimeoutThrowable(err)) UpstreamFailureReason.TIMEOUT else UpstreamFailureReason.NETWORK_ERROR,
                )
            }

    /** Executes a request and returns the UTF-8 response text. */
    suspend fun executeText(
        url: String,
        method: HttpMethod = HttpMethod.Get,
        operation: String,
        notFoundResource: String,
        notFoundId: String? = null,
        includeDefaultHeaders: Boolean = true,
        mapStatus: (HttpStatusCode) -> MiruError? = { null },
        configure: HttpRequestBuilder.() -> Unit = {},
    ): Either<MiruError, String> =
        either {
            val response =
                executeRequest(
                    url = url,
                    method = method,
                    operation = operation,
                    notFoundResource = notFoundResource,
                    notFoundId = notFoundId,
                    includeDefaultHeaders = includeDefaultHeaders,
                    mapStatus = mapStatus,
                    configure = configure,
                ).bind()
            readBodyText(response, operation).bind()
        }

    /** Executes an HTTP request and decodes the JSON response body into [T]. */
    suspend inline fun <reified T> executeJson(
        url: String,
        method: HttpMethod = HttpMethod.Get,
        operation: String,
        notFoundResource: String,
        notFoundId: String? = null,
        includeDefaultHeaders: Boolean = true,
        noinline mapStatus: (HttpStatusCode) -> MiruError? = { null },
        noinline configure: HttpRequestBuilder.() -> Unit = {},
    ): Either<MiruError, T> =
        either {
            val bodyText =
                executeText(
                    url = url,
                    method = method,
                    operation = operation,
                    notFoundResource = notFoundResource,
                    notFoundId = notFoundId,
                    includeDefaultHeaders = includeDefaultHeaders,
                    mapStatus = mapStatus,
                    configure = configure,
                ).bind()
            decodeJson<T>(bodyText, operation).bind()
        }

    inline fun <reified T> decodeJson(
        bodyText: String,
        operation: String,
    ): Either<MiruError, T> =
        Either
            .catch { json.decodeFromString<T>(bodyText) }
            .mapLeft { err ->
                val prefix = if (err is SerializationException) "Invalid JSON" else "Malformed payload"
                MiruError.UpstreamUnavailable(
                    provider = provider,
                    message = "$prefix from $displayName during $operation: ${sanitizeMessage(err.message)}",
                    cause = null,
                    reason = UpstreamFailureReason.INVALID_RESPONSE,
                )
            }

    private sealed interface StreamingAttemptResult<out T> {
        data class Done<T>(
            val value: Either<MiruError, T>,
        ) : StreamingAttemptResult<T>

        data class Retry(
            val delayMs: Long,
            val recordGlobalCooldown: Boolean,
        ) : StreamingAttemptResult<Nothing>
    }

    /**
     * Executes a streaming `prepareRequest().execute { ... }` call after validating [url] against
     * [allowedOrigins], honoring configured `429 Retry-After` retries (and any optional
     * [onRetryableResponse] hook returning a retry delay in ms), and passing the raw [HttpResponse]
     * to [onResponse]. Response bodies for retried statuses are cancelled before sleeping so
     * connections are released immediately without buffering oversized payloads.
     */
    suspend fun <T> executeStreamingRaw(
        url: String,
        method: HttpMethod = HttpMethod.Get,
        operation: String,
        notFoundResource: String = operation,
        notFoundId: String? = null,
        includeDefaultHeaders: Boolean = true,
        mapStatus: (HttpStatusCode) -> MiruError? = { null },
        onRateLimitWait: (Long) -> Unit = {},
        onRetryableResponse: (suspend (HttpResponse, Int) -> Long?)? = null,
        onResponse: suspend (HttpResponse) -> Either<MiruError, T>,
        configure: HttpRequestBuilder.() -> Unit = {},
    ): Either<MiruError, T> {
        var rateLimitAttempt = 0
        var customRetryAttempt = 0
        while (true) {
            awaitRateLimitCooldown()
            val validatedUrl =
                ensureHttpOriginAllowed(
                    rawUrl = url,
                    allowedOrigins = allowedOrigins,
                    provider = provider,
                    operation = operation,
                    sanitizeMessage = sanitizeMessage,
                ).fold(ifLeft = { return it.left() }, ifRight = { it })

            val outcome =
                Either
                    .catch {
                        httpClient
                            .prepareRequest(validatedUrl) {
                                this.method = method
                                if (includeDefaultHeaders) {
                                    applyDefaultHeaders()
                                }
                                configure()
                            }.execute { response ->
                                if (response.status == HttpStatusCode.TooManyRequests && rateLimitAttempt < maxRateLimitRetries) {
                                    val delayMs = computeRateLimitDelayMs(response.headers[HttpHeaders.RetryAfter], rateLimitAttempt)
                                    cancelResponseBodyQuietly(response)
                                    StreamingAttemptResult.Retry(delayMs = delayMs, recordGlobalCooldown = true)
                                } else {
                                    val customDelayMs = onRetryableResponse?.invoke(response, customRetryAttempt)
                                    if (customDelayMs != null) {
                                        cancelResponseBodyQuietly(response)
                                        StreamingAttemptResult.Retry(delayMs = customDelayMs, recordGlobalCooldown = false)
                                    } else {
                                        StreamingAttemptResult.Done(onResponse(response))
                                    }
                                }
                            }
                    }.fold(
                        ifLeft = { err ->
                            return mapTransportError(err, operation, notFoundResource, notFoundId, mapStatus).left()
                        },
                        ifRight = { it },
                    )

            when (outcome) {
                is StreamingAttemptResult.Done -> return outcome.value
                is StreamingAttemptResult.Retry -> {
                    if (outcome.recordGlobalCooldown) {
                        recordRateLimitCooldown(outcome.delayMs)
                        onRateLimitWait(outcome.delayMs)
                        rateLimitAttempt++
                        logger.debug(
                            "{} rate-limited {} (HTTP 429); retrying attempt {}/{} after {}ms",
                            displayName,
                            operation,
                            rateLimitAttempt,
                            maxRateLimitRetries,
                            outcome.delayMs,
                        )
                    } else {
                        customRetryAttempt++
                        logger.debug(
                            "{} requested retry for {}; retrying attempt {} after {}ms",
                            displayName,
                            operation,
                            customRetryAttempt,
                            outcome.delayMs,
                        )
                    }
                    sleepMs(outcome.delayMs)
                }
            }
        }
    }

    private suspend fun cancelResponseBodyQuietly(response: HttpResponse) {
        Either.catch { response.bodyAsChannel().cancel(null) }.fold(ifLeft = {}, ifRight = {})
    }

    /** Executes a streaming request and maps non-2xx responses automatically before invoking [onResponse]. */
    suspend fun <T> executeStreaming(
        url: String,
        method: HttpMethod = HttpMethod.Get,
        operation: String,
        notFoundResource: String,
        notFoundId: String? = null,
        includeDefaultHeaders: Boolean = true,
        mapStatus: (HttpStatusCode) -> MiruError? = { null },
        onResponse: suspend (HttpResponse) -> Either<MiruError, T>,
        configure: HttpRequestBuilder.() -> Unit = {},
    ): Either<MiruError, T> =
        executeStreamingRaw(
            url = url,
            method = method,
            operation = operation,
            notFoundResource = notFoundResource,
            notFoundId = notFoundId,
            includeDefaultHeaders = includeDefaultHeaders,
            mapStatus = mapStatus,
            onResponse = { response ->
                if (response.status.isSuccess()) {
                    onResponse(response)
                } else {
                    val mapped =
                        mapStatus(response.status)
                            ?: mapStatusError(response.status, operation, notFoundResource, notFoundId)
                    mapped.left()
                }
            },
            configure = configure,
        )

    private companion object {
        fun isTimeoutThrowable(error: Throwable): Boolean {
            var current: Throwable? = error
            while (current != null) {
                val isTimeout =
                    when (current) {
                        is HttpRequestTimeoutException,
                        is ConnectTimeoutException,
                        is SocketTimeoutException,
                        is java.net.SocketTimeoutException,
                        is java.net.http.HttpTimeoutException,
                        -> true
                        else -> false
                    }
                if (isTimeout) return true
                current = current.cause
            }
            return false
        }
    }
}
