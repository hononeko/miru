package app.hononeko.miru.adapter.dispatcharr

import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.MediaServerProviderCatalog
import app.hononeko.miru.adapter.ServerCredentials
import app.hononeko.miru.adapter.http.DEFAULT_SHARED_CONNECT_TIMEOUT_MS
import app.hononeko.miru.adapter.http.MAX_UPSTREAM_ARTWORK_BYTES
import app.hononeko.miru.adapter.http.ServerOrigin
import app.hononeko.miru.adapter.http.ServerOriginGuard
import app.hononeko.miru.adapter.http.createHardenedMediaServerHttpClient
import app.hononeko.miru.adapter.http.readBoundedArtworkBytes
import app.hononeko.miru.adapter.http.validateHttpOriginBeforeCredentials
import app.hononeko.miru.domain.UrlRedactor
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.prepareGet
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val DEFAULT_DISPATCHARR_REQUEST_TIMEOUT_MS = 15_000L
private const val DISPATCHARR_API_KEY_HEADER = "X-API-Key"
private const val BEARER_PREFIX = "Bearer "
private val BEARER_TOKEN_REGEX = Regex("""(?i)\bBearer\s+\S+""")
private val API_KEY_HEADER_REGEX = Regex("""(?i)\bX-API-Key\s*:\s*\S+""")
private val JSON_SECRET_FIELD_REGEX =
    Regex("""(?i)("(?:access|refresh|token|password|api_key|apiKey)"\s*:\s*")[^"]*(")""")

internal fun dispatcharrAllowedOrigins(baseUrl: String): Set<ServerOrigin> =
    ServerOrigin.fromHttpUrl(baseUrl)?.let(::setOf).orEmpty()

/** Creates a hardened Ktor [HttpClient] for Dispatcharr REST & logo calls (no redirects, origin-pinned). */
fun createDispatcharrHttpClient(
    engine: HttpClientEngine? = null,
    requestTimeoutMs: Long = DEFAULT_DISPATCHARR_REQUEST_TIMEOUT_MS,
    allowedOrigins: Set<ServerOrigin>? = null,
): HttpClient =
    createHardenedMediaServerHttpClient(engine = engine, connectTimeoutMs = DEFAULT_SHARED_CONNECT_TIMEOUT_MS) {
        followRedirects = false
        install(HttpTimeout) {
            requestTimeoutMillis = requestTimeoutMs
            connectTimeoutMillis = DEFAULT_SHARED_CONNECT_TIMEOUT_MS
            socketTimeoutMillis = requestTimeoutMs
        }
        if (allowedOrigins != null) {
            install(ServerOriginGuard) {
                this.allowedOrigins = allowedOrigins
            }
        }
    }

/**
 * Manages Dispatcharr authentication across both Personal API Key (`X-API-Key`) and JWT
 * (`POST /api/accounts/token/` + `POST /api/accounts/token/refresh/` with single-retry `401`
 * refresh/re-login under a [Mutex] generation counter).
 */
class DispatcharrAuthSession(
    baseUrl: String,
    val credentials: ServerCredentials,
    private val httpClient: HttpClient,
) {
    val normalizedBaseUrl: String = baseUrl.trim().trimEnd('/')
    private val allowedOrigins: Set<ServerOrigin> = dispatcharrAllowedOrigins(normalizedBaseUrl)
    private val authMutex = Mutex()
    private var nextGeneration: Long = 0L

    private data class JwtSessionState(
        val accessToken: String,
        val refreshToken: String?,
        val generation: Long,
    )

    @Volatile
    private var jwtState: JwtSessionState? = null

    suspend fun getJson(
        path: String,
        resourceHint: String = path,
    ): Either<MiruError, String> =
        executeAuthenticated(path = path, resourceHint = resourceHint) { url, authHeader ->
            httpClient.get(url) {
                header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                applyAuthHeader(authHeader)
            }
        }.fold(
            ifLeft = { it.left() },
            ifRight = { response -> parseTextResponse(response, resourceHint) },
        )

    suspend fun postJson(
        path: String,
        jsonBody: String,
        resourceHint: String = path,
    ): Either<MiruError, String> =
        executeAuthenticated(path = path, resourceHint = resourceHint) { url, authHeader ->
            httpClient.post(url) {
                contentType(ContentType.Application.Json)
                header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                applyAuthHeader(authHeader)
                setBody(jsonBody)
            }
        }.fold(
            ifLeft = { it.left() },
            ifRight = { response -> parseTextResponse(response, resourceHint) },
        )

    private sealed interface StreamingAttempt<out T> {
        data class Completed<T>(
            val result: Either<MiruError, T>,
        ) : StreamingAttempt<T>

        data object Unauthorized : StreamingAttempt<Nothing>
    }

    suspend fun getBytes(
        path: String,
        resourceHint: String = path,
    ): Either<MiruError, ArtworkData> {
        val url = buildValidatedUrl(path).fold(ifLeft = { return it.left() }, ifRight = { it })
        return when (val creds = credentials) {
            is ServerCredentials.Token -> {
                val authHeader = DISPATCHARR_API_KEY_HEADER to creds.token
                Either
                    .catch {
                        httpClient
                            .prepareGet(url) {
                                applyAuthHeader(authHeader)
                            }.execute { response ->
                                parseArtworkResponse(response, resourceHint)
                            }
                    }.fold(
                        ifLeft = { e -> transportError(resourceHint, e).left() },
                        ifRight = { it },
                    )
            }

            is ServerCredentials.UsernamePassword ->
                executeStreamingJwtWithRetry(url = url, creds = creds, resourceHint = resourceHint)
        }
    }

    /** Best-effort unauthenticated JSON GET (used for `/api/core/version/` after health auth passes). */
    suspend fun getPublicJson(path: String): Either<MiruError, String> {
        val url = buildValidatedUrl(path).fold(ifLeft = { return it.left() }, ifRight = { it })
        val response =
            Either
                .catch {
                    httpClient.get(url) {
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                    }
                }.fold(
                    ifLeft = { e -> return transportError(path, e).left() },
                    ifRight = { it },
                )
        return parseTextResponse(response, path)
    }

    fun sanitize(text: String): String {
        val extraSecrets =
            buildList {
                when (val creds = credentials) {
                    is ServerCredentials.Token -> creds.token.takeIf { it.isNotEmpty() }?.let(::add)
                    is ServerCredentials.UsernamePassword -> creds.password.takeIf { it.isNotEmpty() }?.let(::add)
                }
                jwtState?.accessToken?.takeIf { it.isNotEmpty() }?.let(::add)
                jwtState?.refreshToken?.takeIf { it.isNotEmpty() }?.let(::add)
            }
        val redactedBearer = BEARER_TOKEN_REGEX.replace(text, "Bearer [REDACTED]")
        val redactedKey = API_KEY_HEADER_REGEX.replace(redactedBearer, "$DISPATCHARR_API_KEY_HEADER: [REDACTED]")
        val redactedJson = JSON_SECRET_FIELD_REGEX.replace(redactedKey, "$1[REDACTED]$2")
        return UrlRedactor.sanitizeErrorText(redactedJson, extraSecrets)
    }

    private suspend fun executeAuthenticated(
        path: String,
        resourceHint: String,
        send: suspend (url: String, authHeader: Pair<String, String>) -> HttpResponse,
    ): Either<MiruError, HttpResponse> {
        val url = buildValidatedUrl(path).fold(ifLeft = { return it.left() }, ifRight = { it })
        return when (val creds = credentials) {
            is ServerCredentials.Token -> {
                val authHeader = DISPATCHARR_API_KEY_HEADER to creds.token
                Either
                    .catch { send(url, authHeader) }
                    .fold(
                        ifLeft = { e -> transportError(resourceHint, e).left() },
                        ifRight = { it.right() },
                    )
            }

            is ServerCredentials.UsernamePassword -> executeJwtWithRetry(url, creds, resourceHint, send)
        }
    }

    private suspend fun executeJwtWithRetry(
        url: String,
        creds: ServerCredentials.UsernamePassword,
        resourceHint: String,
        send: suspend (url: String, authHeader: Pair<String, String>) -> HttpResponse,
    ): Either<MiruError, HttpResponse> {
        val initial =
            currentJwtState(creds).fold(
                ifLeft = { return it.left() },
                ifRight = { it },
            )
        val firstResponse =
            Either
                .catch { send(url, HttpHeaders.Authorization to "$BEARER_PREFIX${initial.accessToken}") }
                .fold(
                    ifLeft = { e -> return transportError(resourceHint, e).left() },
                    ifRight = { it },
                )
        if (firstResponse.status != HttpStatusCode.Unauthorized) {
            return firstResponse.right()
        }

        val refreshed =
            refreshOrReloginLocked(creds, failedState = initial).fold(
                ifLeft = { return it.left() },
                ifRight = { it },
            )
        val retryResponse =
            Either
                .catch { send(url, HttpHeaders.Authorization to "$BEARER_PREFIX${refreshed.accessToken}") }
                .fold(
                    ifLeft = { e -> return transportError(resourceHint, e).left() },
                    ifRight = { it },
                )
        if (retryResponse.status == HttpStatusCode.Unauthorized) {
            invalidateJwt(refreshed.accessToken)
        }
        return retryResponse.right()
    }

    private suspend fun executeStreamingJwtWithRetry(
        url: String,
        creds: ServerCredentials.UsernamePassword,
        resourceHint: String,
    ): Either<MiruError, ArtworkData> {
        val initial =
            currentJwtState(creds).fold(
                ifLeft = { return it.left() },
                ifRight = { it },
            )
        val firstAttempt =
            Either
                .catch {
                    httpClient
                        .prepareGet(url) {
                            applyAuthHeader(HttpHeaders.Authorization to "$BEARER_PREFIX${initial.accessToken}")
                        }.execute { response ->
                            if (response.status == HttpStatusCode.Unauthorized) {
                                StreamingAttempt.Unauthorized
                            } else {
                                StreamingAttempt.Completed(parseArtworkResponse(response, resourceHint))
                            }
                        }
                }.fold(
                    ifLeft = { e -> return transportError(resourceHint, e).left() },
                    ifRight = { it },
                )
        when (firstAttempt) {
            is StreamingAttempt.Completed -> return firstAttempt.result
            StreamingAttempt.Unauthorized -> Unit
        }

        val refreshed =
            refreshOrReloginLocked(creds, failedState = initial).fold(
                ifLeft = { return it.left() },
                ifRight = { it },
            )
        val retryAttempt =
            Either
                .catch {
                    httpClient
                        .prepareGet(url) {
                            applyAuthHeader(HttpHeaders.Authorization to "$BEARER_PREFIX${refreshed.accessToken}")
                        }.execute { response ->
                            val unauthorized = response.status == HttpStatusCode.Unauthorized
                            val parsed = parseArtworkResponse(response, resourceHint)
                            unauthorized to parsed
                        }
                }.fold(
                    ifLeft = { e -> return transportError(resourceHint, e).left() },
                    ifRight = { it },
                )
        if (retryAttempt.first) {
            invalidateJwt(refreshed.accessToken)
        }
        return retryAttempt.second
    }

    private suspend fun currentJwtState(creds: ServerCredentials.UsernamePassword): Either<MiruError, JwtSessionState> {
        jwtState?.let { return it.right() }
        return loginLocked(creds, failedGeneration = null)
    }

    private suspend fun refreshOrReloginLocked(
        creds: ServerCredentials.UsernamePassword,
        failedState: JwtSessionState,
    ): Either<MiruError, JwtSessionState> =
        authMutex.withLock {
            val current = jwtState
            if (current != null && current.generation > failedState.generation) {
                return current.right()
            }
            val refreshToken = current?.refreshToken ?: failedState.refreshToken
            if (!refreshToken.isNullOrBlank()) {
                val refreshed = tryRefreshToken(refreshToken)
                if (refreshed != null) {
                    val next =
                        JwtSessionState(
                            accessToken = refreshed.access,
                            refreshToken = refreshed.refresh?.takeIf { it.isNotBlank() } ?: refreshToken,
                            generation = ++nextGeneration,
                        )
                    jwtState = next
                    return next.right()
                }
            }
            loginInternalLocked(creds)
        }

    private suspend fun tryRefreshToken(refreshToken: String): DispatcharrTokenRefreshResponseDto? {
        val url = buildValidatedUrl("/api/accounts/token/refresh/").getOrNull() ?: return null
        val payload = DispatcharrJson.encodeToString(DispatcharrTokenRefreshRequestDto(refresh = refreshToken))
        val response =
            Either
                .catch {
                    httpClient.post(url) {
                        contentType(ContentType.Application.Json)
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                        setBody(payload)
                    }
                }.getOrNull()
                ?: return null
        if (!response.status.isSuccess()) return null
        val body = Either.catch { response.bodyAsText() }.getOrNull() ?: return null
        val parsed = Either.catch { DispatcharrJson.decodeFromString<DispatcharrTokenRefreshResponseDto>(body) }.getOrNull()
        return parsed?.takeIf { it.access.isNotBlank() }
    }

    private suspend fun loginLocked(
        creds: ServerCredentials.UsernamePassword,
        failedGeneration: Long?,
    ): Either<MiruError, JwtSessionState> =
        authMutex.withLock {
            val existing = jwtState
            if (existing != null && (failedGeneration == null || existing.generation > failedGeneration)) {
                return existing.right()
            }
            loginInternalLocked(creds)
        }

    private suspend fun loginInternalLocked(creds: ServerCredentials.UsernamePassword): Either<MiruError, JwtSessionState> {
        val url =
            buildValidatedUrl("/api/accounts/token/").fold(
                ifLeft = { return it.left() },
                ifRight = { it },
            )
        val payload = DispatcharrJson.encodeToString(DispatcharrTokenRequestDto(username = creds.username, password = creds.password))
        val response =
            Either
                .catch {
                    httpClient.post(url) {
                        contentType(ContentType.Application.Json)
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                        setBody(payload)
                    }
                }.fold(
                    ifLeft = { e -> return transportError("/api/accounts/token/", e).left() },
                    ifRight = { it },
                )

        if (response.status == HttpStatusCode.Unauthorized || response.status == HttpStatusCode.Forbidden) {
            jwtState = null
            return MiruError
                .UpstreamAuthError(
                    provider = PROVIDER_NAME,
                    message = "Dispatcharr rejected the provided credentials (HTTP ${response.status.value}).",
                ).left()
        }
        if (response.status == HttpStatusCode.TooManyRequests) {
            return MiruError
                .UpstreamUnavailable(
                    provider = PROVIDER_NAME,
                    message = "Dispatcharr rate-limited authentication requests (HTTP 429).",
                ).left()
        }
        if (!response.status.isSuccess()) {
            return MiruError
                .UpstreamUnavailable(
                    provider = PROVIDER_NAME,
                    message = "Dispatcharr login returned HTTP ${response.status.value}.",
                ).left()
        }

        val body =
            Either.catch { response.bodyAsText() }.fold(
                ifLeft = { e -> return transportError("/api/accounts/token/", e).left() },
                ifRight = { it },
            )
        val parsed =
            Either.catch { DispatcharrJson.decodeFromString<DispatcharrTokenPairResponseDto>(body) }.fold(
                ifLeft = {
                    return MiruError
                        .UpstreamUnavailable(
                            provider = PROVIDER_NAME,
                            message = "Failed to decode Dispatcharr JWT token response.",
                        ).left()
                },
                ifRight = { it },
            )
        if (parsed.access.isBlank()) {
            return MiruError
                .UpstreamAuthError(
                    provider = PROVIDER_NAME,
                    message = "Dispatcharr login response did not include an access token.",
                ).left()
        }
        val next =
            JwtSessionState(
                accessToken = parsed.access,
                refreshToken = parsed.refresh?.takeIf { it.isNotBlank() },
                generation = ++nextGeneration,
            )
        jwtState = next
        return next.right()
    }

    private suspend fun invalidateJwt(failedAccess: String) {
        authMutex.withLock {
            if (jwtState?.accessToken == failedAccess) {
                jwtState = null
            }
        }
    }

    private fun buildValidatedUrl(path: String): Either<MiruError, String> {
        val url = "$normalizedBaseUrl/${path.trimStart('/')}"
        validateHttpOriginBeforeCredentials(url, allowedOrigins)?.let { violation ->
            return MiruError
                .UpstreamUnavailable(provider = PROVIDER_NAME, message = sanitize(violation.message.orEmpty()))
                .left()
        }
        return url.right()
    }

    private suspend fun parseTextResponse(
        response: HttpResponse,
        resourceHint: String,
    ): Either<MiruError, String> {
        mapHttpError(response.status, resourceHint)?.let { return it.left() }
        return Either
            .catch { response.bodyAsText() }
            .mapLeft { e -> transportError(resourceHint, e) }
    }

    private suspend fun parseArtworkResponse(
        response: HttpResponse,
        resourceHint: String,
    ): Either<MiruError, ArtworkData> {
        mapHttpError(response.status, resourceHint)?.let { return it.left() }
        val contentType = response.contentType()
        if (
            contentType != null &&
            !contentType.contentType.equals("image", ignoreCase = true) &&
            !contentType.match(ContentType.Application.OctetStream)
        ) {
            return MiruError
                .UpstreamUnavailable(
                    provider = PROVIDER_NAME,
                    message = "Dispatcharr returned non-image artwork response (${contentType.withoutParameters()})",
                ).left()
        }
        val bytes =
            readBoundedArtworkBytes(
                response = response,
                provider = PROVIDER_NAME,
                maxBytes = MAX_UPSTREAM_ARTWORK_BYTES,
                sanitizeMessage = { sanitize(it.orEmpty()) },
                attachCause = false,
            ).fold(
                ifLeft = { return it.left() },
                ifRight = { it },
            )
        if (bytes.isEmpty()) {
            return MiruError
                .UpstreamUnavailable(
                    provider = PROVIDER_NAME,
                    message = "Dispatcharr returned empty artwork payload for $resourceHint.",
                ).left()
        }
        val resolvedContentType =
            contentType
                ?.takeIf { it.contentType.equals("image", ignoreCase = true) }
                ?.withoutParameters()
                ?.toString()
                ?: "image/png"
        return ArtworkData(bytes = bytes, contentType = resolvedContentType).right()
    }

    private fun mapHttpError(
        status: HttpStatusCode,
        resourceHint: String,
    ): MiruError? =
        when {
            status == HttpStatusCode.Unauthorized || status == HttpStatusCode.Forbidden ->
                MiruError.UpstreamAuthError(
                    provider = PROVIDER_NAME,
                    message = "Dispatcharr rejected authentication or admin access (HTTP ${status.value}).",
                )
            status == HttpStatusCode.NotFound ->
                MiruError.NotFound("Dispatcharr resource", resourceHint)
            status == HttpStatusCode.TooManyRequests ->
                MiruError.UpstreamUnavailable(
                    provider = PROVIDER_NAME,
                    message = "Dispatcharr rate-limited request to $resourceHint (HTTP 429).",
                )
            status.value in REDIRECT_STATUS_MIN..REDIRECT_STATUS_MAX ->
                MiruError.UpstreamUnavailable(
                    provider = PROVIDER_NAME,
                    message = "Dispatcharr returned unexpected redirect (HTTP ${status.value}) for $resourceHint.",
                )
            !status.isSuccess() ->
                MiruError.UpstreamUnavailable(
                    provider = PROVIDER_NAME,
                    message = "Dispatcharr returned HTTP ${status.value} for $resourceHint.",
                )
            else -> null
        }

    private fun transportError(
        resourceHint: String,
        error: Throwable,
    ): MiruError.UpstreamUnavailable {
        val reason = sanitize(error.message ?: error::class.simpleName.orEmpty())
        return MiruError.UpstreamUnavailable(
            provider = PROVIDER_NAME,
            message = "Dispatcharr request to $resourceHint failed: $reason",
        )
    }

    private fun HttpRequestBuilder.applyAuthHeader(authHeader: Pair<String, String>) {
        header(authHeader.first, authHeader.second)
    }

    companion object {
        const val PROVIDER_NAME = MediaServerProviderCatalog.DISPATCHARR
        private const val REDIRECT_STATUS_MIN = 300
        private const val REDIRECT_STATUS_MAX = 399
    }
}
