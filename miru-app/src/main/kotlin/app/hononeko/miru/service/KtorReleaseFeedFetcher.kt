package app.hononeko.miru.service

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.repository.ReleaseCheckStateRepository
import arrow.core.Either
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.java.Java
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import org.slf4j.LoggerFactory
import kotlin.time.Duration

private val ktorReleaseFetcherLogger = LoggerFactory.getLogger("app.hononeko.miru.service.KtorReleaseFeedFetcher")

private const val CONNECT_TIMEOUT_MS = 3_000L
private const val REQUEST_TIMEOUT_MS = 5_000L
private const val SOCKET_TIMEOUT_MS = 5_000L
private const val GITHUB_ACCEPT_HEADER = "application/vnd.github+json"
private const val GITHUB_API_VERSION_HEADER = "X-GitHub-Api-Version"
private const val GITHUB_API_VERSION = "2022-11-28"

fun createReleaseCheckHttpClient(
    engine: HttpClientEngine = Java.create(),
): HttpClient =
    HttpClient(engine) {
        expectSuccess = false
        install(HttpTimeout) {
            connectTimeoutMillis = CONNECT_TIMEOUT_MS
            requestTimeoutMillis = REQUEST_TIMEOUT_MS
            socketTimeoutMillis = SOCKET_TIMEOUT_MS
        }
    }

fun ktorReleaseFeedFetcher(httpClientProvider: () -> HttpClient): ReleaseFeedFetcher =
    ReleaseFeedFetcher { releaseApiUrl, currentVersion ->
        try {
            val response =
                httpClientProvider().get(releaseApiUrl) {
                    header(HttpHeaders.Accept, GITHUB_ACCEPT_HEADER)
                    header(GITHUB_API_VERSION_HEADER, GITHUB_API_VERSION)
                    header(HttpHeaders.UserAgent, "Miru/$currentVersion")
                }
            if (!response.status.isSuccess()) {
                val message = "GitHub release check returned HTTP ${response.status.value}"
                ktorReleaseFetcherLogger.debug(message)
                Either.Left(MiruError.UpstreamUnavailable(provider = "github", message = message))
            } else {
                Either.Right(response.bodyAsText())
            }
        } catch (e: CancellationException) {
            throw e
        } catch (
            @Suppress("TooGenericExceptionCaught")
            e: Exception,
        ) {
            val message = "GitHub release check failed: ${e.message ?: e::class.simpleName}"
            ktorReleaseFetcherLogger.debug(message)
            Either.Left(MiruError.UpstreamUnavailable(provider = "github", message = message))
        }
    }

@Suppress("LongParameterList")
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
