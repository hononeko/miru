package app.hononeko.miru.adapter.navidrome

import app.hononeko.miru.adapter.ServerCredentials
import app.hononeko.miru.adapter.http.DEFAULT_SHARED_CONNECT_TIMEOUT_MS
import app.hononeko.miru.adapter.http.ServerOrigin
import app.hononeko.miru.adapter.http.ServerOriginGuard
import app.hononeko.miru.adapter.http.createHardenedMediaServerHttpClient
import app.hononeko.miru.adapter.http.validateHttpOriginBeforeCredentials
import app.hononeko.miru.adapter.subsonic.SubsonicAuthSigner
import app.hononeko.miru.adapter.subsonic.subsonicAllowedRestOrigins
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.UrlRedactor
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.post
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

private const val DEFAULT_NAVIDROME_REQUEST_TIMEOUT_MS = 15_000L
internal const val NAVIDROME_AUTH_HEADER = "X-ND-Authorization"
internal const val NAVIDROME_TOTAL_COUNT_HEADER = "X-Total-Count"
private const val BEARER_PREFIX = "Bearer "
private val BEARER_TOKEN_REGEX = Regex("""(?i)\bBearer\s+\S+""")
private val JSON_SECRET_FIELD_REGEX =
    Regex("""(?i)("(?:token|subsonicToken|subsonicSalt|password)"\s*:\s*")[^"]*(")""")

internal fun navidromeAllowedRestOrigins(baseUrl: String): Set<ServerOrigin> =
    subsonicAllowedRestOrigins(baseUrl)

/** Creates a hardened Ktor [HttpClient] for Navidrome REST/Subsonic calls. */
fun createNavidromeHttpClient(
    engine: HttpClientEngine? = null,
    requestTimeoutMs: Long = DEFAULT_NAVIDROME_REQUEST_TIMEOUT_MS,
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
 * `X-ND-Authorization` response headers under a [Mutex], single-retry `401` re-authentication,
 * and Subsonic credential delegation (pre-signed `subsonicSalt`/`subsonicToken` in native mode or
 * OpenSubsonic `apiKeyAuthentication` in [ServerCredentials.Token] mode).
 */
class NavidromeAuthSession(
    baseUrl: String,
    val credentials: ServerCredentials,
    private val httpClient: HttpClient,
    private val clientName: String = SubsonicAuthSigner.DEFAULT_CLIENT_NAME,
    private val authSigner: SubsonicAuthSigner = SubsonicAuthSigner(),
) {
    val normalizedBaseUrl: String = baseUrl.trim().trimEnd('/')
    val isNativeEnabled: Boolean = credentials is ServerCredentials.UsernamePassword
    private val allowedOrigins: Set<ServerOrigin> = navidromeAllowedRestOrigins(normalizedBaseUrl)
    private val loginMutex = Mutex()
    private var nextGeneration: Long = 0L

    private data class NativeSessionState(
        val jwt: String,
        val generation: Long,
        val username: String,
        val subsonicSalt: String?,
        val subsonicToken: String?,
    )

    @Volatile
    private var state: NativeSessionState? = null

    suspend fun currentJwt(): Either<MiruError, String> = currentJwtLease().map { it.jwt }

    internal suspend fun currentJwtLease(): Either<MiruError, NavidromeJwtLease> =
        currentSessionState().map { NavidromeJwtLease(jwt = it.jwt, generation = it.generation) }

    private suspend fun currentSessionState(): Either<MiruError, NativeSessionState> {
        val creds =
            credentials as? ServerCredentials.UsernamePassword
                ?: return MiruError
                    .Conflict("Navidrome native JWT session requires username/password credentials.")
                    .left()
        state?.let { return it.right() }
        return loginLocked(creds, failedGeneration = null)
    }

    internal suspend fun refreshJwtAfterUnauthorized(
        failedLease: NavidromeJwtLease,
    ): Either<MiruError, NavidromeJwtLease> {
        val creds =
            credentials as? ServerCredentials.UsernamePassword
                ?: return MiruError
                    .Conflict("Navidrome native JWT session requires username/password credentials.")
                    .left()
        return loginLocked(creds, failedGeneration = failedLease.generation)
            .map { NavidromeJwtLease(jwt = it.jwt, generation = it.generation) }
    }

    suspend fun invalidateJwt(failedJwt: String?) {
        loginMutex.withLock {
            val current = state ?: return@withLock
            if (failedJwt == null || current.jwt == failedJwt) {
                state = null
            }
        }
    }

    fun subsonicAuthParams(): Either<MiruError, List<Pair<String, String>>> {
        val creds = credentials as? ServerCredentials.UsernamePassword
            ?: return authSigner.buildAuthParams(credentials, clientName).right()
        val current = state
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
        val creds =
            credentials as? ServerCredentials.UsernamePassword
                ?: return MiruError
                    .Conflict("Navidrome native REST API requires username/password credentials.")
                    .left()
        val url = "$normalizedBaseUrl/${path.trimStart('/')}"
        validateHttpOriginBeforeCredentials(url, allowedOrigins)?.let { violation ->
            return MiruError
                .UpstreamUnavailable(provider = PROVIDER_NAME, message = sanitize(violation.message.orEmpty()))
                .left()
        }

        val initialSession =
            currentSessionState().fold(
                ifLeft = { return it.left() },
                ifRight = { it },
            )
        val firstResponse =
            executeGet(url, initialSession.jwt, params).fold(
                ifLeft = { return it.left() },
                ifRight = { it },
            )

        val (finalResponse, usedSession) =
            if (firstResponse.status == HttpStatusCode.Unauthorized) {
                val refreshed =
                    loginLocked(creds, failedGeneration = initialSession.generation).fold(
                        ifLeft = { return it.left() },
                        ifRight = { it },
                    )
                val retryResponse =
                    executeGet(url, refreshed.jwt, params).fold(
                        ifLeft = { return it.left() },
                        ifRight = { it },
                    )
                retryResponse to refreshed
            } else {
                firstResponse to initialSession
            }

        if (finalResponse.status == HttpStatusCode.Unauthorized) {
            invalidateJwt(usedSession.jwt)
        } else if (finalResponse.status.isSuccess()) {
            captureRotatedToken(finalResponse, usedJwt = usedSession.jwt, usedGeneration = usedSession.generation)
        }
        return parseNativeResponse(finalResponse, resourceHint)
    }

    fun sanitize(text: String): String {
        val extraSecrets =
            buildList {
                addAll(SubsonicAuthSigner.secretsForRedaction(credentials))
                state?.jwt?.takeIf { it.isNotEmpty() }?.let(::add)
                state?.subsonicToken?.takeIf { it.isNotEmpty() }?.let(::add)
                state?.subsonicSalt?.takeIf { it.isNotEmpty() }?.let(::add)
            }
        val redactedHeaders = BEARER_TOKEN_REGEX.replace(text, "Bearer [REDACTED]")
        val redactedJson = JSON_SECRET_FIELD_REGEX.replace(redactedHeaders, "$1[REDACTED]$2")
        return UrlRedactor.sanitizeErrorText(redactedJson, extraSecrets)
    }

    private suspend fun loginLocked(
        creds: ServerCredentials.UsernamePassword,
        failedGeneration: Long?,
    ): Either<MiruError, NativeSessionState> =
        loginMutex.withLock {
            val existing = state
            // Only skip /auth/login when a *newer* login generation succeeded concurrently (not a stale rotation).
            if (existing != null && (failedGeneration == null || existing.generation > failedGeneration)) {
                return existing.right()
            }
            val loginUrl = "$normalizedBaseUrl/auth/login"
            validateHttpOriginBeforeCredentials(loginUrl, allowedOrigins)?.let { violation ->
                return MiruError
                    .UpstreamUnavailable(provider = PROVIDER_NAME, message = sanitize(violation.message.orEmpty()))
                    .left()
            }
            val payload = MiruJson.encodeToString(NavidromeLoginRequestDto(creds.username, creds.password))
            val response =
                Either
                    .catch {
                        httpClient.post(loginUrl) {
                            contentType(ContentType.Application.Json)
                            header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                            setBody(payload)
                        }
                    }.fold(
                        ifLeft = { e ->
                            val reason = sanitize(e.message ?: e::class.simpleName.orEmpty())
                            return MiruError
                                .UpstreamUnavailable(
                                    provider = PROVIDER_NAME,
                                    message = "Failed to authenticate with Navidrome: $reason",
                                ).left()
                        },
                        ifRight = { it },
                    )

            if (response.status == HttpStatusCode.Unauthorized || response.status == HttpStatusCode.Forbidden) {
                state = null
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
                Either
                    .catch { response.bodyAsText() }
                    .fold(
                        ifLeft = { e ->
                            return MiruError
                                .UpstreamUnavailable(
                                    provider = PROVIDER_NAME,
                                    message = "Failed to read Navidrome login response: ${sanitize(e.message.orEmpty())}",
                                ).left()
                        },
                        ifRight = { it },
                    )
            val loginDto =
                Either
                    .catch { MiruJson.decodeFromString<NavidromeLoginResponseDto>(body) }
                    .fold(
                        ifLeft = { e ->
                            // Omit raw JsonDecodingException cause: it may embed raw token fields from body.
                            return MiruError
                                .UpstreamUnavailable(
                                    provider = PROVIDER_NAME,
                                    message = "Malformed Navidrome login response: ${sanitize(e.message.orEmpty())}",
                                ).left()
                        },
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
            nextGeneration += 1L
            val next =
                NativeSessionState(
                    jwt = jwt,
                    generation = nextGeneration,
                    username = loginDto.username.ifBlank { creds.username },
                    subsonicSalt = loginDto.subsonicSalt?.trim()?.takeIf { it.isNotEmpty() },
                    subsonicToken = loginDto.subsonicToken?.trim()?.takeIf { it.isNotEmpty() },
                )
            state = next
            next.right()
        }

    private suspend fun executeGet(
        url: String,
        jwt: String,
        params: List<Pair<String, String>>,
    ): Either<MiruError, HttpResponse> =
        Either
            .catch {
                httpClient.get(url) {
                    header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                    header(NAVIDROME_AUTH_HEADER, "$BEARER_PREFIX$jwt")
                    for ((k, v) in params) {
                        parameter(k, v)
                    }
                }
            }.mapLeft { e ->
                val reason = sanitize(e.message ?: e::class.simpleName.orEmpty())
                MiruError.UpstreamUnavailable(
                    provider = PROVIDER_NAME,
                    message = "Failed to reach Navidrome server: $reason",
                )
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
        if (rotatedJwt.isEmpty() || rotatedJwt == usedJwt) return
        loginMutex.withLock {
            val current = state ?: return@withLock
            // Guard against out-of-order responses overwriting a newer re-authenticated or rotated JWT.
            if (current.jwt == usedJwt && (usedGeneration == null || current.generation == usedGeneration)) {
                state = current.copy(jwt = rotatedJwt)
            }
        }
    }

    private suspend fun parseNativeResponse(
        response: HttpResponse,
        resourceHint: String,
    ): Either<MiruError, NavidromeNativeResponse> {
        when {
            response.status == HttpStatusCode.Unauthorized ->
                return MiruError
                    .UpstreamAuthError(
                        provider = PROVIDER_NAME,
                        message = "Navidrome rejected native API request (HTTP ${response.status.value})",
                    ).left()

            response.status == HttpStatusCode.Forbidden ->
                return MiruError
                    .Forbidden(
                        message = "Navidrome denied native API access (HTTP ${response.status.value})",
                    ).left()

            response.status == HttpStatusCode.NotFound ->
                return MiruError.NotFound(resource = "Media item", id = resourceHint).left()

            !response.status.isSuccess() ->
                return MiruError
                    .UpstreamUnavailable(
                        provider = PROVIDER_NAME,
                        message = "Navidrome returned HTTP ${response.status.value}",
                    ).left()
        }
        val body =
            Either
                .catch { response.bodyAsText() }
                .fold(
                    ifLeft = { e ->
                        return MiruError
                            .UpstreamUnavailable(
                                provider = PROVIDER_NAME,
                                message = "Failed to read Navidrome response: ${sanitize(e.message.orEmpty())}",
                            ).left()
                    },
                    ifRight = { it },
                )
        val totalCount = response.headers[NAVIDROME_TOTAL_COUNT_HEADER]?.trim()?.toIntOrNull()?.takeIf { it >= 0 }
        return NavidromeNativeResponse(body = body, totalCount = totalCount).right()
    }

    companion object {
        const val PROVIDER_NAME = "navidrome"
    }
}
