package app.hononeko.miru.adapter.dispatcharr

import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.MediaServerProviderCatalog
import app.hononeko.miru.adapter.ServerCredentials
import app.hononeko.miru.adapter.http.DEFAULT_MEDIA_SERVER_REQUEST_TIMEOUT_MS
import app.hononeko.miru.adapter.http.DEFAULT_SHARED_CONNECT_TIMEOUT_MS
import app.hononeko.miru.adapter.http.ForbiddenErrorPolicy
import app.hononeko.miru.adapter.http.JwtAuthSession
import app.hononeko.miru.adapter.http.JwtCredentials
import app.hononeko.miru.adapter.http.JwtLease
import app.hononeko.miru.adapter.http.MAX_UPSTREAM_ARTWORK_BYTES
import app.hononeko.miru.adapter.http.MediaServerHttpClient
import app.hononeko.miru.adapter.http.ServerOrigin
import app.hononeko.miru.adapter.http.StreamingJwtAttempt
import app.hononeko.miru.adapter.http.createMediaServerRestHttpClient
import app.hononeko.miru.adapter.http.readBoundedArtworkBytes
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.request.HttpRequestBuilder
import io.ktor.client.request.header
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess

private const val DISPATCHARR_API_KEY_HEADER = "X-API-Key"
private const val BEARER_PREFIX = "Bearer "

internal fun dispatcharrAllowedOrigins(baseUrl: String): Set<ServerOrigin> =
    ServerOrigin.fromHttpUrl(baseUrl)?.let(::setOf).orEmpty()

/** Creates a hardened Ktor [HttpClient] for Dispatcharr REST & logo calls (no redirects, origin-pinned). */
fun createDispatcharrHttpClient(
    engine: HttpClientEngine? = null,
    requestTimeoutMs: Long = DEFAULT_MEDIA_SERVER_REQUEST_TIMEOUT_MS,
    allowedOrigins: Set<ServerOrigin>? = null,
): HttpClient =
    createMediaServerRestHttpClient(
        engine = engine,
        requestTimeoutMs = requestTimeoutMs,
        connectTimeoutMs = DEFAULT_SHARED_CONNECT_TIMEOUT_MS,
        allowedOrigins = allowedOrigins,
    )

/**
 * Manages Dispatcharr authentication across both Personal API Key (`X-API-Key`) and JWT
 * (`POST /api/accounts/token/` + `POST /api/accounts/token/refresh/` via shared [JwtAuthSession]
 * with single-retry `401` refresh/re-login under a mutex generation counter).
 */
class DispatcharrAuthSession(
    baseUrl: String,
    val credentials: ServerCredentials,
    httpClient: HttpClient,
) {
    val normalizedBaseUrl: String = baseUrl.trim().trimEnd('/')
    val isJwtAuth: Boolean = credentials is ServerCredentials.UsernamePassword
    private val allowedOrigins: Set<ServerOrigin> = dispatcharrAllowedOrigins(normalizedBaseUrl)

    private val client =
        MediaServerHttpClient(
            provider = PROVIDER_NAME,
            displayName = DispatcharrMediaServerProvider.DISPLAY_NAME,
            httpClient = httpClient,
            allowedOrigins = allowedOrigins,
            forbiddenPolicy = ForbiddenErrorPolicy.UPSTREAM_AUTH,
            sanitizeMessage = { sanitize(it.orEmpty()) },
            json = DispatcharrJson,
        )

    private val jwtSession: JwtAuthSession<Unit> =
        JwtAuthSession(
            authenticate = ::authenticateJwt,
            refresh = ::tryRefreshToken,
        )

    suspend fun getJson(
        path: String,
        resourceHint: String = path,
    ): Either<MiruError, String> =
        executeAuthenticated(
            path = path,
            method = HttpMethod.Get,
            resourceHint = resourceHint,
        ) {
            header(HttpHeaders.Accept, ContentType.Application.Json.toString())
        }.fold(
            ifLeft = { it.left() },
            ifRight = { response -> parseTextResponse(response, resourceHint) },
        )

    suspend fun postJson(
        path: String,
        jsonBody: String,
        resourceHint: String = path,
    ): Either<MiruError, String> =
        executeAuthenticated(
            path = path,
            method = HttpMethod.Post,
            resourceHint = resourceHint,
        ) {
            contentType(ContentType.Application.Json)
            header(HttpHeaders.Accept, ContentType.Application.Json.toString())
            setBody(jsonBody)
        }.fold(
            ifLeft = { it.left() },
            ifRight = { response -> parseTextResponse(response, resourceHint) },
        )

    suspend fun getBytes(
        path: String,
        resourceHint: String = path,
    ): Either<MiruError, ArtworkData> {
        val url = "$normalizedBaseUrl/${path.trimStart('/')}"
        return when (val creds = credentials) {
            is ServerCredentials.Token ->
                client.executeStreamingRaw(
                    url = url,
                    operation = resourceHint,
                    notFoundResource = "Dispatcharr resource",
                    notFoundId = resourceHint,
                    onResponse = { response -> parseArtworkResponse(response, resourceHint) },
                ) {
                    header(DISPATCHARR_API_KEY_HEADER, creds.token)
                }

            is ServerCredentials.UsernamePassword ->
                jwtSession.executeStreamingWithRetry { lease, allowRetry ->
                    client.executeStreamingRaw(
                        url = url,
                        operation = resourceHint,
                        notFoundResource = "Dispatcharr resource",
                        notFoundId = resourceHint,
                        onResponse = { response ->
                            if (response.status == HttpStatusCode.Unauthorized && allowRetry) {
                                StreamingJwtAttempt.Unauthorized.right()
                            } else {
                                StreamingJwtAttempt
                                    .Completed(
                                        result = parseArtworkResponse(response, resourceHint),
                                        unauthorized = response.status == HttpStatusCode.Unauthorized,
                                    ).right()
                            }
                        },
                    ) {
                        header(HttpHeaders.Authorization, "$BEARER_PREFIX${lease.accessToken}")
                    }
                }
        }
    }

    /** Best-effort unauthenticated JSON GET (used for `/api/core/version/` after health auth passes). */
    suspend fun getPublicJson(path: String): Either<MiruError, String> {
        val url = "$normalizedBaseUrl/${path.trimStart('/')}"
        return client.executeText(
            url = url,
            operation = path,
            notFoundResource = "Dispatcharr resource",
            notFoundId = path,
        ) {
            header(HttpHeaders.Accept, ContentType.Application.Json.toString())
        }
    }

    /** Obtains (or lazily authenticates) the current JWT lease for WebSocket / REST callers. */
    suspend fun currentJwtLease(): Either<MiruError, JwtLease<Unit>> =
        if (!isJwtAuth) {
            MiruError.Conflict("Dispatcharr JWT authentication requires username/password credentials.").left()
        } else {
            jwtSession.currentLease()
        }

    /** Refreshes or re-authenticates after a rejected JWT lease (e.g., expired `/ws/` token). */
    suspend fun refreshJwtAfterUnauthorized(failedLease: JwtLease<Unit>): Either<MiruError, JwtLease<Unit>> =
        if (!isJwtAuth) {
            MiruError.Conflict("Dispatcharr JWT authentication requires username/password credentials.").left()
        } else {
            jwtSession.refreshAfterUnauthorized(failedLease)
        }

    /** Clears the cached JWT if it still matches [accessToken]. */
    suspend fun invalidateJwtToken(accessToken: String? = null) {
        jwtSession.invalidate(accessToken)
    }

    fun sanitize(text: String): String {
        val extraSecrets =
            buildList {
                when (val creds = credentials) {
                    is ServerCredentials.Token -> creds.token.takeIf { it.isNotEmpty() }?.let(::add)
                    is ServerCredentials.UsernamePassword -> creds.password.takeIf { it.isNotEmpty() }?.let(::add)
                }
                addAll(jwtSession.currentTokensForRedaction())
            }
        return JwtAuthSession.redactSecrets(text, extraSecrets)
    }

    private suspend fun executeAuthenticated(
        path: String,
        method: HttpMethod,
        resourceHint: String,
        configure: HttpRequestBuilder.() -> Unit,
    ): Either<MiruError, HttpResponse> {
        val url = "$normalizedBaseUrl/${path.trimStart('/')}"
        return when (val creds = credentials) {
            is ServerCredentials.Token ->
                client.executeRaw(
                    url = url,
                    method = method,
                    operation = resourceHint,
                    notFoundResource = "Dispatcharr resource",
                    notFoundId = resourceHint,
                ) {
                    header(DISPATCHARR_API_KEY_HEADER, creds.token)
                    configure()
                }

            is ServerCredentials.UsernamePassword ->
                jwtSession
                    .executeWithRetry { lease ->
                        client.executeRaw(
                            url = url,
                            method = method,
                            operation = resourceHint,
                            notFoundResource = "Dispatcharr resource",
                            notFoundId = resourceHint,
                        ) {
                            header(HttpHeaders.Authorization, "$BEARER_PREFIX${lease.accessToken}")
                            configure()
                        }
                    }.map { (response, _) -> response }
        }
    }

    private suspend fun tryRefreshToken(lease: JwtLease<Unit>): JwtCredentials<Unit>? {
        val refreshToken = lease.refreshToken?.takeIf { it.isNotBlank() } ?: return null
        val url = "$normalizedBaseUrl/api/accounts/token/refresh/"
        val payload = DispatcharrJson.encodeToString(DispatcharrTokenRefreshRequestDto(refresh = refreshToken))
        val parsed =
            client
                .executeJson<DispatcharrTokenRefreshResponseDto>(
                    url = url,
                    method = HttpMethod.Post,
                    operation = "refresh JWT token",
                    notFoundResource = "Dispatcharr token refresh",
                ) {
                    contentType(ContentType.Application.Json)
                    header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                    setBody(payload)
                }.getOrNull()
                ?: return null
        return parsed
            .takeIf { it.access.isNotBlank() }
            ?.let {
                JwtCredentials(
                    accessToken = it.access,
                    refreshToken = it.refresh?.takeIf { r -> r.isNotBlank() } ?: refreshToken,
                    metadata = Unit,
                )
            }
    }

    private suspend fun authenticateJwt(): Either<MiruError, JwtCredentials<Unit>> {
        val creds =
            credentials as? ServerCredentials.UsernamePassword
                ?: return MiruError
                    .Conflict("Dispatcharr JWT authentication requires username/password credentials.")
                    .left()
        val url = "$normalizedBaseUrl/api/accounts/token/"
        val payload = DispatcharrJson.encodeToString(DispatcharrTokenRequestDto(username = creds.username, password = creds.password))
        val response =
            client
                .executeRaw(
                    url = url,
                    method = HttpMethod.Post,
                    operation = "login",
                    notFoundResource = "Dispatcharr login",
                ) {
                    contentType(ContentType.Application.Json)
                    header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                    setBody(payload)
                }.fold(
                    ifLeft = { return it.left() },
                    ifRight = { it },
                )

        if (!response.status.isSuccess()) {
            return client
                .mapStatusError(
                    status = response.status,
                    operation = "login",
                    notFoundResource = "Dispatcharr login",
                ).left()
        }

        val body =
            client.readBodyText(response, "login").fold(
                ifLeft = { return it.left() },
                ifRight = { it },
            )
        val parsed =
            client.decodeJson<DispatcharrTokenPairResponseDto>(body, "JWT token decode").fold(
                ifLeft = { return it.left() },
                ifRight = { it },
            )
        if (parsed.access.isBlank()) {
            return MiruError
                .UpstreamAuthError(
                    provider = PROVIDER_NAME,
                    message = "Dispatcharr login response did not include an access token.",
                ).left()
        }
        return JwtCredentials(
            accessToken = parsed.access,
            refreshToken = parsed.refresh?.takeIf { it.isNotBlank() },
            metadata = Unit,
        ).right()
    }

    private suspend fun parseTextResponse(
        response: HttpResponse,
        resourceHint: String,
    ): Either<MiruError, String> {
        if (!response.status.isSuccess()) {
            return client
                .mapStatusError(
                    status = response.status,
                    operation = resourceHint,
                    notFoundResource = "Dispatcharr resource",
                    notFoundId = resourceHint,
                ).left()
        }
        return client.readBodyText(response, resourceHint)
    }

    private suspend fun parseArtworkResponse(
        response: HttpResponse,
        resourceHint: String,
    ): Either<MiruError, ArtworkData> {
        if (!response.status.isSuccess()) {
            return client
                .mapStatusError(
                    status = response.status,
                    operation = resourceHint,
                    notFoundResource = "Dispatcharr resource",
                    notFoundId = resourceHint,
                ).left()
        }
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

    companion object {
        const val PROVIDER_NAME = MediaServerProviderCatalog.DISPATCHARR
    }
}
