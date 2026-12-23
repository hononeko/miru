package app.hononeko.miru.adapter.subsonic

import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.ServerCredentials
import app.hononeko.miru.adapter.http.DEFAULT_SHARED_CONNECT_TIMEOUT_MS
import app.hononeko.miru.adapter.http.MAX_ARTWORK_DIMENSION
import app.hononeko.miru.adapter.http.ServerOrigin
import app.hononeko.miru.adapter.http.ServerOriginGuard
import app.hononeko.miru.adapter.http.createHardenedMediaServerHttpClient
import app.hononeko.miru.adapter.http.readBoundedArtworkBytes
import app.hononeko.miru.adapter.http.validateHttpOriginBeforeCredentials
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
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess

private const val DEFAULT_SUBSONIC_REQUEST_TIMEOUT_MS = 15_000L

internal fun subsonicAllowedRestOrigins(baseUrl: String): Set<ServerOrigin> =
    setOfNotNull(ServerOrigin.fromHttpUrl(baseUrl))

/**
 * Creates a hardened Ktor [HttpClient] for Subsonic / OpenSubsonic REST calls using
 * [app.hononeko.miru.adapter.http.SharedMediaServerHttpEngine], [ServerOriginGuard], and `Redirect.NEVER`.
 */
fun createSubsonicHttpClient(
    engine: HttpClientEngine? = null,
    requestTimeoutMs: Long = DEFAULT_SUBSONIC_REQUEST_TIMEOUT_MS,
    allowedOrigins: Set<ServerOrigin> = emptySet(),
): HttpClient =
    createHardenedMediaServerHttpClient(engine = engine, connectTimeoutMs = DEFAULT_SHARED_CONNECT_TIMEOUT_MS) {
        followRedirects = false
        install(HttpTimeout) {
            requestTimeoutMillis = requestTimeoutMs
            connectTimeoutMillis = DEFAULT_SHARED_CONNECT_TIMEOUT_MS
            socketTimeoutMillis = requestTimeoutMs
        }
        if (allowedOrigins.isNotEmpty()) {
            install(ServerOriginGuard) {
                this.allowedOrigins = allowedOrigins
            }
        }
    }

/**
 * Shared Subsonic / OpenSubsonic REST client unwrapping `subsonic-response` envelopes, mapping
 * Subsonic error codes to typed [MiruError]s, and scrubbing all auth query secrets (`apiKey`, `t`,
 * `s`, `p`, `jwt`) from every error message.
 */
@Suppress("LongParameterList")
class SubsonicHttpClient(
    val providerName: String,
    baseUrl: String,
    private val credentials: ServerCredentials,
    private val httpClient: HttpClient,
    private val clientName: String = SubsonicAuthSigner.DEFAULT_CLIENT_NAME,
    private val authSigner: SubsonicAuthSigner = SubsonicAuthSigner(),
    private val authParamsOverride: (suspend () -> Either<MiruError, List<Pair<String, String>>>)? = null,
) {
    val normalizedBaseUrl: String = baseUrl.trim().trimEnd('/')
    private val allowedOrigins: Set<ServerOrigin> = subsonicAllowedRestOrigins(normalizedBaseUrl)
    private val secretsToRedact: List<String> = SubsonicAuthSigner.secretsForRedaction(credentials)

    suspend fun getJson(
        endpoint: String,
        params: List<Pair<String, String>> = emptyList(),
    ): Either<MiruError, SubsonicResponse> {
        val url = "$normalizedBaseUrl/rest/${endpoint.trimStart('/')}"
        validateHttpOriginBeforeCredentials(url, allowedOrigins)?.let { violation ->
            return MiruError.UpstreamUnavailable(provider = providerName, message = sanitize(violation.message.orEmpty())).left()
        }
        val authParams =
            resolveAuthParams().fold(
                ifLeft = { return it.left() },
                ifRight = { it },
            )
        val response =
            executeGet(url = url, authParams = authParams, extraParams = params, acceptJson = true).fold(
                ifLeft = { return it.left() },
                ifRight = { it },
            )
        return parseSubsonicResponse(response, resourceHint = endpoint)
    }

    suspend fun getCoverArt(
        coverArtId: String,
        size: Int? = null,
    ): Either<MiruError, ArtworkData> {
        val url = "$normalizedBaseUrl/rest/getCoverArt"
        validateHttpOriginBeforeCredentials(url, allowedOrigins)?.let { violation ->
            return MiruError.UpstreamUnavailable(provider = providerName, message = sanitize(violation.message.orEmpty())).left()
        }
        val authParams =
            resolveAuthParams().fold(
                ifLeft = { return it.left() },
                ifRight = { it },
            )
        val extraParams =
            buildList {
                add("id" to coverArtId)
                if (size != null) {
                    add("size" to size.coerceIn(1, MAX_ARTWORK_DIMENSION).toString())
                }
            }
        val response =
            executeGet(url = url, authParams = authParams, extraParams = extraParams, acceptJson = false).fold(
                ifLeft = { return it.left() },
                ifRight = { it },
            )
        mapHttpStatusError(response.status, resourceHint = coverArtId)?.let { return it.left() }

        val contentType = response.contentType()
        if (contentType != null && contentType.match(ContentType.Application.Json)) {
            val parsed = parseSubsonicResponse(response, resourceHint = coverArtId)
            return when (parsed) {
                is Either.Left -> parsed
                is Either.Right ->
                    MiruError
                        .NotFound(resource = "Artwork", id = coverArtId)
                        .left()
            }
        }

        val resolvedContentType = contentType?.withoutParameters()?.toString() ?: "image/jpeg"
        return readBoundedArtworkBytes(
            response = response,
            provider = providerName,
            sanitizeMessage = { sanitize(it.orEmpty()) },
        ).map { bytes ->
            ArtworkData(bytes = bytes, contentType = resolvedContentType)
        }
    }

    fun sanitize(text: String): String = UrlRedactor.sanitizeErrorText(text, secretsToRedact)

    private suspend fun resolveAuthParams(): Either<MiruError, List<Pair<String, String>>> =
        authParamsOverride?.invoke() ?: authSigner.buildAuthParams(credentials, clientName).right()

    private suspend fun executeGet(
        url: String,
        authParams: List<Pair<String, String>>,
        extraParams: List<Pair<String, String>>,
        acceptJson: Boolean,
    ): Either<MiruError, HttpResponse> =
        Either
            .catch {
                httpClient.get(url) {
                    if (acceptJson) {
                        header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                    }
                    for ((k, v) in authParams) {
                        parameter(k, v)
                    }
                    for ((k, v) in extraParams) {
                        parameter(k, v)
                    }
                }
            }.mapLeft { e ->
                MiruError.UpstreamUnavailable(
                    provider = providerName,
                    message = "Failed to reach $providerName server: ${sanitize(e.message ?: e::class.simpleName.orEmpty())}",
                    cause = e,
                )
            }

    private suspend fun parseSubsonicResponse(
        response: HttpResponse,
        resourceHint: String,
    ): Either<MiruError, SubsonicResponse> {
        mapHttpStatusError(response.status, resourceHint)?.let { return it.left() }
        val body =
            Either
                .catch { response.bodyAsText() }
                .fold(
                    ifLeft = { e ->
                        val reason = sanitize(e.message ?: e::class.simpleName.orEmpty())
                        return MiruError
                            .UpstreamUnavailable(
                                provider = providerName,
                                message = "Failed to read $providerName response: $reason",
                                cause = e,
                            ).left()
                    },
                    ifRight = { it },
                )

        val envelope =
            Either
                .catch { MiruJson.decodeFromString<SubsonicEnvelope>(body) }
                .fold(
                    ifLeft = { e ->
                        val reason = sanitize(e.message ?: e::class.simpleName.orEmpty())
                        return MiruError
                            .UpstreamUnavailable(
                                provider = providerName,
                                message = "Malformed JSON response from $providerName: $reason",
                                cause = e,
                            ).left()
                    },
                    ifRight = { it },
                )

        val payload = envelope.response
        if (payload.status.equals("ok", ignoreCase = true) && payload.error == null) {
            return payload.right()
        }

        val subsonicErr = payload.error
        return mapSubsonicError(
            providerName = providerName,
            code = subsonicErr?.code ?: 0,
            rawMessage = sanitize(subsonicErr?.message ?: "Subsonic API returned status '${payload.status}'"),
            resourceHint = resourceHint,
        ).left()
    }

    private fun mapHttpStatusError(
        status: HttpStatusCode,
        resourceHint: String,
    ): MiruError? =
        when {
            status == HttpStatusCode.Unauthorized || status == HttpStatusCode.Forbidden ->
                MiruError.UpstreamAuthError(
                    provider = providerName,
                    message = "$providerName rejected credentials (HTTP ${status.value})",
                )

            status == HttpStatusCode.NotFound ->
                MiruError.NotFound(resource = "Media item", id = resourceHint)

            !status.isSuccess() ->
                MiruError.UpstreamUnavailable(
                    provider = providerName,
                    message = "$providerName returned HTTP ${status.value}",
                )

            else -> null
        }

    companion object {
        private val AUTH_ERROR_CODES = setOf(40, 41, 42, 43, 44)
        private const val FORBIDDEN_ERROR_CODE = 50
        private const val NOT_FOUND_ERROR_CODE = 70

        fun mapSubsonicError(
            providerName: String,
            code: Int,
            rawMessage: String,
            resourceHint: String = "",
        ): MiruError {
            val detail = rawMessage.trim().ifEmpty { "Subsonic error code $code" }
            return when (code) {
                in AUTH_ERROR_CODES ->
                    MiruError.UpstreamAuthError(
                        provider = providerName,
                        message = "$providerName authentication failed (code $code): $detail",
                        detail = detail,
                    )

                FORBIDDEN_ERROR_CODE ->
                    MiruError.Forbidden(
                        message = "$providerName access denied (code $code): $detail",
                    )

                NOT_FOUND_ERROR_CODE ->
                    MiruError.NotFound(
                        resource = "Media item",
                        id = resourceHint.ifBlank { "unknown" },
                    )

                else ->
                    MiruError.UpstreamUnavailable(
                        provider = providerName,
                        message = "$providerName error (code $code): $detail",
                    )
            }
        }
    }
}
