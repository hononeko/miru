package app.hononeko.miru.importer

import app.hononeko.miru.adapter.http.ServerOrigin
import app.hononeko.miru.adapter.http.ServerOriginGuard
import app.hononeko.miru.adapter.http.ServerOriginViolationException
import app.hononeko.miru.adapter.http.createHardenedMediaServerHttpClient
import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.artwork.SystemDnsResolver
import app.hononeko.miru.domain.UrlRedactor
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.webhook.WebhookUrlSafety
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentLength
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import java.io.ByteArrayOutputStream
import java.net.URI
import java.net.URLEncoder
import java.nio.charset.StandardCharsets
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.min

private const val TAUTULLI_PROVIDER = "tautulli"
private const val TAUTULLI_API_V2_PATH = "/api/v2"
private const val MAX_API_KEY_LENGTH = 512
private const val DEFAULT_MAX_TAUTULLI_RESPONSE_BYTES = 32 * 1024 * 1024
private const val RESPONSE_READ_CHUNK_BYTES = 16 * 1024
private const val RESPONSE_INITIAL_BUFFER_CAP_BYTES = 256 * 1024
private const val DEFAULT_CONNECT_TIMEOUT_MS = 10_000L
private const val DEFAULT_REQUEST_TIMEOUT_MS = 30_000L
private const val MAX_RATE_LIMIT_RETRIES = 5
private const val MAX_TRANSIENT_RETRIES = 4
private const val DEFAULT_RETRY_AFTER_MS = 5_000L
private const val MIN_RETRY_AFTER_MS = 1_000L
private const val MAX_RETRY_AFTER_MS = 60_000L
private const val BASE_TRANSIENT_BACKOFF_MS = 1_000L
private const val MAX_TRANSIENT_BACKOFF_MS = 10_000L
private const val HTTP_REDIRECT_MIN = 300
private const val HTTP_REDIRECT_MAX = 399
private const val HTTP_TOO_MANY_REQUESTS = 429
private const val HTTP_BAD_GATEWAY = 502
private const val HTTP_SERVICE_UNAVAILABLE = 503
private const val HTTP_GATEWAY_TIMEOUT = 504
private const val MILLIS_PER_SECOND = 1_000L
private val URL_IN_ERROR_REGEX = Regex("""https?://[^\s"'<>]+""")

/**
 * Streaming read port over a live Tautulli HTTP API v2 instance.
 */
interface TautulliApiDataSource : AutoCloseable {
    suspend fun fetchUsers(): Either<MiruError, List<TautulliUserRow>>

    suspend fun fetchHistoryPage(
        start: Int,
        length: Int = DEFAULT_TAUTULLI_API_PAGE_SIZE,
    ): Either<MiruError, TautulliApiHistoryPage>
}

/**
 * Factory creating a validated, origin-pinned [TautulliApiDataSource] for transient credentials.
 */
fun interface TautulliApiDataSourceFactory {
    fun create(
        baseUrl: String,
        apiKey: String,
    ): Either<MiruError, TautulliApiDataSource>
}

/**
 * Hardened Ktor client for Tautulli's `/api/v2` endpoint (`get_users` and paginated `get_history`).
 *
 * Validates base URLs with [WebhookUrlSafety] (blocking loopback, link-local, cloud metadata,
 * unspecified, and multicast/reserved targets while permitting LAN and Kubernetes cluster hosts),
 * disables HTTP redirects, enforces [ServerOriginGuard], and scrubs API keys from all error outputs.
 */
class TautulliApiClient internal constructor(
    private val normalizedBaseUrl: String,
    private val apiKey: String,
    private val httpClient: HttpClient,
    private val host: String = URI(normalizedBaseUrl).host.orEmpty(),
    private val dnsResolver: DnsResolver = SystemDnsResolver,
    private val validateSsrfDns: Boolean = false,
    private val maxResponseBytes: Int = DEFAULT_MAX_TAUTULLI_RESPONSE_BYTES,
    private val clock: () -> Long = System::currentTimeMillis,
    private val delayFn: suspend (Long) -> Unit = { ms -> delay(ms) },
) : TautulliApiDataSource {
    override suspend fun fetchUsers(): Either<MiruError, List<TautulliUserRow>> =
        either {
            val data = callCommand(cmd = "get_users").bind()
            val array =
                data as? JsonArray
                    ?: raise(
                        MiruError.ValidationError(
                            message =
                                "Unexpected response from Tautulli get_users: expected a JSON array in response.data. " +
                                    "Verify the base URL points to a running Tautulli instance.",
                            fieldErrors = mapOf("baseUrl" to "invalid Tautulli get_users response"),
                        ),
                    )
            ensure(array.size <= MAX_TAUTULLI_USERS) {
                MiruError.ValidationError(
                    message = "Tautulli returned more than the maximum supported user count ($MAX_TAUTULLI_USERS)",
                )
            }
            array.mapNotNull { element ->
                val obj = element as? JsonObject ?: return@mapNotNull null
                TautulliUserRow(
                    userId = obj.str("user_id"),
                    username = obj.str("username"),
                    friendlyName = obj.str("friendly_name"),
                    email = obj.str("email"),
                    thumb = obj.str("thumb"),
                    isAdmin = obj.boolFlag("is_admin"),
                )
            }
        }

    override suspend fun fetchHistoryPage(
        start: Int,
        length: Int,
    ): Either<MiruError, TautulliApiHistoryPage> =
        either {
            val boundedStart = start.coerceAtLeast(0)
            val boundedLength = length.coerceIn(1, DEFAULT_TAUTULLI_API_PAGE_SIZE)
            val data =
                callCommand(
                    cmd = "get_history",
                    params =
                        mapOf(
                            "grouping" to "1",
                            "include_activity" to "0",
                            "order_column" to "date",
                            "order_dir" to "asc",
                            "start" to boundedStart.toString(),
                            "length" to boundedLength.toString(),
                        ),
                ).bind()
            val obj =
                data as? JsonObject
                    ?: raise(
                        MiruError.ValidationError(
                            message = "Unexpected response from Tautulli get_history: expected a JSON object in response.data.",
                            fieldErrors = mapOf("baseUrl" to "invalid Tautulli get_history response"),
                        ),
                    )
            val rowsArray =
                obj["data"] as? JsonArray
                    ?: raise(
                        MiruError.ValidationError(
                            message = "Unexpected response from Tautulli get_history: missing 'data' array.",
                            fieldErrors = mapOf("baseUrl" to "missing Tautulli get_history data array"),
                        ),
                    )
            val rows =
                rowsArray.mapNotNull { element ->
                    val rowObj = element as? JsonObject ?: return@mapNotNull null
                    parseHistoryRow(rowObj)
                }
            TautulliApiHistoryPage(
                recordsFiltered = obj.intOrNull("recordsFiltered"),
                recordsTotal = obj.intOrNull("recordsTotal"),
                rows = rows,
            )
        }

    override fun close() {
        httpClient.close()
    }

    private suspend fun callCommand(
        cmd: String,
        params: Map<String, String> = emptyMap(),
    ): Either<MiruError, JsonElement> =
        either {
            val rawBody = fetchJsonText(cmd = cmd, params = params).bind()
            decodeEnvelopeData(rawBody = rawBody, cmd = cmd).bind()
        }

    private sealed interface FetchOutcome {
        data class Success(
            val body: String,
        ) : FetchOutcome

        data class RateLimited(
            val retryAfterHeader: String?,
        ) : FetchOutcome

        data object TransientRetry : FetchOutcome

        data class Failure(
            val error: MiruError,
        ) : FetchOutcome
    }

    private suspend fun fetchJsonText(
        cmd: String,
        params: Map<String, String>,
    ): Either<MiruError, String> =
        either {
            var rateLimitAttempts = 0
            var transientAttempts = 0
            val endpointUrl = "$normalizedBaseUrl$TAUTULLI_API_V2_PATH"

            while (true) {
                currentCoroutineContext().ensureActive()
                if (validateSsrfDns) {
                    validateHostDns(host = host, dnsResolver = dnsResolver).bind()
                }
                val outcome = executeGetBounded(endpointUrl = endpointUrl, cmd = cmd, params = params)
                when (outcome) {
                    is FetchOutcome.Success -> return@either outcome.body
                    is FetchOutcome.RateLimited -> {
                        if (rateLimitAttempts >= MAX_RATE_LIMIT_RETRIES) {
                            raise(
                                MiruError.UpstreamUnavailable(
                                    provider = TAUTULLI_PROVIDER,
                                    message = "Tautulli API rate limit (HTTP 429) exceeded after $MAX_RATE_LIMIT_RETRIES retries",
                                ),
                            )
                        }
                        rateLimitAttempts++
                        delayFn(parseRetryAfterMs(outcome.retryAfterHeader, clock()))
                    }

                    is FetchOutcome.TransientRetry -> {
                        if (transientAttempts < MAX_TRANSIENT_RETRIES) {
                            transientAttempts++
                            val backoffMs =
                                min(BASE_TRANSIENT_BACKOFF_MS shl (transientAttempts - 1), MAX_TRANSIENT_BACKOFF_MS)
                            delayFn(backoffMs)
                        } else {
                            raise(
                                MiruError.UpstreamUnavailable(
                                    provider = TAUTULLI_PROVIDER,
                                    message = "Tautulli API request ($cmd) failed after $MAX_TRANSIENT_RETRIES retries",
                                ),
                            )
                        }
                    }

                    is FetchOutcome.Failure -> {
                        if (outcome.error is MiruError.UpstreamUnavailable &&
                            outcome.error.message.startsWith("Failed to reach Tautulli:") &&
                            transientAttempts < MAX_TRANSIENT_RETRIES
                        ) {
                            transientAttempts++
                            val backoffMs =
                                min(BASE_TRANSIENT_BACKOFF_MS shl (transientAttempts - 1), MAX_TRANSIENT_BACKOFF_MS)
                            delayFn(backoffMs)
                        } else {
                            raise(outcome.error)
                        }
                    }
                }
            }
            @Suppress("UNREACHABLE_CODE")
            error("unreachable")
        }

    private suspend fun executeGetBounded(
        endpointUrl: String,
        cmd: String,
        params: Map<String, String>,
    ): FetchOutcome =
        try {
            httpClient
                .prepareGet(endpointUrl) {
                    header(HttpHeaders.Accept, "application/json")
                    parameter("apikey", apiKey)
                    parameter("cmd", cmd)
                    for ((key, value) in params) {
                        parameter(key, value)
                    }
                }.execute { response ->
                    val status = response.status.value
                    when {
                        status in 200..299 ->
                            readBoundedBodyText(response, cmd).fold(
                                ifLeft = { FetchOutcome.Failure(it) },
                                ifRight = { FetchOutcome.Success(it) },
                            )

                        status == HttpStatusCode.Unauthorized.value || status == HttpStatusCode.Forbidden.value ->
                            FetchOutcome.Failure(
                                MiruError.UpstreamAuthError(
                                    provider = TAUTULLI_PROVIDER,
                                    message = "Tautulli rejected the API key (HTTP $status)",
                                    detail =
                                        "Tautulli rejected the API key. Check the key under " +
                                            "Settings → Web Interface → API Key in Tautulli.",
                                ),
                            )

                        status == HttpStatusCode.NotFound.value ->
                            FetchOutcome.Failure(
                                MiruError.ValidationError(
                                    message =
                                        "Tautulli API endpoint ($TAUTULLI_API_V2_PATH) was not found. " +
                                            "Verify the base URL (including any reverse-proxy subpath).",
                                    fieldErrors = mapOf("baseUrl" to "Tautulli API v2 endpoint not found"),
                                ),
                            )

                        status in HTTP_REDIRECT_MIN..HTTP_REDIRECT_MAX ->
                            FetchOutcome.Failure(
                                MiruError.UpstreamUnavailable(
                                    provider = TAUTULLI_PROVIDER,
                                    message =
                                        "Tautulli returned an unexpected redirect (HTTP $status). " +
                                            "Check whether the base URL should use https:// or include a subpath.",
                                ),
                            )

                        status == HTTP_TOO_MANY_REQUESTS ->
                            FetchOutcome.RateLimited(response.headers[HttpHeaders.RetryAfter])

                        status in setOf(HTTP_BAD_GATEWAY, HTTP_SERVICE_UNAVAILABLE, HTTP_GATEWAY_TIMEOUT) ->
                            FetchOutcome.TransientRetry

                        else ->
                            FetchOutcome.Failure(
                                MiruError.UpstreamUnavailable(
                                    provider = TAUTULLI_PROVIDER,
                                    message = "Tautulli API request ($cmd) failed with HTTP $status",
                                ),
                            )
                    }
                }
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: ServerOriginViolationException) {
            FetchOutcome.Failure(
                MiruError.ValidationError(
                    message = sanitizeSecret(ex.message ?: "Blocked outbound Tautulli request to unexpected origin"),
                    fieldErrors = mapOf("baseUrl" to "origin mismatch"),
                ),
            )
        } catch (ex: Exception) {
            FetchOutcome.Failure(
                MiruError.UpstreamUnavailable(
                    provider = TAUTULLI_PROVIDER,
                    message = "Failed to reach Tautulli: ${sanitizeSecret(ex.message ?: ex::class.simpleName.orEmpty())}",
                ),
            )
        }

    private suspend fun readBoundedBodyText(
        response: HttpResponse,
        cmd: String,
    ): Either<MiruError, String> {
        val declaredLength = response.contentLength()
        if (declaredLength != null && declaredLength > maxResponseBytes) {
            return Either.Left(
                MiruError.UpstreamUnavailable(
                    provider = TAUTULLI_PROVIDER,
                    message = "Tautulli API ($cmd) response exceeded maximum supported size ($maxResponseBytes bytes)",
                ),
            )
        }
        return try {
            val channel = response.bodyAsChannel()
            val initialCapacity =
                declaredLength
                    ?.coerceIn(0L, maxResponseBytes.toLong())
                    ?.toInt()
                    ?.coerceAtMost(RESPONSE_INITIAL_BUFFER_CAP_BYTES)
                    ?: RESPONSE_READ_CHUNK_BYTES
            val output = ByteArrayOutputStream(initialCapacity)
            val buffer = ByteArray(RESPONSE_READ_CHUNK_BYTES)
            var total = 0
            while (true) {
                val read = channel.readAvailable(buffer, 0, buffer.size)
                if (read <= 0) break
                total += read
                if (total > maxResponseBytes) {
                    return Either.Left(
                        MiruError.UpstreamUnavailable(
                            provider = TAUTULLI_PROVIDER,
                            message = "Tautulli API ($cmd) response exceeded maximum supported size ($maxResponseBytes bytes)",
                        ),
                    )
                }
                output.write(buffer, 0, read)
            }
            Either.Right(output.toString(StandardCharsets.UTF_8))
        } catch (ex: CancellationException) {
            throw ex
        } catch (ex: Exception) {
            Either.Left(
                MiruError.UpstreamUnavailable(
                    provider = TAUTULLI_PROVIDER,
                    message = "Failed to read Tautulli response body: ${sanitizeSecret(ex.message ?: "I/O error")}",
                ),
            )
        }
    }

    private fun decodeEnvelopeData(
        rawBody: String,
        cmd: String,
    ): Either<MiruError, JsonElement> =
        either {
            val root =
                Either
                    .catch { Json.parseToJsonElement(rawBody) }
                    .mapLeft { ex ->
                        MiruError.UpstreamUnavailable(
                            provider = TAUTULLI_PROVIDER,
                            message =
                                "Invalid JSON payload from Tautulli $cmd endpoint: ${sanitizeSecret(ex.message.orEmpty())}",
                        )
                    }.bind()
            val rootObj =
                root as? JsonObject
                    ?: raise(
                        MiruError.ValidationError(
                            message = "Unexpected response from Tautulli API ($cmd): expected a JSON object envelope.",
                            fieldErrors = mapOf("baseUrl" to "invalid Tautulli API response"),
                        ),
                    )
            val responseObj =
                rootObj["response"] as? JsonObject
                    ?: raise(
                        MiruError.ValidationError(
                            message =
                                "Unexpected response from Tautulli API ($cmd): missing 'response' object. " +
                                    "Verify the base URL points to a running Tautulli instance.",
                            fieldErrors = mapOf("baseUrl" to "missing Tautulli 'response' envelope"),
                        ),
                    )
            val result = responseObj.str("result")?.lowercase()
            if (result != "success") {
                val rawMessage = sanitizeSecret(responseObj.str("message").orEmpty())
                val looksLikeAuthError =
                    rawMessage.contains("apikey", ignoreCase = true) ||
                        rawMessage.contains("api key", ignoreCase = true) ||
                        rawMessage.contains("authentication", ignoreCase = true) ||
                        rawMessage.contains("unauthorized", ignoreCase = true)
                if (looksLikeAuthError) {
                    raise(
                        MiruError.UpstreamAuthError(
                            provider = TAUTULLI_PROVIDER,
                            message = "Tautulli rejected the API key: ${rawMessage.ifBlank { "Invalid apikey" }}",
                            detail =
                                "Tautulli rejected the API key. Check the key under Settings → Web Interface → API Key in Tautulli.",
                        ),
                    )
                }
                raise(
                    MiruError.UpstreamUnavailable(
                        provider = TAUTULLI_PROVIDER,
                        message =
                            "Tautulli API ($cmd) returned an error: " +
                                rawMessage.ifBlank { result ?: "unknown error" },
                    ),
                )
            }
            responseObj["data"]
                ?: raise(
                    MiruError.ValidationError(
                        message = "Unexpected response from Tautulli API ($cmd): missing 'response.data'.",
                        fieldErrors = mapOf("baseUrl" to "missing Tautulli response.data"),
                    ),
                )
        }

    private fun parseHistoryRow(obj: JsonObject): TautulliApiHistoryRow =
        TautulliApiHistoryRow(
            referenceId = obj.longOrNull("reference_id"),
            rowId = obj.longOrNull("row_id"),
            id = obj.longOrNull("id"),
            date = obj.longOrNull("date"),
            started = obj.longOrNull("started"),
            stopped = obj.longOrNull("stopped"),
            playDurationSec = obj.longOrNull("play_duration"),
            durationSec = obj.longOrNull("duration"),
            pausedCounterSec = obj.longOrNull("paused_counter"),
            percentComplete = obj.doubleOrNull("percent_complete"),
            watchedStatus = obj.doubleOrNull("watched_status"),
            userId = obj.str("user_id"),
            user = obj.str("user"),
            friendlyName = obj.str("friendly_name"),
            ratingKey = obj.str("rating_key"),
            mediaType = obj.str("media_type"),
            sectionId = obj.str("section_id"),
            title = obj.str("title"),
            parentTitle = obj.str("parent_title"),
            grandparentTitle = obj.str("grandparent_title"),
            fullTitle = obj.str("full_title"),
            parentMediaIndex = obj.intOrNull("parent_media_index"),
            mediaIndex = obj.intOrNull("media_index"),
            year = obj.intOrNull("year"),
            thumb = obj.str("thumb"),
            guid = obj.str("guid"),
            live = obj.boolFlag("live"),
            player = obj.str("player"),
            product = obj.str("product"),
            platform = obj.str("platform"),
            machineId = obj.str("machine_id"),
            ipAddress = obj.str("ip_address"),
            location = obj.str("location"),
            transcodeDecision = obj.str("transcode_decision"),
            state = obj.str("state"),
        )

    private fun sanitizeSecret(raw: String): String = sanitizeApiKeyInText(raw, apiKey)

    companion object {
        internal fun sanitizeApiKeyInText(
            raw: String,
            apiKey: String,
        ): String {
            var masked = raw
            if (apiKey.isNotBlank()) {
                masked = masked.replace(apiKey, "***")
                val encoded = URLEncoder.encode(apiKey, StandardCharsets.UTF_8)
                if (encoded != apiKey) {
                    masked = masked.replace(encoded, "***", ignoreCase = true)
                }
                val percentSpaceEncoded = encoded.replace("+", "%20")
                if (percentSpaceEncoded != encoded && percentSpaceEncoded != apiKey) {
                    masked = masked.replace(percentSpaceEncoded, "***", ignoreCase = true)
                }
            }
            return masked.replace(URL_IN_ERROR_REGEX) { match -> UrlRedactor.redactUrl(match.value) }
        }

        private fun validateHostDns(
            host: String,
            dnsResolver: DnsResolver,
        ): Either<MiruError, Unit> =
            WebhookUrlSafety
                .resolveAndValidateHost(host = host, dnsResolver = dnsResolver)
                .map { Unit }
                .mapLeft { err ->
                    when (err) {
                        is MiruError.ValidationError -> {
                            val detail = err.fieldErrors["url"] ?: err.message
                            MiruError.ValidationError(
                                message = "Invalid Tautulli URL: $detail",
                                fieldErrors = mapOf("baseUrl" to detail),
                            )
                        }

                        is MiruError.UpstreamUnavailable ->
                            MiruError.UpstreamUnavailable(
                                provider = TAUTULLI_PROVIDER,
                                message = "Failed to resolve Tautulli host '$host'",
                            )

                        else -> err
                    }
                }

        fun factory(
            engine: HttpClientEngine? = null,
            dnsResolver: DnsResolver = SystemDnsResolver,
            validateSsrfDns: Boolean = true,
            clock: () -> Long = System::currentTimeMillis,
            delayFn: suspend (Long) -> Unit = { ms -> delay(ms) },
        ): TautulliApiDataSourceFactory =
            TautulliApiDataSourceFactory { rawBaseUrl, rawApiKey ->
                create(
                    rawBaseUrl = rawBaseUrl,
                    rawApiKey = rawApiKey,
                    engine = engine,
                    dnsResolver = dnsResolver,
                    validateSsrfDns = validateSsrfDns,
                    clock = clock,
                    delayFn = delayFn,
                )
            }

        fun validateBaseUrlSyntax(rawBaseUrl: String): Either<MiruError.ValidationError, String> =
            either {
                val validated =
                    WebhookUrlSafety
                        .validateUrl(rawBaseUrl)
                        .mapLeft { err ->
                            val detail = err.fieldErrors["url"] ?: err.message
                            MiruError.ValidationError(
                                message = "Invalid Tautulli URL: $detail",
                                fieldErrors = mapOf("baseUrl" to detail),
                            )
                        }.bind()

                val uri =
                    Either.catch { URI(validated) }.getOrNull()
                        ?: raise(
                            MiruError.ValidationError(
                                message = "Invalid Tautulli URL: must be a valid http:// or https:// URL",
                                fieldErrors = mapOf("baseUrl" to "must be a valid http:// or https:// URL"),
                            ),
                        )
                ensure(uri.rawQuery == null && uri.rawFragment == null) {
                    MiruError.ValidationError(
                        message = "Invalid Tautulli URL: must not include query parameters or fragments",
                        fieldErrors = mapOf("baseUrl" to "must not include query parameters or fragments"),
                    )
                }

                val trimmed = validated.trimEnd('/')
                val rawPath = uri.rawPath.orEmpty().trimEnd('/')
                if (rawPath.endsWith(TAUTULLI_API_V2_PATH, ignoreCase = true)) {
                    trimmed.dropLast(TAUTULLI_API_V2_PATH.length)
                } else {
                    trimmed
                }
            }

        fun validateApiKey(rawApiKey: String): Either<MiruError.ValidationError, String> =
            either {
                val key = rawApiKey.trim()
                val valid =
                    key.isNotEmpty() &&
                        key.length <= MAX_API_KEY_LENGTH &&
                        key.none { it.isISOControl() || it.isWhitespace() }
                ensure(valid) {
                    MiruError.ValidationError(
                        message = "Tautulli API key must be a non-blank single-line key",
                        fieldErrors = mapOf("apiKey" to "must be a non-blank single-line key"),
                    )
                }
                key
            }

        fun validateCredentials(
            rawBaseUrl: String,
            rawApiKey: String,
            dnsResolver: DnsResolver = SystemDnsResolver,
            validateSsrfDns: Boolean = true,
        ): Either<MiruError, Pair<String, String>> =
            either {
                val normalizedUrl = validateBaseUrlSyntax(rawBaseUrl).bind()
                val apiKey = validateApiKey(rawApiKey).bind()
                if (validateSsrfDns) {
                    val host = URI(normalizedUrl).host.orEmpty()
                    validateHostDns(host = host, dnsResolver = dnsResolver).bind()
                }
                normalizedUrl to apiKey
            }

        @Suppress("LongParameterList")
        fun create(
            rawBaseUrl: String,
            rawApiKey: String,
            engine: HttpClientEngine? = null,
            dnsResolver: DnsResolver = SystemDnsResolver,
            validateSsrfDns: Boolean = true,
            maxResponseBytes: Int = DEFAULT_MAX_TAUTULLI_RESPONSE_BYTES,
            clock: () -> Long = System::currentTimeMillis,
            delayFn: suspend (Long) -> Unit = { ms -> delay(ms) },
        ): Either<MiruError, TautulliApiClient> =
            either {
                val (normalizedUrl, apiKey) =
                    validateCredentials(
                        rawBaseUrl = rawBaseUrl,
                        rawApiKey = rawApiKey,
                        dnsResolver = dnsResolver,
                        validateSsrfDns = validateSsrfDns,
                    ).bind()

                val origin =
                    ServerOrigin.fromHttpUrl(normalizedUrl)
                        ?: raise(
                            MiruError.ValidationError(
                                message = "Invalid Tautulli base URL origin",
                                fieldErrors = mapOf("baseUrl" to "invalid origin"),
                            ),
                        )

                val client =
                    createHardenedMediaServerHttpClient(engine = engine, connectTimeoutMs = DEFAULT_CONNECT_TIMEOUT_MS) {
                        followRedirects = false
                        install(HttpTimeout) {
                            connectTimeoutMillis = DEFAULT_CONNECT_TIMEOUT_MS
                            requestTimeoutMillis = DEFAULT_REQUEST_TIMEOUT_MS
                            socketTimeoutMillis = DEFAULT_REQUEST_TIMEOUT_MS
                        }
                        install(ServerOriginGuard) {
                            allowedOrigins = setOf(origin)
                            allowCookies = false
                        }
                    }

                TautulliApiClient(
                    normalizedBaseUrl = normalizedUrl,
                    apiKey = apiKey,
                    httpClient = client,
                    host = URI(normalizedUrl).host.orEmpty(),
                    dnsResolver = dnsResolver,
                    validateSsrfDns = validateSsrfDns,
                    maxResponseBytes = maxResponseBytes,
                    clock = clock,
                    delayFn = delayFn,
                )
            }

        internal fun parseRetryAfterMs(
            headerValue: String?,
            nowMs: Long,
        ): Long {
            val trimmed = headerValue?.trim()?.takeIf { it.isNotEmpty() } ?: return DEFAULT_RETRY_AFTER_MS
            trimmed.toLongOrNull()?.let { seconds ->
                val boundedSeconds = seconds.coerceIn(0L, MAX_RETRY_AFTER_MS / MILLIS_PER_SECOND)
                return (boundedSeconds * MILLIS_PER_SECOND).coerceIn(MIN_RETRY_AFTER_MS, MAX_RETRY_AFTER_MS)
            }
            val parsedDateMs =
                Either
                    .catch {
                        ZonedDateTime.parse(trimmed, DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()
                    }.getOrNull()
            return if (parsedDateMs != null) {
                (parsedDateMs - nowMs).coerceIn(MIN_RETRY_AFTER_MS, MAX_RETRY_AFTER_MS)
            } else {
                DEFAULT_RETRY_AFTER_MS
            }
        }
    }
}

private fun JsonObject.str(key: String): String? {
    val prim = this[key] as? JsonPrimitive ?: return null
    if (prim is JsonNull) return null
    val raw = prim.content.trim()
    return raw.takeIf { it.isNotEmpty() }
}

private fun JsonObject.longOrNull(key: String): Long? {
    val prim = this[key] as? JsonPrimitive ?: return null
    if (prim is JsonNull) return null
    prim.longOrNull?.let { return it }
    val raw = prim.content.trim()
    if (raw.isEmpty()) return null
    return raw.toLongOrNull() ?: raw.toDoubleOrNull()?.toLong()
}

private fun JsonObject.intOrNull(key: String): Int? {
    val prim = this[key] as? JsonPrimitive ?: return null
    if (prim is JsonNull) return null
    prim.intOrNull?.let { return it }
    val raw = prim.content.trim()
    if (raw.isEmpty()) return null
    return raw.toIntOrNull() ?: raw.toDoubleOrNull()?.toInt()
}

private fun JsonObject.doubleOrNull(key: String): Double? {
    val prim = this[key] as? JsonPrimitive ?: return null
    if (prim is JsonNull) return null
    prim.doubleOrNull?.takeIf { it.isFinite() }?.let { return it }
    val raw = prim.content.trim()
    return raw.toDoubleOrNull()?.takeIf { it.isFinite() }
}

private fun JsonObject.boolFlag(key: String): Boolean {
    val prim = this[key] as? JsonPrimitive ?: return false
    if (prim is JsonNull) return false
    prim.booleanOrNull?.let { return it }
    val raw = prim.content.trim().lowercase()
    return raw == "1" || raw == "true" || raw == "yes"
}
