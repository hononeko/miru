package app.hononeko.miru.service.http

import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.repository.TelemetryStateRepository
import app.hononeko.miru.service.TelemetrySender
import app.hononeko.miru.service.VersionTelemetryService
import arrow.core.Either
import io.ktor.client.HttpClient
import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.java.Java
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.contentType
import io.ktor.http.isSuccess
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import org.slf4j.LoggerFactory
import java.time.Duration as JavaDuration
import java.util.UUID
import kotlin.time.Duration

private val ktorTelemetryLogger = LoggerFactory.getLogger("app.hononeko.miru.service.KtorTelemetrySender")

private const val TELEMETRY_CONNECT_TIMEOUT_MS = 3_000L
private const val TELEMETRY_REQUEST_TIMEOUT_MS = 5_000L
private const val TELEMETRY_SOCKET_TIMEOUT_MS = 5_000L

@Serializable
private data class TelemetryPingRequest(
    val installationId: String,
    val version: String,
)

fun createTelemetryHttpClient(
    engine: HttpClientEngine? = null,
): HttpClient =
    if (engine != null) {
        HttpClient(engine) {
            expectSuccess = false
            followRedirects = false
            install(HttpTimeout) {
                connectTimeoutMillis = TELEMETRY_CONNECT_TIMEOUT_MS
                requestTimeoutMillis = TELEMETRY_REQUEST_TIMEOUT_MS
                socketTimeoutMillis = TELEMETRY_SOCKET_TIMEOUT_MS
            }
        }
    } else {
        HttpClient(Java) {
            engine {
                config {
                    connectTimeout(JavaDuration.ofMillis(TELEMETRY_CONNECT_TIMEOUT_MS))
                    followRedirects(java.net.http.HttpClient.Redirect.NEVER)
                }
            }
            expectSuccess = false
            followRedirects = false
            install(HttpTimeout) {
                connectTimeoutMillis = TELEMETRY_CONNECT_TIMEOUT_MS
                requestTimeoutMillis = TELEMETRY_REQUEST_TIMEOUT_MS
                socketTimeoutMillis = TELEMETRY_SOCKET_TIMEOUT_MS
            }
        }
    }

fun ktorTelemetrySender(
    httpClientProvider: () -> HttpClient,
): TelemetrySender =
    TelemetrySender { endpointUrl, installationId, version ->
        try {
            val payload =
                MiruJson.encodeToString(
                    TelemetryPingRequest(
                        installationId = installationId,
                        version = version,
                    ),
                )
            val response =
                httpClientProvider().post(endpointUrl) {
                    contentType(ContentType.Application.Json)
                    header(HttpHeaders.UserAgent, "Miru/$version")
                    setBody(payload)
                }
            if (!response.status.isSuccess()) {
                val message = "Version telemetry returned HTTP ${response.status.value}"
                ktorTelemetryLogger.debug(message)
                Either.Left(MiruError.UpstreamUnavailable(provider = "telemetry", message = message))
            } else {
                Either.Right(Unit)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (
            e: Exception,
        ) {
            val message = "Version telemetry request failed: ${e.message ?: e::class.simpleName}"
            ktorTelemetryLogger.debug(message)
            Either.Left(MiruError.UpstreamUnavailable(provider = "telemetry", message = message))
        }
    }

fun VersionTelemetryService(
    currentVersion: String,
    enabled: Boolean,
    isInMemoryDatabase: Boolean = false,
    httpClientProvider: () -> HttpClient,
    stateRepository: TelemetryStateRepository? = null,
    endpointUrl: String = VersionTelemetryService.DEFAULT_TELEMETRY_ENDPOINT_URL,
    cronCooldown: Duration = VersionTelemetryService.DEFAULT_CRON_COOLDOWN,
    clockMs: () -> Long = System::currentTimeMillis,
    installationIdGenerator: () -> String = { UUID.randomUUID().toString() },
): VersionTelemetryService =
    VersionTelemetryService(
        currentVersion = currentVersion,
        enabled = enabled,
        isInMemoryDatabase = isInMemoryDatabase,
        sender = ktorTelemetrySender(httpClientProvider),
        stateRepository = stateRepository,
        endpointUrl = endpointUrl,
        cronCooldown = cronCooldown,
        clockMs = clockMs,
        installationIdGenerator = installationIdGenerator,
    )
