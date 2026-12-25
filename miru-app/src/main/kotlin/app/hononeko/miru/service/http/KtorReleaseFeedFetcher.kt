package app.hononeko.miru.service.http

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.repository.ReleaseCheckStateRepository
import app.hononeko.miru.service.ReleaseCheckService
import app.hononeko.miru.service.ReleaseFeedFetcher
import arrow.core.Either
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.java.Java
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsChannel
import io.ktor.http.HttpHeaders
import io.ktor.http.contentLength
import io.ktor.http.isSuccess
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import java.io.ByteArrayOutputStream
import java.time.Duration as JavaDuration
import kotlin.time.Duration

private val ktorReleaseFetcherLogger = LoggerFactory.getLogger("app.hononeko.miru.service.KtorReleaseFeedFetcher")

private const val CONNECT_TIMEOUT_MS = 3_000L
private const val REQUEST_TIMEOUT_MS = 5_000L
private const val SOCKET_TIMEOUT_MS = 5_000L
private const val GITHUB_ACCEPT_HEADER = "application/vnd.github+json"
private const val GITHUB_API_VERSION_HEADER = "X-GitHub-Api-Version"
private const val GITHUB_API_VERSION = "2022-11-28"
private const val RELEASE_READ_CHUNK_BYTES = 8 * 1024
internal const val DEFAULT_MAX_RELEASE_RESPONSE_BYTES = 512 * 1024

fun createReleaseCheckHttpClient(
    engine: HttpClientEngine? = null,
): HttpClient =
    if (engine != null) {
        HttpClient(engine) {
            expectSuccess = false
            followRedirects = false
            install(HttpTimeout) {
                connectTimeoutMillis = CONNECT_TIMEOUT_MS
                requestTimeoutMillis = REQUEST_TIMEOUT_MS
                socketTimeoutMillis = SOCKET_TIMEOUT_MS
            }
        }
    } else {
        HttpClient(Java) {
            engine {
                config {
                    connectTimeout(JavaDuration.ofMillis(CONNECT_TIMEOUT_MS))
                    followRedirects(java.net.http.HttpClient.Redirect.NEVER)
                }
            }
            expectSuccess = false
            followRedirects = false
            install(HttpTimeout) {
                connectTimeoutMillis = CONNECT_TIMEOUT_MS
                requestTimeoutMillis = REQUEST_TIMEOUT_MS
                socketTimeoutMillis = SOCKET_TIMEOUT_MS
            }
        }
    }

fun ktorReleaseFeedFetcher(
    httpClientProvider: () -> HttpClient,
    maxResponseBytes: Int = DEFAULT_MAX_RELEASE_RESPONSE_BYTES,
): ReleaseFeedFetcher =
    ReleaseFeedFetcher { releaseApiUrl, currentVersion ->
        try {
            httpClientProvider()
                .prepareGet(releaseApiUrl) {
                    header(HttpHeaders.Accept, GITHUB_ACCEPT_HEADER)
                    header(GITHUB_API_VERSION_HEADER, GITHUB_API_VERSION)
                    header(HttpHeaders.UserAgent, "Miru/$currentVersion")
                }.execute { response ->
                    if (!response.status.isSuccess()) {
                        val message = "GitHub release check returned HTTP ${response.status.value}"
                        ktorReleaseFetcherLogger.debug(message)
                        Either.Left(MiruError.UpstreamUnavailable(provider = "github", message = message))
                    } else {
                        readBoundedReleaseBody(response, maxResponseBytes)
                    }
                }
        } catch (e: CancellationException) {
            throw e
        } catch (
            e: Exception,
        ) {
            val message = "GitHub release check failed: ${e.message ?: e::class.simpleName}"
            ktorReleaseFetcherLogger.debug(message)
            Either.Left(MiruError.UpstreamUnavailable(provider = "github", message = message))
        }
    }

private suspend fun readBoundedReleaseBody(
    response: HttpResponse,
    maxResponseBytes: Int,
): Either<MiruError.UpstreamUnavailable, String> {
    val declaredLength = response.contentLength()
    if (declaredLength != null && declaredLength > maxResponseBytes) {
        val message = "GitHub release response exceeds maximum size ($maxResponseBytes bytes)"
        ktorReleaseFetcherLogger.debug(message)
        return Either.Left(MiruError.UpstreamUnavailable(provider = "github", message = message))
    }
    val channel = response.bodyAsChannel()
    val output = ByteArrayOutputStream()
    val buffer = ByteArray(RELEASE_READ_CHUNK_BYTES)
    var total = 0
    while (true) {
        val read = channel.readAvailable(buffer, 0, buffer.size)
        if (read <= 0) break
        total += read
        if (total > maxResponseBytes) {
            val message = "GitHub release response exceeds maximum size ($maxResponseBytes bytes)"
            ktorReleaseFetcherLogger.debug(message)
            return Either.Left(MiruError.UpstreamUnavailable(provider = "github", message = message))
        }
        output.write(buffer, 0, read)
    }
    return Either.Right(output.toString(Charsets.UTF_8))
}

fun ReleaseCheckService(
    currentVersion: String,
    enabled: Boolean,
    httpClientProvider: () -> HttpClient,
    stateRepository: ReleaseCheckStateRepository? = null,
    releaseApiUrl: String = ReleaseCheckService.DEFAULT_RELEASE_API_URL,
    cronCooldown: Duration = ReleaseCheckService.DEFAULT_CRON_COOLDOWN,
    clockMs: () -> Long = System::currentTimeMillis,
): ReleaseCheckService =
    ReleaseCheckService(
        currentVersion = currentVersion,
        enabled = enabled,
        feedFetcher = ktorReleaseFeedFetcher(httpClientProvider),
        stateRepository = stateRepository,
        releaseApiUrl = releaseApiUrl,
        cronCooldown = cronCooldown,
        clockMs = clockMs,
    )
