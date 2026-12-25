package app.hononeko.miru.adapter.subsonic

import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.ServerCredentials
import app.hononeko.miru.adapter.http.DEFAULT_SHARED_CONNECT_TIMEOUT_MS
import app.hononeko.miru.adapter.http.MAX_ARTWORK_DIMENSION
import app.hononeko.miru.adapter.http.ServerOrigin
import app.hononeko.miru.adapter.http.ServerOriginGuard
import app.hononeko.miru.adapter.http.createHardenedMediaServerHttpClient
import app.hononeko.miru.adapter.http.readBoundedArtworkBytes
import app.hononeko.miru.adapter.http.readBoundedBodyText
import app.hononeko.miru.adapter.http.validateHttpOriginBeforeCredentials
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
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import java.nio.charset.StandardCharsets

private const val DEFAULT_SUBSONIC_REQUEST_TIMEOUT_MS = 15_000L
private const val MAX_COVER_ART_ERROR_BODY_BYTES = 1 * 1024 * 1024
private val XML_ERROR_TAG_REGEX = Regex("""<error\b([^>]*)/?>""", RegexOption.IGNORE_CASE)
private val XML_CODE_ATTR_REGEX = Regex("""\bcode\s*=\s*["'](\d+)["']""", RegexOption.IGNORE_CASE)
private val XML_MESSAGE_ATTR_REGEX = Regex("""\bmessage\s*=\s*["']([^"']*)["']""", RegexOption.IGNORE_CASE)

internal fun subsonicAllowedRestOrigins(baseUrl: String): Set<ServerOrigin> =
    setOfNotNull(ServerOrigin.fromHttpUrl(baseUrl))

/**
 * Creates a hardened Ktor [HttpClient] for Subsonic / OpenSubsonic REST calls using
 * [app.hononeko.miru.adapter.http.SharedMediaServerHttpEngine], [ServerOriginGuard], and `Redirect.NEVER`.
 */
fun createSubsonicHttpClient(
    engine: HttpClientEngine? = null,
    requestTimeoutMs: Long = DEFAULT_SUBSONIC_REQUEST_TIMEOUT_MS,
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

    internal data class JsonCallFailure(
        val error: MiruError,
        val httpStatus: HttpStatusCode? = null,
        val subsonicErrorCode: Int? = null,
    )

    suspend fun getJson(
        endpoint: String,
        params: List<Pair<String, String>> = emptyList(),
    ): Either<MiruError, SubsonicResponse> = getJsonDetailed(endpoint, params).mapLeft { it.error }

    internal suspend fun getJsonDetailed(
        endpoint: String,
        params: List<Pair<String, String>> = emptyList(),
    ): Either<JsonCallFailure, SubsonicResponse> {
        val url = "$normalizedBaseUrl/rest/${endpoint.trimStart('/')}"
        validateHttpOriginBeforeCredentials(url, allowedOrigins)?.let { violation ->
            return JsonCallFailure(
                error = MiruError.UpstreamUnavailable(provider = providerName, message = sanitize(violation.message.orEmpty())),
            ).left()
        }
        val authParams =
            resolveAuthParams().fold(
                ifLeft = { return JsonCallFailure(error = it).left() },
                ifRight = { it },
            )
        val response =
            executeGet(url = url, authParams = authParams, extraParams = params, acceptJson = true).fold(
                ifLeft = { return JsonCallFailure(error = it).left() },
                ifRight = { it },
            )
        return parseSubsonicResponseDetailed(response, resourceHint = endpoint)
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
        return executeStreamingGet(
            url = url,
            authParams = authParams,
            extraParams = extraParams,
            acceptJson = false,
        ) { response ->
            handleCoverArtResponse(response, coverArtId)
        }
    }

    private suspend fun handleCoverArtResponse(
        response: HttpResponse,
        coverArtId: String,
    ): Either<MiruError, ArtworkData> {
        mapHttpStatusError(response.status, resourceHint = coverArtId)?.let { return it.left() }

        val contentType = response.contentType()
        if (isJsonContentType(contentType)) {
            val body =
                readBoundedBodyText(
                    response = response,
                    provider = providerName,
                    maxBytes = MAX_COVER_ART_ERROR_BODY_BYTES,
                    payloadLabel = "Artwork JSON payload",
                    sanitizeMessage = { sanitize(it.orEmpty()) },
                    attachCause = false,
                ).fold(
                    ifLeft = { return it.left() },
                    ifRight = { it },
                )
            return when (val parsed = parseSubsonicJsonBody(body, resourceHint = coverArtId)) {
                is Either.Left -> parsed
                is Either.Right ->
                    MiruError
                        .NotFound(resource = "Artwork", id = coverArtId)
                        .left()
            }
        }
        if (isXmlContentType(contentType)) {
            val xmlBody =
                readBoundedBodyText(
                    response = response,
                    provider = providerName,
                    maxBytes = MAX_COVER_ART_ERROR_BODY_BYTES,
                    payloadLabel = "Artwork XML payload",
                    sanitizeMessage = { sanitize(it.orEmpty()) },
                    attachCause = false,
                ).fold(
                    ifLeft = { return it.left() },
                    ifRight = { it },
                )
            return mapXmlArtworkError(xmlBody, coverArtId).left()
        }
        if (contentType != null && !isImageContentType(contentType) && !contentType.match(ContentType.Application.OctetStream)) {
            return MiruError
                .UpstreamUnavailable(
                    provider = providerName,
                    message = "$providerName returned non-image artwork response (${contentType.withoutParameters()})",
                ).left()
        }

        val bytes =
            readBoundedArtworkBytes(
                response = response,
                provider = providerName,
                sanitizeMessage = { sanitize(it.orEmpty()) },
                attachCause = false,
            ).fold(
                ifLeft = { return it.left() },
                ifRight = { it },
            )
        if (bytes.isEmpty()) {
            return MiruError.NotFound(resource = "Artwork", id = coverArtId).left()
        }
        if (contentType == null || contentType.match(ContentType.Application.OctetStream)) {
            sniffNonImageArtworkPayload(bytes, coverArtId)?.let { return it.left() }
        }
        val resolvedContentType =
            contentType
                ?.takeIf(::isImageContentType)
                ?.withoutParameters()
                ?.toString()
                ?: "image/jpeg"
        return ArtworkData(bytes = bytes, contentType = resolvedContentType).right()
    }

    fun sanitize(text: String): String = UrlRedactor.sanitizeErrorText(text, secretsToRedact)

    private suspend fun resolveAuthParams(): Either<MiruError, List<Pair<String, String>>> =
        authParamsOverride?.invoke() ?: authSigner.buildAuthParams(credentials, clientName).right()

    private suspend inline fun <T> executeStreamingGet(
        url: String,
        authParams: List<Pair<String, String>>,
        extraParams: List<Pair<String, String>>,
        acceptJson: Boolean,
        crossinline onResponse: suspend (HttpResponse) -> Either<MiruError, T>,
    ): Either<MiruError, T> =
        Either
            .catch {
                httpClient
                    .prepareGet(url) {
                        if (acceptJson) {
                            header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                        }
                        for ((k, v) in authParams) {
                            parameter(k, v)
                        }
                        for ((k, v) in extraParams) {
                            parameter(k, v)
                        }
                    }.execute { response ->
                        onResponse(response)
                    }
            }.fold(
                ifLeft = { e ->
                    // Omit raw Throwable cause: Ktor transport exceptions embed query-string credentials.
                    MiruError
                        .UpstreamUnavailable(
                            provider = providerName,
                            message = "Failed to reach $providerName server: ${sanitize(e.message ?: e::class.simpleName.orEmpty())}",
                        ).left()
                },
                ifRight = { it },
            )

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
                // Omit raw Throwable cause: Ktor transport exceptions embed query-string credentials.
                MiruError.UpstreamUnavailable(
                    provider = providerName,
                    message = "Failed to reach $providerName server: ${sanitize(e.message ?: e::class.simpleName.orEmpty())}",
                )
            }

    private suspend fun readResponseTextSafely(response: HttpResponse): Either<MiruError, String> =
        Either
            .catch { response.bodyAsText() }
            .mapLeft { e ->
                val reason = sanitize(e.message ?: e::class.simpleName.orEmpty())
                MiruError.UpstreamUnavailable(
                    provider = providerName,
                    message = "Failed to read $providerName response: $reason",
                )
            }

    private suspend fun parseSubsonicResponseDetailed(
        response: HttpResponse,
        resourceHint: String,
    ): Either<JsonCallFailure, SubsonicResponse> {
        mapHttpStatusError(response.status, resourceHint)?.let {
            return JsonCallFailure(error = it, httpStatus = response.status).left()
        }
        val body =
            readResponseTextSafely(response).fold(
                ifLeft = { return JsonCallFailure(error = it, httpStatus = response.status).left() },
                ifRight = { it },
            )
        return parseSubsonicJsonBodyDetailed(body, resourceHint, httpStatus = response.status)
    }

    private fun parseSubsonicJsonBody(
        body: String,
        resourceHint: String,
    ): Either<MiruError, SubsonicResponse> =
        parseSubsonicJsonBodyDetailed(body, resourceHint, httpStatus = null).mapLeft { it.error }

    private fun parseSubsonicJsonBodyDetailed(
        body: String,
        resourceHint: String,
        httpStatus: HttpStatusCode?,
    ): Either<JsonCallFailure, SubsonicResponse> {
        val envelope =
            Either
                .catch { SubsonicJson.decodeFromString<SubsonicEnvelope>(body) }
                .fold(
                    ifLeft = { e ->
                        val reason = sanitize(e.message ?: e::class.simpleName.orEmpty())
                        return JsonCallFailure(
                            error =
                                MiruError.UpstreamUnavailable(
                                    provider = providerName,
                                    message = "Malformed JSON response from $providerName: $reason",
                                ),
                            httpStatus = httpStatus,
                        ).left()
                    },
                    ifRight = { it },
                )

        val payload = envelope.response
        if (payload.status.equals("ok", ignoreCase = true) && payload.error == null) {
            return payload.right()
        }

        val subsonicErr = payload.error
        val mapped =
            mapSubsonicError(
                providerName = providerName,
                code = subsonicErr?.code ?: 0,
                rawMessage = sanitize(subsonicErr?.message ?: "Subsonic API returned status '${payload.status}'"),
                resourceHint = resourceHint,
            )
        return JsonCallFailure(
            error = mapped,
            httpStatus = httpStatus,
            subsonicErrorCode = subsonicErr?.code,
        ).left()
    }

    private fun mapXmlArtworkError(
        xmlBody: String,
        coverArtId: String,
    ): MiruError {
        val errorTag = XML_ERROR_TAG_REGEX.find(xmlBody)?.groupValues?.getOrNull(1)
        if (errorTag != null) {
            val code = XML_CODE_ATTR_REGEX.find(errorTag)?.groupValues?.getOrNull(1)?.toIntOrNull() ?: 0
            val message = XML_MESSAGE_ATTR_REGEX.find(errorTag)?.groupValues?.getOrNull(1).orEmpty()
            return mapSubsonicError(
                providerName = providerName,
                code = code,
                rawMessage = sanitize(message),
                resourceHint = coverArtId,
            )
        }
        if (xmlBody.contains("<subsonic-response", ignoreCase = true)) {
            return MiruError.NotFound(resource = "Artwork", id = coverArtId)
        }
        return MiruError.UpstreamUnavailable(
            provider = providerName,
            message = "$providerName returned unexpected XML payload for artwork '$coverArtId'",
        )
    }

    private fun sniffNonImageArtworkPayload(
        bytes: ByteArray,
        coverArtId: String,
    ): MiruError? {
        var idx = if (hasUtf8Bom(bytes)) UTF8_BOM_LENGTH else 0
        while (idx < bytes.size && bytes[idx].toInt().toChar().isWhitespace()) {
            idx++
        }
        if (idx >= bytes.size) {
            return MiruError.NotFound(resource = "Artwork", id = coverArtId)
        }
        val lead = bytes[idx].toInt().toChar()
        return when (lead) {
            '{' -> {
                val text = String(bytes, idx, bytes.size - idx, StandardCharsets.UTF_8)
                when (val parsed = parseSubsonicJsonBody(text, resourceHint = coverArtId)) {
                    is Either.Left -> parsed.value
                    is Either.Right -> MiruError.NotFound(resource = "Artwork", id = coverArtId)
                }
            }

            '<' -> {
                val text = String(bytes, idx, bytes.size - idx, StandardCharsets.UTF_8)
                mapXmlArtworkError(text, coverArtId)
            }

            else -> null
        }
    }

    private fun hasUtf8Bom(bytes: ByteArray): Boolean {
        if (bytes.size < UTF8_BOM_LENGTH) return false
        return bytes[0] == UTF8_BOM_0 && bytes[1] == UTF8_BOM_1 && bytes[2] == UTF8_BOM_2
    }

    private fun isJsonContentType(contentType: ContentType?): Boolean {
        if (contentType == null) return false
        val subtype = contentType.contentSubtype.lowercase()
        return contentType.match(ContentType.Application.Json) ||
            (contentType.contentType.equals("text", ignoreCase = true) && subtype == "json") ||
            subtype.endsWith("+json")
    }

    private fun isXmlContentType(contentType: ContentType?): Boolean {
        if (contentType == null) return false
        val subtype = contentType.contentSubtype.lowercase()
        return contentType.match(ContentType.Application.Xml) ||
            contentType.match(ContentType.Text.Xml) ||
            subtype.endsWith("+xml")
    }

    private fun isImageContentType(contentType: ContentType?): Boolean =
        contentType != null && contentType.contentType.equals("image", ignoreCase = true)

    private fun mapHttpStatusError(
        status: HttpStatusCode,
        resourceHint: String,
    ): MiruError? =
        when {
            status == HttpStatusCode.Unauthorized ->
                MiruError.UpstreamAuthError(
                    provider = providerName,
                    message = "$providerName rejected credentials (HTTP ${status.value})",
                )

            status == HttpStatusCode.Forbidden ->
                MiruError.Forbidden(
                    message = "$providerName denied access (HTTP ${status.value})",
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
        private const val UTF8_BOM_LENGTH = 3
        private const val UTF8_BOM_0: Byte = 0xEF.toByte()
        private const val UTF8_BOM_1: Byte = 0xBB.toByte()
        private const val UTF8_BOM_2: Byte = 0xBF.toByte()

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
