package app.hononeko.miru.adapter.navidrome

import app.hononeko.miru.adapter.MediaServerProviderCatalog
import app.hononeko.miru.adapter.ServerCredentials
import app.hononeko.miru.adapter.http.DEFAULT_MEDIA_SERVER_REQUEST_TIMEOUT_MS
import app.hononeko.miru.adapter.http.DEFAULT_SHARED_CONNECT_TIMEOUT_MS
import app.hononeko.miru.adapter.http.ForbiddenErrorPolicy
import app.hononeko.miru.adapter.http.JwtAuthSession
import app.hononeko.miru.adapter.http.JwtCredentials
import app.hononeko.miru.adapter.http.JwtLease
import app.hononeko.miru.adapter.http.MediaServerHttpClient
import app.hononeko.miru.adapter.http.ServerOrigin
import app.hononeko.miru.adapter.http.createMediaServerRestHttpClient
import app.hononeko.miru.adapter.subsonic.SubsonicAuthSigner
import app.hononeko.miru.adapter.subsonic.subsonicAllowedRestOrigins
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess

internal const val NAVIDROME_AUTH_HEADER = "X-ND-Authorization"
internal const val NAVIDROME_TOTAL_COUNT_HEADER = "X-Total-Count"
private const val BEARER_PREFIX = "Bearer "

internal fun navidromeAllowedRestOrigins(baseUrl: String): Set<ServerOrigin> =
    subsonicAllowedRestOrigins(baseUrl)

/** Creates a hardened Ktor [HttpClient] for Navidrome REST/Subsonic calls. */
fun createNavidromeHttpClient(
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

data class NavidromeNativeResponse(
    val body: String,
    val totalCount: Int?,
)

internal data class NavidromeJwtLease(
    val jwt: String,
    val generation: Long,
)

/**
 * Manages Navidrome native JWT authentication (`POST /auth/login`), transparent token rotation via
 * `X-ND-Authorization` response headers via shared [JwtAuthSession], single-retry `401`
 * re-authentication, and Subsonic credential delegation (pre-signed `subsonicSalt`/`subsonicToken`
 * in native mode or OpenSubsonic `apiKeyAuthentication` in [ServerCredentials.Token] mode).
 */
class NavidromeAuthSession(
    baseUrl: String,
    val credentials: ServerCredentials,
    httpClient: HttpClient,
    private val clientName: String = SubsonicAuthSigner.DEFAULT_CLIENT_NAME,
    private val authSigner: SubsonicAuthSigner = SubsonicAuthSigner(),
) {
    val normalizedBaseUrl: String = baseUrl.trim().trimEnd('/')
    val isNativeEnabled: Boolean = credentials is ServerCredentials.UsernamePassword
    private val allowedOrigins: Set<ServerOrigin> = navidromeAllowedRestOrigins(normalizedBaseUrl)

    private data class NativeSessionMetadata(
        val username: String,
        val subsonicSalt: String?,
        val subsonicToken: String?,
    )

    private val client =
        MediaServerHttpClient(
            provider = PROVIDER_NAME,
            displayName = NavidromeMediaServerProvider.DISPLAY_NAME,
            httpClient = httpClient,
            allowedOrigins = allowedOrigins,
            forbiddenPolicy = ForbiddenErrorPolicy.FORBIDDEN,
            sanitizeMessage = { sanitize(it.orEmpty()) },
        )

    private val jwtSession: JwtAuthSession<NativeSessionMetadata> =
        JwtAuthSession(authenticate = ::authenticate)

    suspend fun currentJwt(): Either<MiruError, String> = currentJwtLease().map { it.jwt }

    internal suspend fun currentJwtLease(): Either<MiruError, NavidromeJwtLease> =
        jwtSession.currentLease().map { NavidromeJwtLease(jwt = it.accessToken, generation = it.generation) }

    internal suspend fun refreshJwtAfterUnauthorized(
        failedLease: NavidromeJwtLease,
    ): Either<MiruError, NavidromeJwtLease> {
        val creds =
            credentials as? ServerCredentials.UsernamePassword
                ?: return MiruError
                    .Conflict("Navidrome native JWT session requires username/password credentials.")
                    .left()
        val syntheticLease =
            JwtLease(
                accessToken = failedLease.jwt,
                generation = failedLease.generation,
                metadata = NativeSessionMetadata(username = creds.username, subsonicSalt = null, subsonicToken = null),
            )
        return jwtSession
            .refreshAfterUnauthorized(syntheticLease)
            .map { NavidromeJwtLease(jwt = it.accessToken, generation = it.generation) }
    }

    suspend fun invalidateJwt(failedJwt: String?) {
        jwtSession.invalidate(failedJwt)
    }

    fun subsonicAuthParams(): Either<MiruError, List<Pair<String, String>>> {
        val creds =
            credentials as? ServerCredentials.UsernamePassword
                ?: return authSigner.buildAuthParams(credentials, clientName).right()
        val current = jwtSession.peekMetadata()
        if (current != null && !current.subsonicSalt.isNullOrBlank() && !current.subsonicToken.isNullOrBlank()) {
            return authSigner
                .buildPreSignedAuthParams(
                    username = current.username,
                    subsonicToken = current.subsonicToken,
                    subsonicSalt = current.subsonicSalt,
                    clientName = clientName,
                ).right()
        }
        return authSigner.buildAuthParams(creds, clientName).right()
    }

    suspend fun getNativeJson(
        path: String,
        params: List<Pair<String, String>> = emptyList(),
        resourceHint: String = path,
    ): Either<MiruError, NavidromeNativeResponse> {
        if (credentials !is ServerCredentials.UsernamePassword) {
            return MiruError
                .Conflict("Navidrome native REST API requires username/password credentials.")
                .left()
        }
        val url = "$normalizedBaseUrl/${path.trimStart('/')}"
        val (finalResponse, usedLease) =
            jwtSession
                .executeWithRetry { lease ->
                    client.executeRaw(
                        url = url,
                        operation = "native API request",
                        notFoundResource = "Media item",
                        notFoundId = resourceHint,
                    ) {
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                        header(NAVIDROME_AUTH_HEADER, "$BEARER_PREFIX${lease.accessToken}")
                        for ((k, v) in params) {
                            parameter(k, v)
                        }
                    }
                }.fold(
                    ifLeft = { return it.left() },
                    ifRight = { it },
                )

        if (finalResponse.status.isSuccess()) {
            captureRotatedToken(finalResponse, usedJwt = usedLease.accessToken, usedGeneration = usedLease.generation)
        }
        return parseNativeResponse(finalResponse, resourceHint)
    }

    fun sanitize(text: String): String {
        val meta = jwtSession.peekMetadata()
        val extraSecrets =
            buildList {
                addAll(SubsonicAuthSigner.secretsForRedaction(credentials))
                addAll(jwtSession.currentTokensForRedaction())
                meta?.subsonicToken?.takeIf { it.isNotEmpty() }?.let(::add)
                meta?.subsonicSalt?.takeIf { it.isNotEmpty() }?.let(::add)
            }
        return JwtAuthSession.redactSecrets(text, extraSecrets)
    }

    private suspend fun authenticate(): Either<MiruError, JwtCredentials<NativeSessionMetadata>> {
        val creds =
            credentials as? ServerCredentials.UsernamePassword
                ?: return MiruError
                    .Conflict("Navidrome native JWT session requires username/password credentials.")
                    .left()
        val loginUrl = "$normalizedBaseUrl/auth/login"
        val payload = MiruJson.encodeToString(NavidromeLoginRequestDto(creds.username, creds.password))
        val response =
            client
                .executeRaw(
                    url = loginUrl,
                    method = HttpMethod.Post,
                    operation = "login",
                    notFoundResource = "Navidrome login",
                ) {
                    contentType(ContentType.Application.Json)
                    header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                    setBody(payload)
                }.fold(
                    ifLeft = { return it.left() },
                    ifRight = { it },
                )

        if (response.status == HttpStatusCode.Unauthorized || response.status == HttpStatusCode.Forbidden) {
            return MiruError
                .UpstreamAuthError(
                    provider = PROVIDER_NAME,
                    message = "Navidrome rejected login credentials (HTTP ${response.status.value})",
                ).left()
        }
        if (!response.status.isSuccess()) {
            return MiruError
                .UpstreamUnavailable(
                    provider = PROVIDER_NAME,
                    message = "Navidrome login failed with HTTP ${response.status.value}",
                ).left()
        }

        val body =
            client.readBodyText(response, "login").fold(
                ifLeft = { return it.left() },
                ifRight = { it },
            )
        val loginDto =
            client.decodeJson<NavidromeLoginResponseDto>(body, "login").fold(
                ifLeft = { return it.left() },
                ifRight = { it },
            )
        val jwt = loginDto.token.trim()
        if (jwt.isEmpty()) {
            return MiruError
                .UpstreamAuthError(
                    provider = PROVIDER_NAME,
                    message = "Navidrome login response did not include a JWT token",
                ).left()
        }
        return JwtCredentials(
            accessToken = jwt,
            metadata =
                NativeSessionMetadata(
                    username = loginDto.username.ifBlank { creds.username },
                    subsonicSalt = loginDto.subsonicSalt?.trim()?.takeIf { it.isNotEmpty() },
                    subsonicToken = loginDto.subsonicToken?.trim()?.takeIf { it.isNotEmpty() },
                ),
        ).right()
    }

    internal suspend fun captureRotatedToken(
        response: HttpResponse,
        usedJwt: String,
        usedGeneration: Long? = null,
    ) {
        val headerValue = response.headers[NAVIDROME_AUTH_HEADER]?.trim()?.takeIf { it.isNotEmpty() } ?: return
        val rotatedJwt =
            if (headerValue.startsWith(BEARER_PREFIX, ignoreCase = true)) {
                headerValue.substring(BEARER_PREFIX.length).trim()
            } else {
                headerValue
            }
        jwtSession.rotateAccessToken(
            usedAccessToken = usedJwt,
            newAccessToken = rotatedJwt,
            usedGeneration = usedGeneration,
        )
    }

    private suspend fun parseNativeResponse(
        response: HttpResponse,
        resourceHint: String,
    ): Either<MiruError, NavidromeNativeResponse> {
        if (!response.status.isSuccess()) {
            return client
                .mapStatusError(
                    status = response.status,
                    operation = "native API request",
                    notFoundResource = "Media item",
                    notFoundId = resourceHint,
                ).left()
        }
        val body =
            client.readBodyText(response, "native API request").fold(
                ifLeft = { return it.left() },
                ifRight = { it },
            )
        val totalCount = response.headers[NAVIDROME_TOTAL_COUNT_HEADER]?.trim()?.toIntOrNull()?.takeIf { it >= 0 }
        return NavidromeNativeResponse(body = body, totalCount = totalCount).right()
    }

    companion object {
        const val PROVIDER_NAME = MediaServerProviderCatalog.NAVIDROME
    }
}
