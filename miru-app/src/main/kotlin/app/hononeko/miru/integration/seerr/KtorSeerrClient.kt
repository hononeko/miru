package app.hononeko.miru.integration.seerr

import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.artwork.SystemDnsResolver
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.integration.ExternalIntegrationTestResult
import app.hononeko.miru.integration.ExternalMediaRequestPage
import app.hononeko.miru.integration.MediaRequestClientPort
import app.hononeko.miru.integration.http.ExternalIntegrationHttpClient
import app.hononeko.miru.integration.http.ExternalIntegrationHttpClientConfig
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.isSuccess
import kotlinx.coroutines.delay

private const val SEERR_PROVIDER = "seerr"
private const val HEADER_SEERR_API_KEY = "X-Api-Key"
private const val MAX_PAGE_SIZE = 200
private const val MAX_RESPONSE_BODY_BYTES = 16 * 1024 * 1024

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
                val authResponse = executeGet(client, authUrl, trimmedKey).bind()
                ensureSuccessResponse(authResponse, context = "verifying credentials").bind()
                decodeJsonBody<SeerrRequestsPageDto>(
                    response = authResponse,
                    apiKey = trimmedKey,
                    context = "verifying credentials",
                ).bind()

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
        either {
            val trimmedKey = validateApiKey(apiKey).bind()
            val safeTake = take.coerceIn(1, MAX_PAGE_SIZE)
            val safeSkip = skip.coerceAtLeast(0)
            val http = createHttpClient(baseUrl).bind()
            http.use { client ->
                val url = client.buildUrl("/api/v1/request?take=$safeTake&skip=$safeSkip").bind()
                val response = executeGet(client, url, trimmedKey).bind()
                ensureSuccessResponse(response, context = "fetching requests").bind()
                val dto =
                    decodeJsonBody<SeerrRequestsPageDto>(
                        response = response,
                        apiKey = trimmedKey,
                        context = "fetching requests",
                    ).bind()
                dto.toExternalMediaRequestPage()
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

    private suspend fun executeGet(
        client: ExternalIntegrationHttpClient,
        url: String,
        apiKey: String,
    ): Either<MiruError, HttpResponse> =
        client.executeWithRateLimitBackoff(secretsToRedact = listOf(apiKey)) { httpClient ->
            httpClient.get(url) {
                header(HEADER_SEERR_API_KEY, apiKey)
                header(HttpHeaders.Accept, ContentType.Application.Json.toString())
            }
        }

    private fun ensureSuccessResponse(
        response: HttpResponse,
        context: String,
    ): Either<MiruError, Unit> =
        either {
            when (response.status) {
                HttpStatusCode.Unauthorized,
                HttpStatusCode.Forbidden,
                ->
                    raise(
                        MiruError.UpstreamAuthError(
                            provider = SEERR_PROVIDER,
                            message = "Seerr rejected the provided API key (HTTP ${response.status.value})",
                        ),
                    )
                else ->
                    ensure(response.status.isSuccess()) {
                        MiruError.UpstreamUnavailable(
                            provider = SEERR_PROVIDER,
                            message = "Seerr returned HTTP ${response.status.value} while $context",
                        )
                    }
            }
        }

    private suspend inline fun <reified T> decodeJsonBody(
        response: HttpResponse,
        apiKey: String,
        context: String,
    ): Either<MiruError, T> =
        either {
            val body =
                Either
                    .catch { response.bodyAsText() }
                    .mapLeft { err ->
                        val sanitized = ExternalIntegrationHttpClient.sanitizeErrorMessage(err.message, listOf(apiKey))
                        MiruError.UpstreamUnavailable(
                            provider = SEERR_PROVIDER,
                            message = "Failed to read Seerr response while $context: $sanitized",
                            cause = err,
                        )
                    }.bind()
            ensure(body.toByteArray(Charsets.UTF_8).size <= MAX_RESPONSE_BODY_BYTES) {
                MiruError.UpstreamUnavailable(
                    provider = SEERR_PROVIDER,
                    message = "Seerr response exceeded maximum size while $context",
                )
            }
            Either
                .catch { SeerrJson.decodeFromString<T>(body) }
                .mapLeft { err ->
                    val sanitized = ExternalIntegrationHttpClient.sanitizeErrorMessage(err.message, listOf(apiKey))
                    MiruError.UpstreamUnavailable(
                        provider = SEERR_PROVIDER,
                        message = "Unexpected Seerr payload while $context: $sanitized",
                        cause = err,
                    )
                }.bind()
        }

    private suspend fun fetchBestEffortVersion(
        client: ExternalIntegrationHttpClient,
        apiKey: String,
    ): String? =
        either {
            val statusUrl = client.buildUrl("/api/v1/status").bind()
            val statusResponse = executeGet(client, statusUrl, apiKey).bind()
            ensure(statusResponse.status.isSuccess()) {
                MiruError.UpstreamUnavailable(provider = SEERR_PROVIDER, message = "status check failed")
            }
            val body =
                Either
                    .catch { statusResponse.bodyAsText() }
                    .mapLeft { MiruError.UpstreamUnavailable(provider = SEERR_PROVIDER, message = "status body unreadable") }
                    .bind()
            Either
                .catch { SeerrJson.decodeFromString<SeerrStatusDto>(body) }
                .getOrNull()
                ?.version
                ?.trim()
                ?.takeIf(String::isNotEmpty)
        }.getOrNull()
}
