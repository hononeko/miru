package app.hononeko.miru.importer.tracearr

import app.hononeko.miru.adapter.MediaServerUrlSafety
import app.hononeko.miru.adapter.http.ForbiddenErrorPolicy
import app.hononeko.miru.adapter.http.HardenedHttpClientFactory
import app.hononeko.miru.adapter.http.MediaServerHttpClient
import app.hononeko.miru.adapter.http.ServerOrigin
import app.hononeko.miru.adapter.http.ServerOriginGuard
import app.hononeko.miru.adapter.http.parseRetryAfterDelayMs
import app.hononeko.miru.adapter.http.readBoundedBodyText
import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.artwork.SystemDnsResolver
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.OutboundIpPolicy
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamFailureReason
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import org.slf4j.LoggerFactory
import java.time.Instant
import kotlin.math.min

private const val TRACEARR_PROVIDER = "tracearr"
private const val PUBLIC_API_V2_PREFIX = "/api/v2/public"
private const val MAX_PAGE_SIZE = 100
private const val MAX_TRACEARR_USER_PAGES = 500
private const val MAX_TRACEARR_HISTORY_PAGES = 10_000
private const val MAX_CONSECUTIVE_EMPTY_PAGES = 2
private const val DEFAULT_CONNECT_TIMEOUT_MS = 10_000L
private const val DEFAULT_REQUEST_TIMEOUT_MS = 30_000L
private const val DEFAULT_MIN_REQUEST_SPACING_MS = 260L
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
private const val MAX_TOKEN_LENGTH = 512
private const val DEFAULT_MAX_TRACEARR_RESPONSE_BYTES = 32 * 1024 * 1024
private const val MIN_COMPATIBLE_TRACEARR_MAJOR = 1
private const val MAX_TESTED_TRACEARR_MAJOR = 2
private val SEMVER_MAJOR_REGEX = Regex("""^[vV]?(\d+)\.(\d+)(?:\.(\d+))?""")
private val tracearrClientLogger = LoggerFactory.getLogger(TracearrPublicApiClient::class.java)

/**
 * [TracearrDataSource] backed by Tracearr's Public API v2 (`/api/v2/public`).
 *
 * Uses a hardened Ktor client with redirects disabled, strict [ServerOriginGuard] pinning,
 * proactive pacing below Tracearr's default 240 req/min ceiling, and reactive HTTP 429 / transient
 * 5xx retries.
 */
class TracearrPublicApiClient internal constructor(
    private val normalizedBaseUrl: String,
    private val apiToken: String,
    private val httpClient: HttpClient,
    private val dnsResolver: DnsResolver = SystemDnsResolver,
    private val validateSsrfDns: Boolean = false,
    private val maxResponseBytes: Int = DEFAULT_MAX_TRACEARR_RESPONSE_BYTES,
    private val minRequestSpacingMs: Long = DEFAULT_MIN_REQUEST_SPACING_MS,
    private val clock: () -> Long = System::currentTimeMillis,
    private val delayFn: suspend (Long) -> Unit = { ms -> delay(ms) },
) : TracearrDataSource {
    private val allowedOrigins: Set<ServerOrigin> = setOfNotNull(ServerOrigin.fromHttpUrl(normalizedBaseUrl))
    private val sharedHttp =
        MediaServerHttpClient(
            provider = TRACEARR_PROVIDER,
            displayName = "Tracearr",
            httpClient = httpClient,
            allowedOrigins = allowedOrigins,
            forbiddenPolicy = ForbiddenErrorPolicy.UPSTREAM_AUTH,
            sanitizeMessage = { raw -> sanitizeToken(raw.orEmpty()) },
            applyDefaultHeaders = { header(HttpHeaders.Authorization, "Bearer $apiToken") },
            maxRateLimitRetries = MAX_RATE_LIMIT_RETRIES,
            rateLimitBaseDelayMs = DEFAULT_RETRY_AFTER_MS,
            rateLimitMaxDelayMs = MAX_RETRY_AFTER_MS,
            rateLimitMinDelayMs = MIN_RETRY_AFTER_MS,
            enableGlobalRateLimitCooldown = false,
            clockMs = clock,
            sleepMs = delayFn,
        )
    private var lastRequestAtMs: Long = 0L

    override suspend fun inspect(): Either<MiruError, TracearrInspectSnapshot> =
        either {
            val rawBody =
                fetchJsonText(
                    path = "$PUBLIC_API_V2_PREFIX/servers",
                    isInspectEndpoint = true,
                    onRateLimitWait = {},
                ).bind()
            validateServersEnvelopeContract(rawBody).bind()
            val envelope = decodeJson<TracearrPublicServersEnvelope>(rawBody, "servers").bind()
            val version = envelope.tracearrVersion?.trim()?.takeIf { it.isNotEmpty() }
            validateTracearrVersionCompatibility(version).bind()
            TracearrInspectSnapshot(
                tracearrVersion = version,
                servers =
                    envelope.data.map { dto ->
                        TracearrSourceServer(
                            id = dto.serverId.trim(),
                            name = dto.serverName.trim(),
                            serverType = dto.serverType.trim().lowercase(),
                            historical = dto.historical,
                            version = dto.version?.trim()?.takeIf { it.isNotEmpty() },
                        )
                    },
            )
        }

    private fun validateServersEnvelopeContract(rawBody: String): Either<MiruError, Unit> =
        either {
            val root =
                Either
                    .catch { Json.parseToJsonElement(rawBody) }
                    .mapLeft { ex ->
                        MiruError.UpstreamUnavailable(
                            provider = TRACEARR_PROVIDER,
                            message =
                                "Invalid JSON payload from Tracearr servers endpoint: ${sanitizeToken(ex.message.orEmpty())}",
                            cause = ex,
                        )
                    }.bind()
            val isMalformedJsonLiteral =
                root is JsonPrimitive &&
                    !root.isString &&
                    root !is JsonNull &&
                    root.booleanOrNull == null &&
                    root.doubleOrNull == null
            if (isMalformedJsonLiteral) {
                raise(
                    MiruError.UpstreamUnavailable(
                        provider = TRACEARR_PROVIDER,
                        message = "Invalid JSON payload from Tracearr servers endpoint: unexpected literal",
                    ),
                )
            }
            val obj =
                root as? JsonObject
                    ?: raise(
                        MiruError.ValidationError(
                            message =
                                "Unexpected response from Tracearr Public API v2 ($PUBLIC_API_V2_PREFIX/servers): " +
                                    "expected a JSON object envelope.",
                            fieldErrors = mapOf("baseUrl" to "invalid Public API v2 response"),
                        ),
                    )
            ensure(obj["data"] is JsonArray) {
                MiruError.ValidationError(
                    message =
                        "Unexpected response from Tracearr Public API v2 ($PUBLIC_API_V2_PREFIX/servers): " +
                            "missing 'data' array. Verify the base URL points to a Tracearr instance supporting Public API v2.",
                    fieldErrors = mapOf("baseUrl" to "missing Public API v2 'data' array"),
                )
            }
        }

    private fun validateTracearrVersionCompatibility(version: String?): Either<MiruError, Unit> =
        either {
            if (version == null) return@either
            val match = SEMVER_MAJOR_REGEX.find(version)
            if (match == null) {
                tracearrClientLogger.warn(
                    "Tracearr reported non-SemVer version '{}'; proceeding with tolerant Public API v2 decoding",
                    version,
                )
                return@either
            }
            val major = match.groupValues[1].toIntOrNull() ?: return@either
            ensure(major >= MIN_COMPATIBLE_TRACEARR_MAJOR) {
                MiruError.ValidationError(
                    message =
                        "Tracearr version '$version' is incompatible with Public API v2 " +
                            "(requires Tracearr $MIN_COMPATIBLE_TRACEARR_MAJOR.x or $MAX_TESTED_TRACEARR_MAJOR.x).",
                    fieldErrors = mapOf("baseUrl" to "unsupported Tracearr version '$version'"),
                )
            }
            if (major > MAX_TESTED_TRACEARR_MAJOR) {
                tracearrClientLogger.warn(
                    "Tracearr reported version '{}' (newer than tested {}.x); proceeding with tolerant Public API v2 decoding",
                    version,
                    MAX_TESTED_TRACEARR_MAJOR,
                )
            }
        }

    override suspend fun fetchUsers(
        onRateLimitWait: (Long) -> Unit,
    ): Either<MiruError, List<TracearrSourceUserIdentity>> =
        either {
            val identities = mutableListOf<TracearrSourceUserIdentity>()
            var cursor: String? = null
            val seenCursors = hashSetOf<String>()
            var pages = 0
            var consecutiveEmptyPages = 0

            while (pages < MAX_TRACEARR_USER_PAGES) {
                currentCoroutineContext().ensureActive()
                pages++
                val params = buildMap {
                    put("include_removed", "true")
                    put("pageSize", MAX_PAGE_SIZE.toString())
                    if (cursor != null) put("cursor", cursor)
                }
                val rawBody =
                    fetchJsonText(
                        path = "$PUBLIC_API_V2_PREFIX/users",
                        queryParams = params,
                        isInspectEndpoint = false,
                        onRateLimitWait = onRateLimitWait,
                    ).bind()
                val envelope = decodeJson<TracearrPublicUsersEnvelope>(rawBody, "users").bind()
                for (dto in envelope.data) {
                    identities +=
                        TracearrSourceUserIdentity(
                            id = dto.id.trim(),
                            username = dto.username.trim(),
                            identityName = dto.identityName?.trim()?.takeIf { it.isNotEmpty() },
                            email = dto.email?.trim()?.takeIf { it.isNotEmpty() },
                            plexAccountId = dto.plexAccountId?.trim()?.takeIf { it.isNotEmpty() },
                            accounts =
                                dto.accounts.map { account ->
                                    TracearrSourceServerAccount(
                                        serverId = account.serverId.trim(),
                                        serverType = account.serverType.trim().lowercase(),
                                        serverUserId = account.serverUserId.trim(),
                                        externalUserId = account.externalUserId.trim(),
                                        username = account.username.trim(),
                                        removedAt = account.removedAt?.trim()?.takeIf { it.isNotEmpty() },
                                    )
                                },
                        )
                }

                val next = envelope.meta.nextCursor?.trim()?.takeIf { it.isNotEmpty() } ?: break
                ensure(seenCursors.add(next)) {
                    MiruError.UpstreamUnavailable(
                        provider = TRACEARR_PROVIDER,
                        message = "Tracearr /users pagination returned a duplicate cursor; aborting to avoid an infinite loop",
                    )
                }
                if (envelope.data.isEmpty()) {
                    consecutiveEmptyPages++
                    if (consecutiveEmptyPages >= MAX_CONSECUTIVE_EMPTY_PAGES) break
                } else {
                    consecutiveEmptyPages = 0
                }
                ensure(pages < MAX_TRACEARR_USER_PAGES) {
                    MiruError.UpstreamUnavailable(
                        provider = TRACEARR_PROVIDER,
                        message = "Tracearr /users pagination exceeded maximum page limit ($MAX_TRACEARR_USER_PAGES)",
                    )
                }
                cursor = next
            }
            identities
        }

    override suspend fun streamHistory(
        tracearrServerId: String,
        sinceMs: Long?,
        onRateLimitWait: (Long) -> Unit,
        onRow: suspend (TracearrSourceHistoryRow) -> Either<MiruError, Unit>,
    ): Either<MiruError, Unit> =
        either {
            val sinceIso = sinceMs?.let { Instant.ofEpochMilli(it).toString() }
            var cursor: String? = null
            val seenCursors = hashSetOf<String>()
            var pages = 0
            var consecutiveEmptyPages = 0

            while (pages < MAX_TRACEARR_HISTORY_PAGES) {
                currentCoroutineContext().ensureActive()
                pages++
                val params = buildMap {
                    put("server_id", tracearrServerId)
                    put("pageSize", MAX_PAGE_SIZE.toString())
                    if (sinceIso != null) put("since", sinceIso)
                    if (cursor != null) put("cursor", cursor)
                }
                val rawBody =
                    fetchJsonText(
                        path = "$PUBLIC_API_V2_PREFIX/history",
                        queryParams = params,
                        isInspectEndpoint = false,
                        onRateLimitWait = onRateLimitWait,
                    ).bind()
                val envelope = decodeJson<TracearrPublicHistoryEnvelope>(rawBody, "history").bind()
                for (dto in envelope.data) {
                    currentCoroutineContext().ensureActive()
                    onRow(dto.toSourceRow()).bind()
                }

                val next = envelope.meta.nextCursor?.trim()?.takeIf { it.isNotEmpty() } ?: break
                ensure(seenCursors.add(next)) {
                    MiruError.UpstreamUnavailable(
                        provider = TRACEARR_PROVIDER,
                        message = "Tracearr /history pagination returned a duplicate cursor; aborting to avoid an infinite loop",
                    )
                }
                if (envelope.data.isEmpty()) {
                    consecutiveEmptyPages++
                    if (consecutiveEmptyPages >= MAX_CONSECUTIVE_EMPTY_PAGES) break
                } else {
                    consecutiveEmptyPages = 0
                }
                ensure(pages < MAX_TRACEARR_HISTORY_PAGES) {
                    MiruError.UpstreamUnavailable(
                        provider = TRACEARR_PROVIDER,
                        message = "Tracearr /history pagination exceeded maximum page limit ($MAX_TRACEARR_HISTORY_PAGES)",
                    )
                }
                cursor = next
            }
        }

    override fun close() {
        httpClient.close()
    }

    private sealed interface FetchOutcome {
        data class Success(
            val body: String,
        ) : FetchOutcome

        data object TransientRetry : FetchOutcome

        data class Failure(
            val error: MiruError,
        ) : FetchOutcome
    }

    private suspend fun fetchJsonText(
        path: String,
        queryParams: Map<String, String> = emptyMap(),
        isInspectEndpoint: Boolean,
        onRateLimitWait: (Long) -> Unit,
    ): Either<MiruError, String> =
        either {
            var transientAttempts = 0
            val fullUrl = "$normalizedBaseUrl$path"

            while (true) {
                currentCoroutineContext().ensureActive()
                if (validateSsrfDns) {
                    MediaServerUrlSafety
                        .validateAndResolveBaseUrl(
                            rawUrl = normalizedBaseUrl,
                            fieldName = "baseUrl",
                            provider = TRACEARR_PROVIDER,
                            dnsResolver = dnsResolver,
                        ).map {}
                        .bind()
                }
                paceBeforeRequest()

                val outcome =
                    executeGetBounded(
                        fullUrl = fullUrl,
                        path = path,
                        queryParams = queryParams,
                        isInspectEndpoint = isInspectEndpoint,
                        onRateLimitWait = onRateLimitWait,
                    )
                when (outcome) {
                    is FetchOutcome.Success -> return@either outcome.body

                    is FetchOutcome.TransientRetry -> {
                        if (transientAttempts < MAX_TRANSIENT_RETRIES) {
                            transientAttempts++
                            val backoffMs =
                                min(BASE_TRANSIENT_BACKOFF_MS shl (transientAttempts - 1), MAX_TRANSIENT_BACKOFF_MS)
                            delayFn(backoffMs)
                        } else {
                            raise(
                                MiruError.UpstreamUnavailable(
                                    provider = TRACEARR_PROVIDER,
                                    message = "Tracearr API request to $path failed after $MAX_TRANSIENT_RETRIES retries",
                                ),
                            )
                        }
                    }

                    is FetchOutcome.Failure -> {
                        if (outcome.error is MiruError.UpstreamUnavailable &&
                            outcome.error.message.startsWith("Failed to reach Tracearr:") &&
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

    private suspend fun paceBeforeRequest() {
        if (minRequestSpacingMs <= 0L) return
        val now = clock()
        if (lastRequestAtMs > 0L) {
            val elapsed = now - lastRequestAtMs
            val wait = minRequestSpacingMs - elapsed
            if (wait > 0L) {
                delayFn(wait)
            }
        }
        lastRequestAtMs = clock()
    }

    private suspend fun executeGetBounded(
        fullUrl: String,
        path: String,
        queryParams: Map<String, String>,
        isInspectEndpoint: Boolean,
        onRateLimitWait: (Long) -> Unit,
    ): FetchOutcome =
        sharedHttp
            .executeStreamingRaw(
                url = fullUrl,
                method = HttpMethod.Get,
                operation = path,
                notFoundResource = "Tracearr API endpoint",
                onRateLimitWait = onRateLimitWait,
                onResponse = { response ->
                    val status = response.status.value
                    Either.Right(
                        when {
                            status in 200..299 ->
                                readBoundedBodyText(
                                    response = response,
                                    provider = TRACEARR_PROVIDER,
                                    maxBytes = maxResponseBytes,
                                    payloadLabel = "Tracearr API response for $path",
                                    sanitizeMessage = { sanitizeToken(it ?: "I/O error") },
                                ).fold(
                                    ifLeft = { err ->
                                        val mapped =
                                            if (err is MiruError.UpstreamUnavailable &&
                                                err.reason == UpstreamFailureReason.PAYLOAD_TOO_LARGE
                                            ) {
                                                err.copy(
                                                    message =
                                                        "Tracearr API response for $path exceeded maximum supported size " +
                                                            "($maxResponseBytes bytes)",
                                                )
                                            } else {
                                                err
                                            }
                                        FetchOutcome.Failure(mapped)
                                    },
                                    ifRight = { FetchOutcome.Success(it) },
                                )

                            status == HttpStatusCode.Unauthorized.value || status == HttpStatusCode.Forbidden.value ->
                                FetchOutcome.Failure(
                                    MiruError.UpstreamAuthError(
                                        provider = TRACEARR_PROVIDER,
                                        message = "Tracearr rejected the Public API token (HTTP $status)",
                                        detail =
                                            "Tracearr rejected the Public API token. Generate a valid Public API key " +
                                                "under Settings → API Keys in Tracearr.",
                                    ),
                                )

                            status == HttpStatusCode.NotFound.value && isInspectEndpoint ->
                                FetchOutcome.Failure(
                                    MiruError.ValidationError(
                                        message =
                                            "Tracearr Public API v2 ($PUBLIC_API_V2_PREFIX/servers) was not found. " +
                                                "Upgrade Tracearr to a version that supports Public API v2, or verify the base URL " +
                                                "(including any reverse-proxy subpath).",
                                        fieldErrors = mapOf("baseUrl" to "Public API v2 endpoint not found"),
                                    ),
                                )

                            status in HTTP_REDIRECT_MIN..HTTP_REDIRECT_MAX ->
                                FetchOutcome.Failure(
                                    MiruError.UpstreamUnavailable(
                                        provider = TRACEARR_PROVIDER,
                                        message =
                                            "Tracearr returned an unexpected redirect (HTTP $status). " +
                                                "Check whether the base URL should use https:// or include a subpath.",
                                    ),
                                )

                            status == HTTP_TOO_MANY_REQUESTS ->
                                FetchOutcome.Failure(
                                    MiruError.UpstreamUnavailable(
                                        provider = TRACEARR_PROVIDER,
                                        message =
                                            "Tracearr Public API rate limit (HTTP 429) exceeded " +
                                                "after $MAX_RATE_LIMIT_RETRIES retries",
                                    ),
                                )

                            status in setOf(HTTP_BAD_GATEWAY, HTTP_SERVICE_UNAVAILABLE, HTTP_GATEWAY_TIMEOUT) ->
                                FetchOutcome.TransientRetry

                            else ->
                                FetchOutcome.Failure(
                                    MiruError.UpstreamUnavailable(
                                        provider = TRACEARR_PROVIDER,
                                        message = "Tracearr API request to $path failed with HTTP $status",
                                    ),
                                )
                        },
                    )
                },
            ) {
                header(HttpHeaders.Accept, "application/json")
                for ((key, value) in queryParams) {
                    parameter(key, value)
                }
            }.fold(
                ifLeft = { err ->
                    val detail = sanitizeToken(err.message)
                    val mapped =
                        if (detail.contains("unexpected origin", ignoreCase = true)) {
                            MiruError.ValidationError(
                                message = detail,
                                fieldErrors = mapOf("baseUrl" to "origin mismatch"),
                            )
                        } else {
                            MiruError.UpstreamUnavailable(
                                provider = TRACEARR_PROVIDER,
                                message = "Failed to reach Tracearr: $detail",
                                cause = null,
                            )
                        }
                    FetchOutcome.Failure(mapped)
                },
                ifRight = { it },
            )

    private inline fun <reified T> decodeJson(
        rawBody: String,
        resourceLabel: String,
    ): Either<MiruError, T> =
        try {
            Either.Right(MiruJson.decodeFromString<T>(rawBody))
        } catch (ex: SerializationException) {
            Either.Left(
                MiruError.UpstreamUnavailable(
                    provider = TRACEARR_PROVIDER,
                    message = "Unexpected JSON payload from Tracearr $resourceLabel endpoint: ${sanitizeToken(ex.message.orEmpty())}",
                ),
            )
        } catch (ex: IllegalArgumentException) {
            Either.Left(
                MiruError.UpstreamUnavailable(
                    provider = TRACEARR_PROVIDER,
                    message = "Invalid JSON payload from Tracearr $resourceLabel endpoint: ${sanitizeToken(ex.message.orEmpty())}",
                ),
            )
        }

    private fun sanitizeToken(raw: String): String =
        if (apiToken.isNotBlank()) raw.replace(apiToken, "***") else raw

    companion object {
        fun factory(
            engine: HttpClientEngine? = null,
            dnsResolver: DnsResolver = SystemDnsResolver,
            validateSsrfDns: Boolean = true,
            minRequestSpacingMs: Long = DEFAULT_MIN_REQUEST_SPACING_MS,
            clock: () -> Long = System::currentTimeMillis,
            delayFn: suspend (Long) -> Unit = { ms -> delay(ms) },
        ): TracearrDataSourceFactory =
            TracearrDataSourceFactory { rawBaseUrl, rawToken ->
                create(
                    rawBaseUrl = rawBaseUrl,
                    rawApiToken = rawToken,
                    engine = engine,
                    dnsResolver = dnsResolver,
                    validateSsrfDns = validateSsrfDns,
                    minRequestSpacingMs = minRequestSpacingMs,
                    clock = clock,
                    delayFn = delayFn,
                )
            }

        @Suppress("LongParameterList")
        fun create(
            rawBaseUrl: String,
            rawApiToken: String,
            engine: HttpClientEngine? = null,
            dnsResolver: DnsResolver = SystemDnsResolver,
            validateSsrfDns: Boolean = true,
            maxResponseBytes: Int = DEFAULT_MAX_TRACEARR_RESPONSE_BYTES,
            minRequestSpacingMs: Long = DEFAULT_MIN_REQUEST_SPACING_MS,
            clock: () -> Long = System::currentTimeMillis,
            delayFn: suspend (Long) -> Unit = { ms -> delay(ms) },
        ): Either<MiruError, TracearrPublicApiClient> =
            either {
                val normalizedUrl =
                    if (validateSsrfDns) {
                        MediaServerUrlSafety
                            .validateAndResolveBaseUrl(
                                rawUrl = rawBaseUrl,
                                fieldName = "baseUrl",
                                provider = TRACEARR_PROVIDER,
                                dnsResolver = dnsResolver,
                            ).bind()
                    } else {
                        MediaServerUrlSafety
                            .validateBaseUrlSyntax(
                                rawUrl = rawBaseUrl,
                                fieldName = "baseUrl",
                            ).bind()
                    }

                val token = rawApiToken.trim()
                ensure(token.isNotEmpty() && token.length <= MAX_TOKEN_LENGTH && token.none { it.isISOControl() || it.isWhitespace() }) {
                    MiruError.ValidationError(
                        message = "Tracearr API token must be a non-blank single-line token",
                        fieldErrors = mapOf("apiToken" to "must be a non-blank single-line token"),
                    )
                }

                val origin =
                    ServerOrigin.fromHttpUrl(normalizedUrl)
                        ?: raise(
                            MiruError.ValidationError(
                                message = "Invalid Tracearr base URL origin",
                                fieldErrors = mapOf("baseUrl" to "invalid origin"),
                            ),
                        )

                val client =
                    HardenedHttpClientFactory.createKtorClient(
                        engine = engine,
                        policy = OutboundIpPolicy.ALLOW_PRIVATE_AND_LOOPBACK,
                        dnsResolver = if (validateSsrfDns) dnsResolver else SystemDnsResolver,
                        targetLabel = "Tracearr",
                        fieldName = "baseUrl",
                        provider = TRACEARR_PROVIDER,
                        connectTimeoutMs = DEFAULT_CONNECT_TIMEOUT_MS,
                    ) {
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

                TracearrPublicApiClient(
                    normalizedBaseUrl = normalizedUrl,
                    apiToken = token,
                    httpClient = client,
                    dnsResolver = dnsResolver,
                    validateSsrfDns = validateSsrfDns,
                    maxResponseBytes = maxResponseBytes,
                    minRequestSpacingMs = minRequestSpacingMs,
                    clock = clock,
                    delayFn = delayFn,
                )
            }

        fun parseRetryAfterMs(
            headerValue: String?,
            nowMs: Long,
        ): Long {
            val trimmed = headerValue?.trim()?.takeIf { it.isNotEmpty() } ?: return DEFAULT_RETRY_AFTER_MS
            trimmed.toLongOrNull()?.let { seconds ->
                val boundedSeconds = seconds.coerceIn(0L, MAX_RETRY_AFTER_MS / MILLIS_PER_SECOND)
                return (boundedSeconds * MILLIS_PER_SECOND).coerceIn(MIN_RETRY_AFTER_MS, MAX_RETRY_AFTER_MS)
            }
            return parseRetryAfterDelayMs(
                retryAfterHeader = trimmed,
                attempt = 0,
                nowMs = nowMs,
                baseDelayMs = DEFAULT_RETRY_AFTER_MS,
                maxDelayMs = MAX_RETRY_AFTER_MS,
                minDelayMs = MIN_RETRY_AFTER_MS,
            )
        }
    }
}

private fun TracearrPublicHistoryDto.toSourceRow(): TracearrSourceHistoryRow =
    TracearrSourceHistoryRow(
        id = id,
        referenceId = referenceId,
        serverId = serverId,
        serverType = serverType,
        state = state,
        mediaType = mediaType,
        mediaTitle = mediaTitle,
        showTitle = showTitle,
        seasonNumber = seasonNumber,
        episodeNumber = episodeNumber,
        year = year,
        artistName = artistName,
        albumName = albumName,
        trackNumber = trackNumber,
        discNumber = discNumber,
        thumbPath = thumbPath,
        durationMs = durationMs,
        progressMs = progressMs,
        totalDurationMs = totalDurationMs,
        percentComplete = percentComplete,
        startedAt = startedAt,
        stoppedAt = stoppedAt,
        watched = watched,
        device = device,
        player = player,
        product = product,
        platform = platform,
        isTranscode = isTranscode,
        videoDecision = videoDecision,
        audioDecision = audioDecision,
        bitrate = bitrate,
        resolution = resolution,
        sourceVideoCodec = sourceVideoCodec,
        sourceAudioCodec = sourceAudioCodec,
        sourceAudioChannels = sourceAudioChannels,
        sourceVideoWidth = sourceVideoWidth,
        sourceVideoHeight = sourceVideoHeight,
        sourceVideoDetails = sourceVideoDetails,
        sourceAudioDetails = sourceAudioDetails,
        streamVideoCodec = streamVideoCodec,
        streamAudioCodec = streamAudioCodec,
        streamVideoDetails = streamVideoDetails,
        streamAudioDetails = streamAudioDetails,
        transcodeInfo = transcodeInfo,
        subtitleInfo = subtitleInfo,
        mediaId = mediaId,
        ratingKey = ratingKey,
        libraryId = libraryId,
        user =
            user?.let {
                TracearrHistoryUserRef(
                    id = it.id,
                    serverUserId = it.serverUserId,
                    username = it.username,
                    thumbUrl = it.thumbUrl,
                )
            },
    )
