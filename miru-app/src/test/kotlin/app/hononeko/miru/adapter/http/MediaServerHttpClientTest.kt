package app.hononeko.miru.adapter.http

import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.domain.error.MiruError
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.pluginOrNull
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.serialization.Serializable
import java.io.IOException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicInteger

@Serializable
private data class SampleHttpPayload(
    val ok: Boolean,
)

class MediaServerHttpClientTest :
    FunSpec({
        val allowedOrigins = setOf(ServerOrigin.fromHttpUrl("http://media.local:8080")!!)

        test("maps 401, 403 (UPSTREAM_AUTH vs FORBIDDEN), 404, 429, 3xx, and 5xx consistently") {
            mapMediaServerHttpError(
                provider = "plex",
                displayName = "Plex",
                status = HttpStatusCode.Unauthorized,
                operation = "fetch users",
                notFoundResource = "Users",
            ).shouldBeInstanceOf<MiruError.UpstreamAuthError>()

            mapMediaServerHttpError(
                provider = "plex",
                displayName = "Plex",
                status = HttpStatusCode.Forbidden,
                operation = "fetch users",
                notFoundResource = "Users",
                forbiddenPolicy = ForbiddenErrorPolicy.UPSTREAM_AUTH,
            ).shouldBeInstanceOf<MiruError.UpstreamAuthError>()

            mapMediaServerHttpError(
                provider = "navidrome",
                displayName = "Navidrome",
                status = HttpStatusCode.Forbidden,
                operation = "fetch users",
                notFoundResource = "Users",
                forbiddenPolicy = ForbiddenErrorPolicy.FORBIDDEN,
            ).shouldBeInstanceOf<MiruError.Forbidden>()

            val notFound =
                mapMediaServerHttpError(
                    provider = "silo",
                    displayName = "Silo",
                    status = HttpStatusCode.NotFound,
                    operation = "fetch media",
                    notFoundResource = "Media",
                    notFoundId = "m-1",
                ).shouldBeInstanceOf<MiruError.NotFound>()
            notFound.id shouldBe "m-1"

            val rateLimited =
                mapMediaServerHttpError(
                    provider = "silo",
                    displayName = "Silo",
                    status = HttpStatusCode.TooManyRequests,
                    operation = "fetch sessions",
                    notFoundResource = "Sessions",
                ).shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            rateLimited.message shouldContain "HTTP 429"

            val redirect =
                mapMediaServerHttpError(
                    provider = "dispatcharr",
                    displayName = "Dispatcharr",
                    status = HttpStatusCode.Found,
                    operation = "fetch status",
                    notFoundResource = "Status",
                ).shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            redirect.message shouldContain "redirect"

            val serverErr =
                mapMediaServerHttpError(
                    provider = "jellyfin",
                    displayName = "Jellyfin",
                    status = HttpStatusCode.BadGateway,
                    operation = "fetch sessions",
                    notFoundResource = "Sessions",
                ).shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            serverErr.message shouldContain "HTTP 502"
        }

        test("parseRetryAfterDelayMs parses delta-seconds, RFC-1123 HTTP-date, and exponential fallback") {
            val nowMs = 1_700_000_000_000L
            parseRetryAfterDelayMs("3", attempt = 0, nowMs = nowMs) shouldBe 3_000L
            parseRetryAfterDelayMs("999", attempt = 0, nowMs = nowMs, maxDelayMs = 15_000L) shouldBe 15_000L

            val futureHttpDate =
                DateTimeFormatter.RFC_1123_DATE_TIME.format(
                    Instant.ofEpochMilli(nowMs + 4_000L).atOffset(ZoneOffset.UTC),
                )
            parseRetryAfterDelayMs(futureHttpDate, attempt = 0, nowMs = nowMs) shouldBe 4_000L

            // Past/invalid Retry-After falls back to exponential delay
            parseRetryAfterDelayMs("invalid-date", attempt = 0, nowMs = nowMs) shouldBe 500L
            parseRetryAfterDelayMs(null, attempt = 2, nowMs = nowMs) shouldBe 2_000L
        }

        test("enforces pre-credential origin check via explicit Either before sending any HTTP request") {
            val hits = AtomicInteger(0)
            val secret = TestCredentials.token(seed = "origin-block-secret")
            val mockEngine =
                MockEngine {
                    hits.incrementAndGet()
                    respond("""{"ok":true}""", HttpStatusCode.OK)
                }
            HttpClient(mockEngine).use { rawClient ->
                val client =
                    MediaServerHttpClient(
                        provider = "silo",
                        displayName = "Silo",
                        httpClient = rawClient,
                        allowedOrigins = allowedOrigins,
                        sanitizeMessage = { it.orEmpty().replace(secret, "***") },
                    )
                val err =
                    client
                        .executeJson<SampleHttpPayload>(
                            url = "https://evil.example/api?token=$secret",
                            operation = "probe",
                            notFoundResource = "Probe",
                        ).shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                err.cause.shouldBeNull()
                err.message shouldNotContain secret
                hits.get() shouldBe 0
            }
        }

        test("retries HTTP 429 honoring Retry-After and sanitizes transport and JSON errors without attaching raw cause") {
            val secret = TestCredentials.token(seed = "retry-secret")
            val calls = AtomicInteger(0)
            val slept = mutableListOf<Long>()
            var nowMs = 10_000L

            val mockEngine =
                MockEngine { request ->
                    when (request.url.encodedPath) {
                        "/retry" -> {
                            when (calls.incrementAndGet()) {
                                1 ->
                                    respond(
                                        content = "slow down",
                                        status = HttpStatusCode.TooManyRequests,
                                        headers = headersOf(HttpHeaders.RetryAfter, "2"),
                                    )

                                else ->
                                    respond(
                                        content = """{"ok":true}""",
                                        status = HttpStatusCode.OK,
                                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                                    )
                            }
                        }

                        "/bad-json" ->
                            respond(
                                content = """{"broken":"$secret"}""",
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )

                        "/stream" ->
                            respond(
                                content = "streamed-ok",
                                status = HttpStatusCode.OK,
                            )

                        else -> throw IOException("socket failed token=$secret")
                    }
                }

            HttpClient(mockEngine).use { rawClient ->
                val client =
                    MediaServerHttpClient(
                        provider = "silo",
                        displayName = "Silo",
                        httpClient = rawClient,
                        allowedOrigins = allowedOrigins,
                        sanitizeMessage = { it.orEmpty().replace(secret, "***") },
                        maxRateLimitRetries = 3,
                        clockMs = { nowMs },
                        sleepMs = { ms ->
                            slept += ms
                            nowMs += ms
                        },
                    )

                val payload =
                    client
                        .executeJson<SampleHttpPayload>(
                            url = "http://media.local:8080/retry",
                            operation = "fetch retry",
                            notFoundResource = "Retry",
                        ).shouldBeRight()
                payload.ok shouldBe true
                calls.get() shouldBe 2
                slept shouldContainExactly listOf(2_000L)

                val decodeErr =
                    client
                        .executeJson<SampleHttpPayload>(
                            url = "http://media.local:8080/bad-json",
                            operation = "decode test",
                            notFoundResource = "BadJson",
                        ).shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                decodeErr.cause.shouldBeNull()
                decodeErr.message shouldNotContain secret

                val ioErr =
                    client
                        .executeText(
                            url = "http://media.local:8080/io-boom",
                            operation = "io test",
                            notFoundResource = "Boom",
                        ).shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                ioErr.cause.shouldBeNull()
                ioErr.message shouldNotContain secret
                ioErr.message shouldContain "***"

                val streamed =
                    client
                        .executeStreaming(
                            url = "http://media.local:8080/stream",
                            operation = "stream test",
                            notFoundResource = "Stream",
                            onResponse = { resp -> resp.bodyAsText().right() },
                        ).shouldBeRight()
                streamed shouldBe "streamed-ok"
            }
        }

        test("createMediaServerRestHttpClient installs HttpTimeout while createMediaServerWebSocketClient omits it") {
            createMediaServerRestHttpClient(allowedOrigins = allowedOrigins).use { restClient ->
                (restClient.pluginOrNull(HttpTimeout) != null) shouldBe true
            }
            createMediaServerWebSocketClient(allowedOrigins = webSocketAllowedOrigins("http://media.local:8080")).use { wsClient ->
                wsClient.pluginOrNull(HttpTimeout).shouldBeNull()
            }
            toWebSocketUrl("https://media.example.com/", "/socket") shouldBe "wss://media.example.com/socket"
            toWebSocketUrl("http://media.local:8080/", "/ws?a=1") shouldBe "ws://media.local:8080/ws?a=1"
        }
    })
