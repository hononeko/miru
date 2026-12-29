package app.hononeko.miru.integration.seerr

import app.hononeko.miru.adapter.http.readBoundedBodyText
import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.artwork.SystemDnsResolver
import app.hononeko.miru.canonical.CanonicalExternalUrl
import app.hononeko.miru.canonical.CanonicalRequestMediaType
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamAuthReason
import app.hononeko.miru.domain.error.UpstreamFailureReason
import app.hononeko.miru.integration.ExternalIntegrationTestResult
import app.hononeko.miru.integration.ExternalMediaRequestPage
import app.hononeko.miru.integration.MediaRequestClientPort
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
import io.ktor.client.statement.HttpResponse
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import kotlinx.coroutines.delay

private const val SEERR_PROVIDER = "seerr"
private const val HEADER_SEERR_API_KEY = "X-Api-Key"
private const val MAX_PAGE_SIZE = 200
private const val SERVER_ERROR_MIN_STATUS = 500
private const val DEFAULT_MAX_RESPONSE_BODY_BYTES = 16 * 1024 * 1024
private const val MAX_STATUS_RESPONSE_BODY_BYTES = 64 * 1024
private const val MAX_MEDIA_DETAILS_RESPONSE_BODY_BYTES = 4 * 1024 * 1024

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
) : MediaRequestClientPort {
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
                    val sanitized = ExternalIntegrationHttpClient.sanitizeErrorMessage(err.message, listOf(apiKey))
                    MiruError.UpstreamUnavailable(
                        provider = SEERR_PROVIDER,
                        message = "Unexpected Seerr payload while $context: $sanitized",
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
