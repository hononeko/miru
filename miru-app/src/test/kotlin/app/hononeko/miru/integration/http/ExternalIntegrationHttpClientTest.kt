package app.hononeko.miru.integration.http

import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.domain.error.MiruError
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.prepareGet
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import arrow.core.right
import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.net.InetAddress
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.concurrent.atomic.AtomicInteger

class ExternalIntegrationHttpClientTest :
    FunSpec({
        val lanDnsResolver =
            DnsResolver { host ->
                when (host) {
                    "seerr.local" -> listOf(InetAddress.getByName("192.168.1.50"))
                    "metadata.evil" -> listOf(InetAddress.getByName("169.254.169.254"))
                    else -> listOf(InetAddress.getByName("10.0.0.50"))
                }
            }

        test("validates base URL against SSRF, pins ServerOrigin, strips Cookie headers, and validates relative paths") {
            ExternalIntegrationHttpClient
                .create(provider = "seerr", rawBaseUrl = "http://169.254.169.254", dnsResolver = lanDnsResolver)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
            ExternalIntegrationHttpClient
                .create(provider = "seerr", rawBaseUrl = "http://metadata.evil:5055", dnsResolver = lanDnsResolver)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()

            var capturedCookieHeader: String? = "sentinel"
            var capturedUrl = ""
            val engine =
                MockEngine { request ->
                    capturedCookieHeader = request.headers[HttpHeaders.Cookie]
                    capturedUrl = request.url.toString()
                    respond(content = """{"ok":true}""", status = HttpStatusCode.OK)
                }

            val client =
                ExternalIntegrationHttpClient
                    .create(
                        provider = "seerr",
                        rawBaseUrl = "http://seerr.local:5055/",
                        engine = engine,
                        dnsResolver = lanDnsResolver,
                    ).shouldBeRight()
            try {
                client.normalizedBaseUrl shouldBe "http://seerr.local:5055"
                client.origin.toOriginString() shouldBe "http://seerr.local:5055"
                client.buildUrl("/api/v1/status").shouldBeRight() shouldBe "http://seerr.local:5055/api/v1/status"
                client.buildUrl("api/v1/request").shouldBeRight() shouldBe "http://seerr.local:5055/api/v1/request"
                client.buildUrl("").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                client.buildUrl("https://evil.example/steal").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                client.buildUrl("//evil.example/steal").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                client.buildUrl("/api/v1/bad path").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()

                val response =
                    client
                        .executeWithRateLimitBackoff { http ->
                            http.get(client.buildUrl("/api/v1/status").shouldBeRight()) {
                                header(HttpHeaders.Cookie, "session=should-be-stripped")
                            }
                        }.shouldBeRight()
                response.status shouldBe HttpStatusCode.OK
                capturedUrl shouldBe "http://seerr.local:5055/api/v1/status"
                capturedCookieHeader shouldBe null

                // Cross-origin calls are blocked fail-closed by ServerOriginGuard
                val blocked =
                    client
                        .executeWithRateLimitBackoff { http ->
                            http.get("https://evil.example/leak")
                        }.shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                blocked.provider shouldBe "seerr"
                blocked.message shouldContain "untrusted origin"
            } finally {
                client.close()
            }
        }

        test("rejects 3xx redirects without following them") {
            val calls = AtomicInteger(0)
            val engine =
                MockEngine {
                    calls.incrementAndGet()
                    respond(
                        content = "",
                        status = HttpStatusCode.Found,
                        headers = headersOf(HttpHeaders.Location, "http://169.254.169.254/latest/meta-data"),
                    )
                }

            val client =
                ExternalIntegrationHttpClient
                    .create(
                        provider = "seerr",
                        rawBaseUrl = "http://seerr.local:5055",
                        engine = engine,
                        validateSsrfDns = false,
                    ).shouldBeRight()
            try {
                val err =
                    client
                        .executeWithRateLimitBackoff { http ->
                            http.get("http://seerr.local:5055/api/v1/request")
                        }.shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                err.message shouldContain "HTTP 302"
                err.message shouldContain "redirects are disabled"
                calls.get() shouldBe 1
            } finally {
                client.close()
            }
        }

        test("retries HTTP 429 honoring delta-seconds and RFC 1123 Retry-After and fails cleanly when exhausted") {
            val nowMs = 1_750_000_000_000L
            val rfcDate =
                DateTimeFormatter.RFC_1123_DATE_TIME.format(
                    Instant.ofEpochMilli(nowMs + 3_000L).atZone(ZoneOffset.UTC),
                )
            val attempts = AtomicInteger(0)
            val waits = mutableListOf<Long>()
            val engine =
                MockEngine {
                    when (attempts.incrementAndGet()) {
                        1 ->
                            respond(
                                content = "slow down",
                                status = HttpStatusCode.TooManyRequests,
                                headers = headersOf(HttpHeaders.RetryAfter, "2"),
                            )

                        2 ->
                            respond(
                                content = "still busy",
                                status = HttpStatusCode.TooManyRequests,
                                headers = headersOf(HttpHeaders.RetryAfter, rfcDate),
                            )

                        else -> respond(content = """{"results":[]}""", status = HttpStatusCode.OK)
                    }
                }

            val client =
                ExternalIntegrationHttpClient
                    .create(
                        provider = "seerr",
                        rawBaseUrl = "http://seerr.local:5055",
                        engine = engine,
                        validateSsrfDns = false,
                        config = ExternalIntegrationHttpClientConfig(maxRateLimitRetries = 2),
                        clock = { nowMs },
                        delayFn = { ms -> waits += ms },
                    ).shouldBeRight()
            try {
                val ok =
                    client
                        .executeWithRateLimitBackoff { http ->
                            http.get("http://seerr.local:5055/api/v1/request")
                        }.shouldBeRight()
                ok.status shouldBe HttpStatusCode.OK
                attempts.get() shouldBe 3
                waits shouldContainExactly listOf(2_000L, 3_000L)
            } finally {
                client.close()
            }

            // Exhausted retries fail with UpstreamUnavailable
            val exhaustedWaits = mutableListOf<Long>()
            val always429 =
                MockEngine {
                    respond(
                        content = "rate limited",
                        status = HttpStatusCode.TooManyRequests,
                        headers = headersOf(HttpHeaders.RetryAfter, "invalid-header"),
                    )
                }
            val exhaustedClient =
                ExternalIntegrationHttpClient
                    .create(
                        provider = "seerr",
                        rawBaseUrl = "http://seerr.local:5055",
                        engine = always429,
                        validateSsrfDns = false,
                        config =
                            ExternalIntegrationHttpClientConfig(
                                maxRateLimitRetries = 1,
                                defaultRetryAfterMs = 2_500L,
                                minRetryAfterMs = 500L,
                                maxRetryAfterMs = 10_000L,
                            ),
                        clock = { nowMs },
                        delayFn = { ms -> exhaustedWaits += ms },
                    ).shouldBeRight()
            try {
                val err =
                    exhaustedClient
                        .executeWithRateLimitBackoff { http ->
                            http.get("http://seerr.local:5055/api/v1/request")
                        }.shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                err.message shouldContain "HTTP 429"
                exhaustedWaits shouldContainExactly listOf(2_500L)
            } finally {
                exhaustedClient.close()
            }

            // Clamping bounds in parseRetryAfterMs
            ExternalIntegrationHttpClient.parseRetryAfterMs("0", nowMs, minMs = 1_000L, maxMs = 60_000L) shouldBe 1_000L
            ExternalIntegrationHttpClient.parseRetryAfterMs("9999", nowMs, minMs = 1_000L, maxMs = 60_000L) shouldBe 60_000L
            ExternalIntegrationHttpClient.parseRetryAfterMs(Long.MAX_VALUE.toString(), nowMs, minMs = 1_000L, maxMs = 60_000L) shouldBe
                60_000L
            ExternalIntegrationHttpClient.parseRetryAfterMs(null, nowMs, defaultMs = 4_000L) shouldBe 4_000L
        }

        test("redacts URLs and secrets on transport errors and rethrows CancellationException") {
            val secretKey = "seerr-secret-token-xyz"
            val engine =
                MockEngine {
                    throw IOException(
                        "Connection refused to https://user:pass@seerr.local:5055/api/v1/request?apikey=$secretKey (token $secretKey)",
                    )
                }
            val client =
                ExternalIntegrationHttpClient
                    .create(
                        provider = "seerr",
                        rawBaseUrl = "http://seerr.local:5055",
                        engine = engine,
                        validateSsrfDns = false,
                    ).shouldBeRight()
            try {
                val err =
                    client
                        .executeWithRateLimitBackoff(secretsToRedact = listOf(secretKey)) { http ->
                            http.get("http://seerr.local:5055/api/v1/request")
                        }.shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                err.message shouldNotContain secretKey
                err.message shouldNotContain "user:pass"
                err.message shouldContain "https://***@seerr.local:5055/api/v1/request?***"
                err.message shouldContain "(token ***)"
                ExternalIntegrationHttpClient.sanitizeErrorMessage(null) shouldBe "unexpected error"

                shouldThrow<CancellationException> {
                    client.executeWithRateLimitBackoff {
                        throw CancellationException("caller cancelled")
                    }
                }
            } finally {
                client.close()
            }
        }

        test("executeStreamingWithRateLimitBackoff enforces redirect blocking, 429 retries, origin guard, and cancellation") {
            val attempts = AtomicInteger(0)
            val waits = mutableListOf<Long>()
            val engine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/redirect" ->
                            respond(
                                content = "",
                                status = HttpStatusCode.Found,
                                headers = headersOf(HttpHeaders.Location, "http://169.254.169.254/"),
                            )
                        "/rate-limit" ->
                            if (attempts.incrementAndGet() == 1) {
                                respond("", HttpStatusCode.TooManyRequests, headersOf(HttpHeaders.RetryAfter, "2"))
                            } else {
                                respond("ok", HttpStatusCode.OK)
                            }
                        "/always-429" ->
                            respond("", HttpStatusCode.TooManyRequests, headersOf(HttpHeaders.RetryAfter, "1"))
                        else -> throw IOException("boom secret-stream-tok")
                    }
                }

            val client =
                ExternalIntegrationHttpClient
                    .create(
                        provider = "seerr",
                        rawBaseUrl = "http://seerr.local:5055",
                        engine = engine,
                        validateSsrfDns = false,
                        config = ExternalIntegrationHttpClientConfig(maxRateLimitRetries = 1),
                        delayFn = { ms -> waits += ms },
                    ).shouldBeRight()
            try {
                val redirErr =
                    client
                        .executeStreamingWithRateLimitBackoff(
                            prepareRequest = { http -> http.prepareGet("http://seerr.local:5055/redirect") },
                            onResponse = { it.status.value.right() },
                        ).shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                redirErr.message shouldContain "HTTP 302"

                val retried =
                    client
                        .executeStreamingWithRateLimitBackoff(
                            prepareRequest = { http -> http.prepareGet("http://seerr.local:5055/rate-limit") },
                            onResponse = { it.status.value.right() },
                        ).shouldBeRight()
                retried shouldBe 200
                waits shouldContainExactly listOf(2_000L)

                client
                    .executeStreamingWithRateLimitBackoff(
                        prepareRequest = { http -> http.prepareGet("http://seerr.local:5055/always-429") },
                        onResponse = { it.status.value.right() },
                    ).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                    .message shouldContain "HTTP 429"

                client
                    .executeStreamingWithRateLimitBackoff(
                        prepareRequest = { http -> http.prepareGet("https://evil.example/leak") },
                        onResponse = { it.status.value.right() },
                    ).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                    .message shouldContain "untrusted origin"

                val ioErr =
                    client
                        .executeStreamingWithRateLimitBackoff(
                            secretsToRedact = listOf("secret-stream-tok"),
                            prepareRequest = { http -> http.prepareGet("http://seerr.local:5055/fail") },
                            onResponse = { it.status.value.right() },
                        ).shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                ioErr.message shouldNotContain "secret-stream-tok"

                shouldThrow<CancellationException> {
                    client.executeStreamingWithRateLimitBackoff<Unit>(
                        prepareRequest = { throw CancellationException("cancelled") },
                        onResponse = { Unit.right() },
                    )
                }
            } finally {
                client.close()
            }
        }
    })
