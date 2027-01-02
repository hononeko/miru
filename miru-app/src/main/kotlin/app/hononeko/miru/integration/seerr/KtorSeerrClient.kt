package app.hononeko.miru.integration.seerr

import app.hononeko.miru.adapter.http.readBoundedBodyText
import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.artwork.SystemDnsResolver
import app.hononeko.miru.canonical.CanonicalExternalUrl
import app.hononeko.miru.canonical.CanonicalRequestMediaType
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamAuthReason
import app.hononeko.miru.domain.UrlRedactor
import app.hononeko.miru.domain.error.UpstreamFailureReason
import app.hononeko.miru.integration.ExternalIntegrationTestResult
import app.hononeko.miru.integration.ExternalMediaRequestPage
import app.hononeko.miru.integration.MediaRequestClientPort
import app.hononeko.miru.integration.SeerrWebhookAgentSettings
import app.hononeko.miru.integration.SeerrWebhookSettingsPort
import app.hononeko.miru.integration.SeerrWebhookTestResult
import app.hononeko.miru.integration.http.ExternalIntegrationHttpClient
import app.hononeko.miru.integration.http.ExternalIntegrationHttpClientConfig
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.request.header
import io.ktor.client.request.prepareDelete
import io.ktor.client.request.prepareGet
import io.ktor.client.request.preparePost
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.delay
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

private const val SEERR_PROVIDER = "seerr"
private const val HEADER_SEERR_API_KEY = "X-Api-Key"
private const val MAX_PAGE_SIZE = 200
private const val SERVER_ERROR_MIN_STATUS = 500
private const val DEFAULT_MAX_RESPONSE_BODY_BYTES = 16 * 1024 * 1024
private const val MAX_STATUS_RESPONSE_BODY_BYTES = 64 * 1024
private const val MAX_MEDIA_DETAILS_RESPONSE_BODY_BYTES = 4 * 1024 * 1024
private const val MAX_ERROR_DETAIL_LENGTH = 240
private const val MAX_DIALECT_CACHE_ENTRIES = 64
private val AUTH_SCHEME_PREFIX_REGEX = Regex("^[A-Za-z]+\\s+")

/**
 * Concrete Ktor outbound adapter for Seerr / Overseerr / Jellyseerr API v1 implementing
 * [MediaRequestClientPort] on top of [ExternalIntegrationHttpClient] (ADR-003 / MRU-263).
 */
class KtorSeerrClient(
    private val engineProvider: () -> HttpClientEngine? = { null },
    private val dnsResolver: DnsResolver = SystemDnsResolver,
    private val validateSsrfDns: Boolean = true,
    private val httpConfig: ExternalIntegrationHttpClientConfig = ExternalIntegrationHttpClientConfig(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val delayFn: suspend (Long) -> Unit = { ms -> delay(ms) },
    private val maxResponseBodyBytes: Int = DEFAULT_MAX_RESPONSE_BODY_BYTES,
) : MediaRequestClientPort,
    SeerrWebhookSettingsPort {
    private val legacyDoubleEncodeJsonPayload = ConcurrentHashMap<String, Boolean>()

    override suspend fun testConnection(
        baseUrl: String,
        apiKey: String,
    ): Either<MiruError, ExternalIntegrationTestResult> =
        either {
            val trimmedKey = validateApiKey(apiKey).bind()
            val http = createHttpClient(baseUrl).bind()
            http.use { client ->
                // /api/v1/status is unauthenticated in Seerr, so probe an authenticated endpoint first.
                val authUrl = client.buildUrl("/api/v1/request?take=1&skip=0").bind()
                executeGetJson<SeerrRequestsPageDto>(
                    client = client,
                    url = authUrl,
                    apiKey = trimmedKey,
                    context = "verifying credentials",
                ).map {}.bind()

                val version = fetchBestEffortVersion(client, trimmedKey)
                val message =
                    if (version != null) {
                        "Connected to Seerr v$version"
                    } else {
                        "Connected to Seerr"
                    }
                ExternalIntegrationTestResult(
                    ok = true,
                    version = version,
                    message = message,
                )
            }
        }

    override suspend fun fetchRequestsPage(
        baseUrl: String,
        apiKey: String,
        take: Int,
        skip: Int,
    ): Either<MiruError, ExternalMediaRequestPage> =
        fetchRawRequestsPage(baseUrl = baseUrl, apiKey = apiKey, take = take, skip = skip)
            .map { it.toExternalMediaRequestPage() }

    internal suspend fun fetchRequestCounts(
        baseUrl: String,
        apiKey: String,
    ): Either<MiruError, SeerrRequestCountDto> =
        either {
            val trimmedKey = validateApiKey(apiKey).bind()
            val http = createHttpClient(baseUrl).bind()
            http.use { client ->
                val url = client.buildUrl("/api/v1/request/count").bind()
                executeGetJson<SeerrRequestCountDto>(
                    client = client,
                    url = url,
                    apiKey = trimmedKey,
                    context = "fetching request counts",
                    maxBytes = MAX_STATUS_RESPONSE_BODY_BYTES.coerceAtMost(maxResponseBodyBytes),
                ).bind()
            }
        }

    internal suspend fun fetchRawRequestsPage(
        baseUrl: String,
        apiKey: String,
        take: Int,
        skip: Int,
    ): Either<MiruError, SeerrRequestsPageDto> =
        either {
            val trimmedKey = validateApiKey(apiKey).bind()
            val safeTake = take.coerceIn(1, MAX_PAGE_SIZE)
            val safeSkip = skip.coerceAtLeast(0)
            val http = createHttpClient(baseUrl).bind()
            http.use { client ->
                val url = client.buildUrl("/api/v1/request?take=$safeTake&skip=$safeSkip").bind()
                executeGetJson<SeerrRequestsPageDto>(
                    client = client,
                    url = url,
                    apiKey = trimmedKey,
                    context = "fetching requests",
                ).bind()
            }
        }

    internal suspend fun applyRequestAction(
        baseUrl: String,
        apiKey: String,
        requestId: String,
        actionSegment: String,
    ): Either<MiruError, SeerrRequestDto> =
        either {
            val trimmedKey = validateApiKey(apiKey).bind()
            val encodedId = CanonicalExternalUrl.encodeComponent(requestId)
            val http = createHttpClient(baseUrl).bind()
            http.use { client ->
                val url = client.buildUrl("/api/v1/request/$encodedId/$actionSegment").bind()
                executePostJson<SeerrRequestDto>(
                    client = client,
                    url = url,
                    apiKey = trimmedKey,
                    context = "$actionSegment request '$requestId'",
                    notFoundResource = "Seerr media request",
                    notFoundId = requestId,
                ).bind()
            }
        }

    internal suspend fun deleteRequest(
        baseUrl: String,
        apiKey: String,
        requestId: String,
    ): Either<MiruError, Unit> =
        either {
            val trimmedKey = validateApiKey(apiKey).bind()
            val encodedId = CanonicalExternalUrl.encodeComponent(requestId)
            val http = createHttpClient(baseUrl).bind()
            http.use { client ->
                val url = client.buildUrl("/api/v1/request/$encodedId").bind()
                client
                    .executeStreamingWithRateLimitBackoff(
                        secretsToRedact = listOf(trimmedKey),
                        prepareRequest = { httpClient ->
                            httpClient.prepareDelete(url) {
                                header(HEADER_SEERR_API_KEY, trimmedKey)
                                header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                            }
                        },
                        onResponse = { response ->
                            ensureSuccessResponse(
                                response = response,
                                context = "delete request '$requestId'",
                                notFoundResource = "Seerr media request",
                                notFoundId = requestId,
                                mapClientStateErrors = true,
                            )
                        },
                    ).bind()
            }
        }

    internal suspend fun fetchMediaDetails(
        baseUrl: String,
        apiKey: String,
        mediaType: CanonicalRequestMediaType,
        tmdbId: Long,
    ): Either<MiruError, SeerrMediaDetailsDto> =
        either {
            val trimmedKey = validateApiKey(apiKey).bind()
            val http = createHttpClient(baseUrl).bind()
            http.use { client ->
                fetchSingleMediaDetails(
                    client = client,
                    apiKey = trimmedKey,
                    mediaType = mediaType,
                    tmdbId = tmdbId,
                ).bind()
            }
        }

    internal suspend fun fetchMediaDetailsBatch(
        baseUrl: String,
        apiKey: String,
        items: List<Pair<CanonicalRequestMediaType, Long>>,
    ): Map<Pair<CanonicalRequestMediaType, Long>, Either<MiruError, SeerrMediaDetailsDto>> {
        val uniqueItems = items.distinct()
        if (uniqueItems.isEmpty()) return emptyMap()
        val trimmedKey =
            validateApiKey(apiKey).fold(
                ifLeft = { err -> return uniqueItems.associateWith { Either.Left(err) } },
                ifRight = { it },
            )
        val http =
            createHttpClient(baseUrl).fold(
                ifLeft = { err -> return uniqueItems.associateWith { Either.Left(err) } },
                ifRight = { it },
            )
        return http.use { client ->
            val results = LinkedHashMap<Pair<CanonicalRequestMediaType, Long>, Either<MiruError, SeerrMediaDetailsDto>>(uniqueItems.size)
            for (item in uniqueItems) {
                results[item] =
                    fetchSingleMediaDetails(
                        client = client,
                        apiKey = trimmedKey,
                        mediaType = item.first,
                        tmdbId = item.second,
                    )
            }
            results
        }
    }

    private suspend fun fetchSingleMediaDetails(
        client: ExternalIntegrationHttpClient,
        apiKey: String,
        mediaType: CanonicalRequestMediaType,
        tmdbId: Long,
    ): Either<MiruError, SeerrMediaDetailsDto> =
        either {
            val segment = if (mediaType == CanonicalRequestMediaType.TV) "tv" else "movie"
            val url = client.buildUrl("/api/v1/$segment/$tmdbId").bind()
            executeGetJson<SeerrMediaDetailsDto>(
                client = client,
                url = url,
                apiKey = apiKey,
                context = "fetching $segment metadata '$tmdbId'",
                maxBytes = MAX_MEDIA_DETAILS_RESPONSE_BODY_BYTES.coerceAtMost(maxResponseBodyBytes),
                notFoundResource = "Seerr $segment",
                notFoundId = tmdbId.toString(),
            ).bind()
        }

    internal suspend fun fetchIssueCounts(
        baseUrl: String,
        apiKey: String,
    ): Either<MiruError, SeerrIssueCountDto> =
        either {
            val trimmedKey = validateApiKey(apiKey).bind()
            val http = createHttpClient(baseUrl).bind()
            http.use { client ->
                val url = client.buildUrl("/api/v1/issue/count").bind()
                executeGetJson<SeerrIssueCountDto>(
                    client = client,
                    url = url,
                    apiKey = trimmedKey,
                    context = "fetching issue counts",
                    maxBytes = MAX_STATUS_RESPONSE_BODY_BYTES.coerceAtMost(maxResponseBodyBytes),
                ).bind()
            }
        }

    internal suspend fun fetchRawIssuesPage(
        baseUrl: String,
        apiKey: String,
        take: Int,
        skip: Int,
    ): Either<MiruError, SeerrIssuesPageDto> =
        either {
            val trimmedKey = validateApiKey(apiKey).bind()
            val safeTake = take.coerceIn(1, MAX_PAGE_SIZE)
            val safeSkip = skip.coerceAtLeast(0)
            val http = createHttpClient(baseUrl).bind()
            http.use { client ->
                val url = client.buildUrl("/api/v1/issue?take=$safeTake&skip=$safeSkip&sort=modified&filter=all").bind()
                executeGetJson<SeerrIssuesPageDto>(
                    client = client,
                    url = url,
                    apiKey = trimmedKey,
                    context = "fetching issues",
                ).bind()
            }
        }

    internal suspend fun fetchRawIssueDetail(
        baseUrl: String,
        apiKey: String,
        issueId: String,
    ): Either<MiruError, SeerrIssueDto> =
        either {
            val trimmedKey = validateApiKey(apiKey).bind()
            val encodedId = CanonicalExternalUrl.encodeComponent(issueId)
            val http = createHttpClient(baseUrl).bind()
            http.use { client ->
                val url = client.buildUrl("/api/v1/issue/$encodedId").bind()
                executeGetJson<SeerrIssueDto>(
                    client = client,
                    url = url,
                    apiKey = trimmedKey,
                    context = "fetching issue detail '$issueId'",
                    notFoundResource = "Seerr issue",
                    notFoundId = issueId,
                ).bind()
            }
        }

    override suspend fun getWebhookSettings(
        baseUrl: String,
        apiKey: String,
    ): Either<MiruError, SeerrWebhookAgentSettings> =
        either {
            val trimmedKey = validateApiKey(apiKey).bind()
            val http = createHttpClient(baseUrl).bind()
            http.use { client ->
                val url = client.buildUrl("/api/v1/settings/notifications/webhook").bind()
                executeGetJson<SeerrWebhookAgentDto>(
                    client = client,
                    url = url,
                    apiKey = trimmedKey,
                    context = "fetching webhook notification settings",
                    maxBytes = MAX_STATUS_RESPONSE_BODY_BYTES.coerceAtMost(maxResponseBodyBytes),
                    redactPayloadDetails = true,
                ).bind().toDomain()
            }
        }

    override suspend fun updateWebhookSettings(
        baseUrl: String,
        apiKey: String,
        settings: SeerrWebhookAgentSettings,
    ): Either<MiruError, SeerrWebhookAgentSettings> =
        either {
            val trimmedKey = validateApiKey(apiKey).bind()
            val http = createHttpClient(baseUrl).bind()
            val secretsToRedact = collectWebhookSecretsToRedact(trimmedKey, settings)
            val dialectKey = normalizeDialectCacheKey(baseUrl)
            val initialDoubleEncode = legacyDoubleEncodeJsonPayload[dialectKey] == true
            http.use { client ->
                val url = client.buildUrl("/api/v1/settings/notifications/webhook").bind()
                val firstResponse =
                    postWebhookSettingsOnce(
                        client = client,
                        url = url,
                        apiKey = trimmedKey,
                        settings = settings,
                        doubleEncodeJsonPayload = initialDoubleEncode,
                        secretsToRedact = secretsToRedact,
                    ).bind()

                val detected = detectUpstreamJsonPayloadDialect(firstResponse, sentDoubleEncoded = initialDoubleEncode)
                if (detected != null) {
                    rememberDialect(dialectKey, detected.requiresDoubleEncode)
                    if (detected.needsCorrection) {
                        postWebhookSettingsOnce(
                            client = client,
                            url = url,
                            apiKey = trimmedKey,
                            settings = settings,
                            doubleEncodeJsonPayload = detected.requiresDoubleEncode,
                            secretsToRedact = secretsToRedact,
                        ).map {}
                            .bind()
                    }
                }
                settings
            }
        }

    override suspend fun testWebhookSettings(
        baseUrl: String,
        apiKey: String,
        settings: SeerrWebhookAgentSettings,
    ): Either<MiruError, SeerrWebhookTestResult> =
        either {
            val trimmedKey = validateApiKey(apiKey).bind()
            val http = createHttpClient(baseUrl).bind()
            val secretsToRedact = collectWebhookSecretsToRedact(trimmedKey, settings)
            val dialectKey = normalizeDialectCacheKey(baseUrl)
            val cachedLegacy = legacyDoubleEncodeJsonPayload[dialectKey]
            http.use { client ->
                val url = client.buildUrl("/api/v1/settings/notifications/webhook/test").bind()
                val firstResult =
                    postWebhookTestOnce(
                        client = client,
                        url = url,
                        apiKey = trimmedKey,
                        settings = settings,
                        doubleEncodeJsonPayload = cachedLegacy == true,
                        secretsToRedact = secretsToRedact,
                    ).bind()
                if (!firstResult.ok && cachedLegacy == null) {
                    val legacyRetry =
                        postWebhookTestOnce(
                            client = client,
                            url = url,
                            apiKey = trimmedKey,
                            settings = settings,
                            doubleEncodeJsonPayload = true,
                            secretsToRedact = secretsToRedact,
                        ).getOrNull()
                    if (legacyRetry?.ok == true) {
                        rememberDialect(dialectKey, requiresDoubleEncode = true)
                        return@either legacyRetry
                    }
                }
                firstResult
            }
        }

    private suspend fun postWebhookSettingsOnce(
        client: ExternalIntegrationHttpClient,
        url: String,
        apiKey: String,
        settings: SeerrWebhookAgentSettings,
        doubleEncodeJsonPayload: Boolean,
        secretsToRedact: List<String>,
    ): Either<MiruError, SeerrWebhookAgentDto?> {
        val payloadJson =
            SeerrRequestJson.encodeToString(
                SeerrWebhookAgentRequestDto.serializer(),
                settings.toRequestDto(doubleEncodeJsonPayload = doubleEncodeJsonPayload),
            )
        return client.executeStreamingWithRateLimitBackoff(
            secretsToRedact = secretsToRedact,
            prepareRequest = { httpClient ->
                httpClient.preparePost(url) {
                    header(HEADER_SEERR_API_KEY, apiKey)
                    header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                    contentType(ContentType.Application.Json)
                    setBody(payloadJson)
                }
            },
            onResponse = { response ->
                either {
                    ensureSuccessResponse(
                        response = response,
                        context = "updating webhook notification settings",
                        mapClientStateErrors = true,
                    ).bind()
                    // Parse returned base64 jsonPayload (best-effort) to detect Seerr >= 3.3 vs Overseerr/Jellyseerr/<= 3.2.
                    decodeJsonBody<SeerrWebhookAgentDto>(
                        response = response,
                        apiKey = apiKey,
                        context = "updating webhook notification settings",
                        maxBytes = MAX_STATUS_RESPONSE_BODY_BYTES.coerceAtMost(maxResponseBodyBytes),
                        redactPayloadDetails = true,
                    ).getOrNull()
                }
            },
        )
    }

    private suspend fun postWebhookTestOnce(
        client: ExternalIntegrationHttpClient,
        url: String,
        apiKey: String,
        settings: SeerrWebhookAgentSettings,
        doubleEncodeJsonPayload: Boolean,
        secretsToRedact: List<String>,
    ): Either<MiruError, SeerrWebhookTestResult> {
        val payloadJson =
            SeerrRequestJson.encodeToString(
                SeerrWebhookAgentRequestDto.serializer(),
                settings.toRequestDto(doubleEncodeJsonPayload = doubleEncodeJsonPayload),
            )
        return client.executeStreamingWithRateLimitBackoff(
            secretsToRedact = secretsToRedact,
            prepareRequest = { httpClient ->
                httpClient.preparePost(url) {
                    header(HEADER_SEERR_API_KEY, apiKey)
                    header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                    contentType(ContentType.Application.Json)
                    setBody(payloadJson)
                }
            },
            onResponse = { response ->
                either {
                    when {
                        response.status.isSuccess() ->
                            SeerrWebhookTestResult(
                                ok = true,
                                message = "Test notification delivered from Seerr",
                            )

                        response.status.value >= SERVER_ERROR_MIN_STATUS -> {
                            val detail = readOptionalErrorMessage(response, secretsToRedact)
                            SeerrWebhookTestResult(
                                ok = false,
                                message =
                                    detail
                                        ?: "Seerr could not deliver the test webhook (HTTP ${response.status.value})",
                            )
                        }

                        else -> {
                            ensureSuccessResponse(
                                response = response,
                                context = "testing webhook notification settings",
                                mapClientStateErrors = true,
                            ).bind()
                            SeerrWebhookTestResult(ok = true)
                        }
                    }
                }
            },
        )
    }

    private data class UpstreamPayloadDialectDetection(
        val requiresDoubleEncode: Boolean,
        val needsCorrection: Boolean,
    )

    /**
     * Inspects the base64-encoded `options.jsonPayload` returned by Seerr/Overseerr/Jellyseerr
     * `POST /api/v1/settings/notifications/webhook`:
     * - Seerr >= v3.3.0 runs `JSON.stringify(req.body.options.jsonPayload)` before base64-encoding,
     *   so a single-encoded JSON object comes back as `"{\"notification_type\":...}"` (starts with `"`)
     *   while a double-encoded string comes back double-quoted (`"\"{\\\"notification_type\\\":...}\""`).
     * - Overseerr, Jellyseerr <= v2.7.3, and Seerr <= v3.2.0 base64-encode `req.body.options.jsonPayload`
     *   verbatim, so a single-encoded JSON object comes back raw (`{"notification_type":...}`, starts with `{`)
     *   and needs a double-encoded string so `GET` and `WebhookAgent.buildPayload` parse cleanly.
     */
    private fun detectUpstreamJsonPayloadDialect(
        response: SeerrWebhookAgentDto?,
        sentDoubleEncoded: Boolean,
    ): UpstreamPayloadDialectDetection? {
        val rawB64 = response?.toDomain()?.jsonPayload?.trim()?.takeIf(String::isNotEmpty) ?: return null
        val decoded =
            Either
                .catch { Base64.getDecoder().decode(rawB64).toString(Charsets.UTF_8).trim() }
                .getOrNull()
                ?.takeIf(String::isNotEmpty)
                ?: return null

        if (!sentDoubleEncoded) {
            return when {
                decoded.startsWith("{") ->
                    UpstreamPayloadDialectDetection(requiresDoubleEncode = true, needsCorrection = true)
                decoded.startsWith("\"") ->
                    UpstreamPayloadDialectDetection(requiresDoubleEncode = false, needsCorrection = false)
                else -> null
            }
        }
        // Sent double-encoded: on Seerr >= 3.3.0, JSON.parse(decoded) yields a quoted JSON string starting with '"'.
        val parsedOnce =
            Either.catch { SeerrJson.decodeFromString<String>(decoded).trim() }.getOrNull()
                ?: return null
        return if (parsedOnce.startsWith("\"")) {
            UpstreamPayloadDialectDetection(requiresDoubleEncode = false, needsCorrection = true)
        } else {
            UpstreamPayloadDialectDetection(requiresDoubleEncode = true, needsCorrection = false)
        }
    }

    private fun normalizeDialectCacheKey(baseUrl: String): String =
        baseUrl.trim().trimEnd('/').lowercase(Locale.ROOT)

    private fun rememberDialect(
        key: String,
        requiresDoubleEncode: Boolean,
    ) {
        if (legacyDoubleEncodeJsonPayload.size >= MAX_DIALECT_CACHE_ENTRIES && !legacyDoubleEncodeJsonPayload.containsKey(key)) {
            legacyDoubleEncodeJsonPayload.clear()
        }
        legacyDoubleEncodeJsonPayload[key] = requiresDoubleEncode
    }

    private fun collectWebhookSecretsToRedact(
        apiKey: String,
        settings: SeerrWebhookAgentSettings,
    ): List<String> =
        buildList {
            add(apiKey)
            val webhookUrl = settings.webhookUrl.trim()
            if (webhookUrl.isNotEmpty()) {
                add(webhookUrl)
            }
            val auth = settings.authHeader.trim()
            if (auth.isNotEmpty()) {
                add(auth)
                val stripped = auth.replaceFirst(AUTH_SCHEME_PREFIX_REGEX, "").trim()
                if (stripped.isNotEmpty() && stripped != auth) {
                    add(stripped)
                }
            }
            for (header in settings.customHeaders) {
                val value = header.value.trim()
                if (value.isNotEmpty()) add(value)
            }
        }

    private suspend fun readOptionalErrorMessage(
        response: HttpResponse,
        secretsToRedact: List<String>,
    ): String? {
        val rawBody =
            readBoundedBodyText(
                response = response,
                provider = SEERR_PROVIDER,
                maxBytes = MAX_STATUS_RESPONSE_BODY_BYTES.coerceAtMost(maxResponseBodyBytes),
                payloadLabel = "Seerr webhook test response",
                sanitizeMessage = { ExternalIntegrationHttpClient.sanitizeErrorMessage(it, secretsToRedact) },
            ).getOrNull()?.trim()?.takeIf(String::isNotEmpty)
                ?: return null
        val parsedMessage =
            Either
                .catch { SeerrJson.decodeFromString<SeerrErrorMessageDto>(rawBody).message }
                .getOrNull()
                ?.trim()
                ?.takeIf(String::isNotEmpty)
        val redacted = ExternalIntegrationHttpClient.sanitizeErrorMessage(parsedMessage ?: rawBody, secretsToRedact)
        return UrlRedactor.sanitizeErrorMessage(redacted).take(MAX_ERROR_DETAIL_LENGTH)
    }

    private fun validateApiKey(apiKey: String): Either<MiruError.ValidationError, String> =
        either {
            val trimmed = apiKey.trim()
            ensure(trimmed.isNotEmpty() && trimmed.none { it.isISOControl() }) {
                MiruError.ValidationError(
                    message = "Seerr API key is required",
                    fieldErrors = mapOf("apiKey" to "must be a non-blank single-line API key"),
                )
            }
            trimmed
        }

    private fun createHttpClient(baseUrl: String): Either<MiruError, ExternalIntegrationHttpClient> =
        ExternalIntegrationHttpClient.create(
            provider = SEERR_PROVIDER,
            rawBaseUrl = baseUrl,
            engine = engineProvider(),
            dnsResolver = dnsResolver,
            validateSsrfDns = validateSsrfDns,
            config = httpConfig,
            clock = clock,
            delayFn = delayFn,
        )

    private suspend inline fun <reified T> executeGetJson(
        client: ExternalIntegrationHttpClient,
        url: String,
        apiKey: String,
        context: String,
        maxBytes: Int = maxResponseBodyBytes,
        notFoundResource: String? = null,
        notFoundId: String? = null,
        redactPayloadDetails: Boolean = false,
    ): Either<MiruError, T> =
        client.executeStreamingWithRateLimitBackoff(
            secretsToRedact = listOf(apiKey),
            prepareRequest = { httpClient ->
                httpClient.prepareGet(url) {
                    header(HEADER_SEERR_API_KEY, apiKey)
                    header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                }
            },
            onResponse = { response ->
                either {
                    ensureSuccessResponse(
                        response = response,
                        context = context,
                        notFoundResource = notFoundResource,
                        notFoundId = notFoundId,
                    ).bind()
                    decodeJsonBody<T>(
                        response = response,
                        apiKey = apiKey,
                        context = context,
                        maxBytes = maxBytes,
                        redactPayloadDetails = redactPayloadDetails,
                    ).bind()
                }
            },
        )

    private suspend inline fun <reified T> executePostJson(
        client: ExternalIntegrationHttpClient,
        url: String,
        apiKey: String,
        context: String,
        maxBytes: Int = maxResponseBodyBytes,
        notFoundResource: String? = null,
        notFoundId: String? = null,
    ): Either<MiruError, T> =
        client.executeStreamingWithRateLimitBackoff(
            secretsToRedact = listOf(apiKey),
            prepareRequest = { httpClient ->
                httpClient.preparePost(url) {
                    header(HEADER_SEERR_API_KEY, apiKey)
                    header(HttpHeaders.Accept, ContentType.Application.Json.toString())
                }
            },
            onResponse = { response ->
                either {
                    ensureSuccessResponse(
                        response = response,
                        context = context,
                        notFoundResource = notFoundResource,
                        notFoundId = notFoundId,
                        mapClientStateErrors = true,
                    ).bind()
                    decodeJsonBody<T>(
                        response = response,
                        apiKey = apiKey,
                        context = context,
                        maxBytes = maxBytes,
                    ).bind()
                }
            },
        )

    private fun ensureSuccessResponse(
        response: HttpResponse,
        context: String,
        notFoundResource: String? = null,
        notFoundId: String? = null,
        mapClientStateErrors: Boolean = false,
    ): Either<MiruError, Unit> =
        either {
            when (response.status) {
                HttpStatusCode.Unauthorized ->
                    raise(
                        MiruError.UpstreamAuthError(
                            provider = SEERR_PROVIDER,
                            message = "Seerr rejected the provided API key (HTTP 401)",
                            reason = UpstreamAuthReason.INVALID_CREDENTIALS,
                            httpStatusCode = HttpStatusCode.Unauthorized.value,
                        ),
                    )
                HttpStatusCode.Forbidden ->
                    raise(
                        MiruError.UpstreamAuthError(
                            provider = SEERR_PROVIDER,
                            message = "Seerr denied access while $context (HTTP 403)",
                            detail = "Seerr API key lacks permission while $context",
                            reason = UpstreamAuthReason.INSUFFICIENT_SCOPE,
                            httpStatusCode = HttpStatusCode.Forbidden.value,
                        ),
                    )
                HttpStatusCode.NotFound ->
                    if (notFoundResource != null) {
                        raise(MiruError.NotFound(resource = notFoundResource, id = notFoundId))
                    } else {
                        raise(
                            MiruError.UpstreamUnavailable(
                                provider = SEERR_PROVIDER,
                                message = "Seerr returned HTTP 404 while $context",
                                reason = UpstreamFailureReason.CLIENT_ERROR,
                                httpStatusCode = HttpStatusCode.NotFound.value,
                            ),
                        )
                    }
                HttpStatusCode.Conflict,
                HttpStatusCode.PreconditionFailed,
                ->
                    if (mapClientStateErrors) {
                        raise(
                            MiruError.Conflict(
                                message = "Seerr rejected state transition while $context (HTTP ${response.status.value})",
                            ),
                        )
                    } else {
                        raise(
                            MiruError.UpstreamUnavailable(
                                provider = SEERR_PROVIDER,
                                message = "Seerr returned HTTP ${response.status.value} while $context",
                                reason = UpstreamFailureReason.CLIENT_ERROR,
                                httpStatusCode = response.status.value,
                            ),
                        )
                    }
                HttpStatusCode.BadRequest,
                HttpStatusCode.UnprocessableEntity,
                ->
                    raise(
                        MiruError.ValidationError(
                            message = "Seerr rejected request parameters while $context (HTTP ${response.status.value})",
                        ),
                    )
                else ->
                    ensure(response.status.isSuccess()) {
                        val reason =
                            if (response.status.value >= SERVER_ERROR_MIN_STATUS) {
                                UpstreamFailureReason.SERVER_ERROR
                            } else {
                                UpstreamFailureReason.CLIENT_ERROR
                            }
                        MiruError.UpstreamUnavailable(
                            provider = SEERR_PROVIDER,
                            message = "Seerr returned HTTP ${response.status.value} while $context",
                            reason = reason,
                            httpStatusCode = response.status.value,
                        )
                    }
            }
        }

    private suspend inline fun <reified T> decodeJsonBody(
        response: HttpResponse,
        apiKey: String,
        context: String,
        maxBytes: Int = maxResponseBodyBytes,
        redactPayloadDetails: Boolean = false,
    ): Either<MiruError, T> =
        either {
            val body =
                readBoundedBodyText(
                    response = response,
                    provider = SEERR_PROVIDER,
                    maxBytes = maxBytes,
                    payloadLabel = "Seerr response while $context",
                    sanitizeMessage = { ExternalIntegrationHttpClient.sanitizeErrorMessage(it, listOf(apiKey)) },
                ).bind()
            Either
                .catch { SeerrJson.decodeFromString<T>(body) }
                .mapLeft { err ->
                    val message =
                        if (redactPayloadDetails) {
                            "Unexpected Seerr payload format while $context"
                        } else {
                            val sanitized = ExternalIntegrationHttpClient.sanitizeErrorMessage(err.message, listOf(apiKey))
                            "Unexpected Seerr payload while $context: $sanitized"
                        }
                    MiruError.UpstreamUnavailable(
                        provider = SEERR_PROVIDER,
                        message = message,
                        cause = err,
                        reason = UpstreamFailureReason.INVALID_RESPONSE,
                    )
                }.bind()
        }

    private suspend fun fetchBestEffortVersion(
        client: ExternalIntegrationHttpClient,
        apiKey: String,
    ): String? =
        either {
            val statusUrl = client.buildUrl("/api/v1/status").bind()
            val statusDto =
                executeGetJson<SeerrStatusDto>(
                    client = client,
                    url = statusUrl,
                    apiKey = apiKey,
                    context = "fetching status",
                    maxBytes = MAX_STATUS_RESPONSE_BODY_BYTES.coerceAtMost(maxResponseBodyBytes),
                ).bind()
            statusDto.version?.trim()?.takeIf(String::isNotEmpty)
        }.getOrNull()
}
