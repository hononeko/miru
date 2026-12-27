package app.hononeko.miru.integration.http

import app.hononeko.miru.adapter.MediaServerUrlSafety
import app.hononeko.miru.adapter.http.ServerOrigin
import app.hononeko.miru.adapter.http.ServerOriginGuard
import app.hononeko.miru.adapter.http.ServerOriginViolationException
import app.hononeko.miru.adapter.http.createHardenedMediaServerHttpClient
import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.artwork.SystemDnsResolver
import app.hononeko.miru.domain.UrlRedactor
import app.hononeko.miru.domain.error.MiruError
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
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.HttpStatement
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter

private const val HTTP_REDIRECT_MIN = 300
private const val HTTP_REDIRECT_MAX = 399
private const val MILLIS_PER_SECOND = 1_000L
private val URL_SUBSTRING_REGEX = Regex("""https?://[^\s"'<>]+""", RegexOption.IGNORE_CASE)

/**
 * Timeout and `429 Retry-After` backoff policy for hardened outbound external integration clients.
 */
data class ExternalIntegrationHttpClientConfig(
    val connectTimeoutMs: Long = DEFAULT_CONNECT_TIMEOUT_MS,
    val requestTimeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS,
    val maxRateLimitRetries: Int = DEFAULT_MAX_RATE_LIMIT_RETRIES,
    val defaultRetryAfterMs: Long = DEFAULT_RETRY_AFTER_MS,
    val minRetryAfterMs: Long = DEFAULT_MIN_RETRY_AFTER_MS,
    val maxRetryAfterMs: Long = DEFAULT_MAX_RETRY_AFTER_MS,
) {
    init {
        require(connectTimeoutMs > 0L) { "connectTimeoutMs must be > 0" }
        require(requestTimeoutMs > 0L) { "requestTimeoutMs must be > 0" }
        require(maxRateLimitRetries >= 0) { "maxRateLimitRetries must be >= 0" }
        require(minRetryAfterMs >= 0L) { "minRetryAfterMs must be >= 0" }
        require(maxRetryAfterMs >= minRetryAfterMs) { "maxRetryAfterMs must be >= minRetryAfterMs" }
        require(defaultRetryAfterMs in minRetryAfterMs..maxRetryAfterMs) {
            "defaultRetryAfterMs must be within minRetryAfterMs..maxRetryAfterMs"
        }
    }

    companion object {
        const val DEFAULT_CONNECT_TIMEOUT_MS = 10_000L
        const val DEFAULT_REQUEST_TIMEOUT_MS = 15_000L
        const val DEFAULT_MAX_RATE_LIMIT_RETRIES = 3
        const val DEFAULT_RETRY_AFTER_MS = 5_000L
        const val DEFAULT_MIN_RETRY_AFTER_MS = 1_000L
        const val DEFAULT_MAX_RETRY_AFTER_MS = 60_000L
    }
}

/**
 * Hardened outbound HTTP client wrapper shared across non-media-server external API integrations
 * (ADR-003). Enforces:
 * - SSRF base-URL validation ([MediaServerUrlSafety])
 * - Strict `(scheme, host, port)` origin pinning & cookie stripping ([ServerOriginGuard])
 * - Redirect blocking (`Redirect.NEVER` + `followRedirects = false` + explicit 3xx rejection)
 * - Bounded timeouts, `429 Retry-After` backoff, and secret/URL redaction on error paths
 */
class ExternalIntegrationHttpClient internal constructor(
    val provider: String,
    val normalizedBaseUrl: String,
    val origin: ServerOrigin,
    val httpClient: HttpClient,
    private val config: ExternalIntegrationHttpClientConfig = ExternalIntegrationHttpClientConfig(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val delayFn: suspend (Long) -> Unit = { ms -> delay(ms) },
) : AutoCloseable {
    /**
     * Resolves a relative API path onto [normalizedBaseUrl], rejecting scheme/host overrides or
     * control characters so requests stay pinned to [origin].
     */
    fun buildUrl(relativePath: String): Either<MiruError.ValidationError, String> {
        val trimmed = relativePath.trim()
        val hasSchemeOverride =
            trimmed.startsWith("//") ||
                trimmed.startsWith("http://", ignoreCase = true) ||
                trimmed.startsWith("https://", ignoreCase = true)
        val hasDisallowedChars = trimmed.any { it.isISOControl() || it.isWhitespace() }
        if (trimmed.isEmpty() || hasSchemeOverride || hasDisallowedChars) {
            return MiruError
                .ValidationError(
                    message = "Invalid relative API path for $provider",
                    fieldErrors = mapOf("path" to "must be a non-blank relative path without whitespace or host overrides"),
                ).left()
        }
        val normalizedPath = if (trimmed.startsWith('/')) trimmed else "/$trimmed"
        return "$normalizedBaseUrl$normalizedPath".right()
    }

    /**
     * Executes an outbound HTTP call with strict redirect rejection, origin-violation mapping,
     * bounded HTTP `429 Retry-After` retries, and sanitized error messages.
     */
    suspend fun executeWithRateLimitBackoff(
        secretsToRedact: Collection<String> = emptyList(),
        onRateLimitWait: (Long) -> Unit = {},
        block: suspend (HttpClient) -> HttpResponse,
    ): Either<MiruError, HttpResponse> {
        var attempt = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val response =
                try {
                    block(httpClient)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ServerOriginViolationException) {
                    return MiruError
                        .UpstreamUnavailable(
                            provider = provider,
                            message = "Blocked outbound request to untrusted origin for $provider",
                            cause = e,
                            reason = UpstreamFailureReason.CLIENT_ERROR,
                        ).left()
                } catch (e: Exception) {
                    val sanitized = sanitizeErrorMessage(e.message ?: e::class.simpleName, secretsToRedact)
                    return MiruError
                        .UpstreamUnavailable(
                            provider = provider,
                            message = "Failed to reach $provider: $sanitized",
                            cause = e,
                            reason = if (isTimeoutThrowable(e)) UpstreamFailureReason.TIMEOUT else UpstreamFailureReason.NETWORK_ERROR,
                        ).left()
                }

            val status = response.status.value
            if (status in HTTP_REDIRECT_MIN..HTTP_REDIRECT_MAX) {
                return MiruError
                    .UpstreamUnavailable(
                        provider = provider,
                        message = "Unexpected redirect (HTTP $status) from $provider; redirects are disabled",
                        reason = UpstreamFailureReason.INVALID_RESPONSE,
                        httpStatusCode = status,
                    ).left()
            }

            if (response.status == HttpStatusCode.TooManyRequests) {
                if (attempt >= config.maxRateLimitRetries) {
                    return MiruError
                        .UpstreamUnavailable(
                            provider = provider,
                            message = "$provider rate limit (HTTP 429) persisted after ${config.maxRateLimitRetries} retries",
                            reason = UpstreamFailureReason.RATE_LIMITED,
                            httpStatusCode = HttpStatusCode.TooManyRequests.value,
                        ).left()
                }
                val retryAfterMs =
                    parseRetryAfterMs(
                        headerValue = response.headers[HttpHeaders.RetryAfter],
                        nowMs = clock(),
                        defaultMs = config.defaultRetryAfterMs,
                        minMs = config.minRetryAfterMs,
                        maxMs = config.maxRetryAfterMs,
                    )
                onRateLimitWait(retryAfterMs)
                delayFn(retryAfterMs)
                attempt += 1
                continue
            }

            return response.right()
        }
    }

    private sealed interface StreamingAttemptOutcome<out T> {
        data class Done<T>(
            val result: Either<MiruError, T>,
        ) : StreamingAttemptOutcome<T>

        data class RateLimited(
            val retryAfterHeader: String?,
        ) : StreamingAttemptOutcome<Nothing>
    }

    /**
     * Executes a streaming outbound HTTP call (via `prepareGet`/`preparePost`) with strict redirect
     * rejection, origin-violation mapping, bounded HTTP `429 Retry-After` retries, and sanitized
     * error messages, passing the live unbuffered [HttpResponse] to [onResponse] so callers can
     * enforce streaming body byte caps before buffering payloads in memory.
     */
    suspend fun <T> executeStreamingWithRateLimitBackoff(
        secretsToRedact: Collection<String> = emptyList(),
        onRateLimitWait: (Long) -> Unit = {},
        prepareRequest: suspend (HttpClient) -> HttpStatement,
        onResponse: suspend (HttpResponse) -> Either<MiruError, T>,
    ): Either<MiruError, T> {
        var attempt = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val outcome =
                try {
                    prepareRequest(httpClient).execute { response ->
                        val status = response.status.value
                        when {
                            status in HTTP_REDIRECT_MIN..HTTP_REDIRECT_MAX ->
                                StreamingAttemptOutcome.Done(
                                    MiruError
                                        .UpstreamUnavailable(
                                            provider = provider,
                                            message = "Unexpected redirect (HTTP $status) from $provider; redirects are disabled",
                                            reason = UpstreamFailureReason.INVALID_RESPONSE,
                                            httpStatusCode = status,
                                        ).left(),
                                )

                            response.status == HttpStatusCode.TooManyRequests ->
                                StreamingAttemptOutcome.RateLimited(response.headers[HttpHeaders.RetryAfter])

                            else ->
                                StreamingAttemptOutcome.Done(onResponse(response))
                        }
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: ServerOriginViolationException) {
                    return MiruError
                        .UpstreamUnavailable(
                            provider = provider,
                            message = "Blocked outbound request to untrusted origin for $provider",
                            cause = e,
                            reason = UpstreamFailureReason.CLIENT_ERROR,
                        ).left()
                } catch (e: Exception) {
                    val sanitized = sanitizeErrorMessage(e.message ?: e::class.simpleName, secretsToRedact)
                    return MiruError
                        .UpstreamUnavailable(
                            provider = provider,
                            message = "Failed to reach $provider: $sanitized",
                            cause = e,
                            reason = if (isTimeoutThrowable(e)) UpstreamFailureReason.TIMEOUT else UpstreamFailureReason.NETWORK_ERROR,
                        ).left()
                }

            when (outcome) {
                is StreamingAttemptOutcome.Done -> return outcome.result
                is StreamingAttemptOutcome.RateLimited -> {
                    if (attempt >= config.maxRateLimitRetries) {
                        return MiruError
                            .UpstreamUnavailable(
                                provider = provider,
                                message = "$provider rate limit (HTTP 429) persisted after ${config.maxRateLimitRetries} retries",
                                reason = UpstreamFailureReason.RATE_LIMITED,
                                httpStatusCode = HttpStatusCode.TooManyRequests.value,
                            ).left()
                    }
                    val retryAfterMs =
                        parseRetryAfterMs(
                            headerValue = outcome.retryAfterHeader,
                            nowMs = clock(),
                            defaultMs = config.defaultRetryAfterMs,
                            minMs = config.minRetryAfterMs,
                            maxMs = config.maxRetryAfterMs,
                        )
                    onRateLimitWait(retryAfterMs)
                    delayFn(retryAfterMs)
                    attempt += 1
                }
            }
        }
    }

    override fun close() {
        httpClient.close()
    }

    companion object {
        fun create(
            provider: String,
            rawBaseUrl: String,
            engine: HttpClientEngine? = null,
            dnsResolver: DnsResolver = SystemDnsResolver,
            validateSsrfDns: Boolean = true,
            config: ExternalIntegrationHttpClientConfig = ExternalIntegrationHttpClientConfig(),
            clock: () -> Long = System::currentTimeMillis,
            delayFn: suspend (Long) -> Unit = { ms -> delay(ms) },
        ): Either<MiruError, ExternalIntegrationHttpClient> =
            either {
                val normalizedUrl =
                    if (validateSsrfDns) {
                        MediaServerUrlSafety
                            .validateAndResolveBaseUrl(
                                rawUrl = rawBaseUrl,
                                fieldName = "baseUrl",
                                provider = provider,
                                dnsResolver = dnsResolver,
                            ).bind()
                    } else {
                        MediaServerUrlSafety
                            .validateBaseUrlSyntax(
                                rawUrl = rawBaseUrl,
                                fieldName = "baseUrl",
                            ).bind()
                    }

                val origin =
                    ServerOrigin.fromHttpUrl(normalizedUrl)
                        ?: raise(
                            MiruError.ValidationError(
                                message = "Invalid $provider base URL origin",
                                fieldErrors = mapOf("baseUrl" to "invalid origin"),
                            ),
                        )

                val client =
                    createHardenedMediaServerHttpClient(
                        engine = engine,
                        connectTimeoutMs = config.connectTimeoutMs,
                    ) {
                        expectSuccess = false
                        followRedirects = false
                        install(HttpTimeout) {
                            connectTimeoutMillis = config.connectTimeoutMs
                            requestTimeoutMillis = config.requestTimeoutMs
                            socketTimeoutMillis = config.requestTimeoutMs
                        }
                        install(ServerOriginGuard) {
                            allowedOrigins = setOf(origin)
                            allowCookies = false
                        }
                    }

                ExternalIntegrationHttpClient(
                    provider = provider,
                    normalizedBaseUrl = normalizedUrl,
                    origin = origin,
                    httpClient = client,
                    config = config,
                    clock = clock,
                    delayFn = delayFn,
                )
            }

        /**
         * Parses an HTTP `Retry-After` header (delta-seconds or RFC 1123 date) and clamps the
         * resulting delay to `[minMs, maxMs]`.
         */
        fun parseRetryAfterMs(
            headerValue: String?,
            nowMs: Long,
            defaultMs: Long = ExternalIntegrationHttpClientConfig.DEFAULT_RETRY_AFTER_MS,
            minMs: Long = ExternalIntegrationHttpClientConfig.DEFAULT_MIN_RETRY_AFTER_MS,
            maxMs: Long = ExternalIntegrationHttpClientConfig.DEFAULT_MAX_RETRY_AFTER_MS,
        ): Long {
            val trimmed = headerValue?.trim()?.takeIf { it.isNotEmpty() } ?: return defaultMs
            trimmed.toLongOrNull()?.let { seconds ->
                val rawMs =
                    if (seconds > Long.MAX_VALUE / MILLIS_PER_SECOND) {
                        maxMs
                    } else {
                        seconds * MILLIS_PER_SECOND
                    }
                return rawMs.coerceIn(minMs, maxMs)
            }
            val parsedDateMs =
                Either
                    .catch {
                        ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
                    }.getOrNull()
            return if (parsedDateMs != null) {
                (parsedDateMs - nowMs).coerceIn(minMs, maxMs)
            } else {
                defaultMs
            }
        }

        /**
         * Redacts URL credentials/query parameters via [UrlRedactor] and strips any supplied secret
         * values from an error string before surfacing or logging it.
         */
        fun sanitizeErrorMessage(
            raw: String?,
            secretsToRedact: Collection<String> = emptyList(),
        ): String {
            if (raw.isNullOrBlank()) return "unexpected error"
            var sanitized = URL_SUBSTRING_REGEX.replace(raw) { match -> UrlRedactor.redactUrl(match.value) }
            for (secret in secretsToRedact) {
                if (secret.isNotBlank()) {
                    sanitized = sanitized.replace(secret, "***")
                }
            }
            return sanitized
        }

        private fun isTimeoutThrowable(error: Throwable): Boolean {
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
