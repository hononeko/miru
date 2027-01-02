package app.hononeko.miru.integration.seerr

import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.integration.ExternalMediaAvailabilityStatus
import app.hononeko.miru.integration.ExternalMediaType
import app.hononeko.miru.integration.ExternalRequestStatus
import app.hononeko.miru.integration.SeerrNotificationTypeFlags
import app.hononeko.miru.integration.SeerrWebhookAgentSettings
import app.hononeko.miru.integration.SeerrWebhookCustomHeader
import app.hononeko.miru.integration.http.ExternalIntegrationHttpClientConfig
import io.ktor.http.content.TextContent
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeLessThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteChannel
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicInteger

class KtorSeerrClientTest :
    FunSpec({
        test("testConnection verifies authenticated request endpoint and enriches version from status") {
            val seenPaths = mutableListOf<String>()
            val seenKeys = mutableListOf<String?>()
            val engine =
                MockEngine { request ->
                    seenPaths += request.url.encodedPathAndQuery
                    seenKeys += request.headers["X-Api-Key"]
                    when (request.url.encodedPath) {
                        "/api/v1/request" ->
                            respond(
                                content = """{"pageInfo":{"pages":1,"pageSize":1,"results":0,"page":1},"results":[]}""",
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        "/api/v1/status" ->
                            respond(
                                content = """{"version":"2.5.1","commitTag":"abc123"}""",
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }
            val client =
                KtorSeerrClient(
                    engineProvider = { engine },
                    validateSsrfDns = false,
                )

            val res = client.testConnection("http://seerr.local:5055/", "my-seerr-api-key").shouldBeRight()
            res.ok shouldBe true
            res.version shouldBe "2.5.1"
            res.message shouldBe "Connected to Seerr v2.5.1"
            seenPaths shouldBe listOf("/api/v1/request?take=1&skip=0", "/api/v1/status")
            seenKeys shouldBe listOf("my-seerr-api-key", "my-seerr-api-key")
        }

        test("testConnection succeeds without version when /status fails, and maps 401/403/500/HTML/blank key cleanly") {
            val statusFailEngine =
                MockEngine { request ->
                    when (request.url.encodedPath) {
                        "/api/v1/request" ->
                            respond(
                                content = """{"pageInfo":{"pages":0,"pageSize":1,"results":0,"page":1},"results":[]}""",
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        else -> respond("boom", HttpStatusCode.InternalServerError)
                    }
                }
            val okNoVersion =
                KtorSeerrClient(engineProvider = { statusFailEngine }, validateSsrfDns = false)
                    .testConnection("http://seerr.local:5055", "key-1")
                    .shouldBeRight()
            okNoVersion.ok shouldBe true
            okNoVersion.version shouldBe null
            okNoVersion.message shouldBe "Connected to Seerr"

            // 401 -> UpstreamAuthError
            val unauthClient =
                KtorSeerrClient(
                    engineProvider = { MockEngine { respond("Unauthorized", HttpStatusCode.Unauthorized) } },
                    validateSsrfDns = false,
                )
            unauthClient
                .testConnection("http://seerr.local:5055", "bad-key")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamAuthError>()

            // 403 -> UpstreamAuthError
            val forbiddenClient =
                KtorSeerrClient(
                    engineProvider = { MockEngine { respond("Forbidden", HttpStatusCode.Forbidden) } },
                    validateSsrfDns = false,
                )
            forbiddenClient
                .testConnection("http://seerr.local:5055", "bad-key")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamAuthError>()

            // HTML 200 (e.g. reverse proxy login page) -> UpstreamUnavailable with secret redacted
            val htmlClient =
                KtorSeerrClient(
                    engineProvider = {
                        MockEngine {
                            respond(
                                content = "<html><body>Sign in super-secret-key</body></html>",
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Text.Html.toString()),
                            )
                        }
                    },
                    validateSsrfDns = false,
                )
            val htmlErr =
                htmlClient
                    .testConnection("http://seerr.local:5055", "super-secret-key")
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            htmlErr.message shouldNotContain "super-secret-key"

            // Blank API key -> ValidationError
            unauthClient
                .testConnection("http://seerr.local:5055", "   ")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
        }

        test("fetchRequestsPage maps Overseerr/Jellyseerr/4K fields, handles 429 retry, and skips malformed items") {
            val attempts = AtomicInteger(0)
            val waited = mutableListOf<Long>()
            val payload =
                """
                {
                  "pageInfo": { "pages": 2, "pageSize": 50, "results": 3, "page": 1 },
                  "results": [
                    {
                      "id": 10,
                      "status": 2,
                      "type": "movie",
                      "is4k": false,
                      "createdAt": "2026-01-10T12:00:00.000Z",
                      "updatedAt": "2026-01-10T13:00:00.000Z",
                      "media": {
                        "id": 500,
                        "mediaType": "movie",
                        "tmdbId": 603,
                        "status": 5,
                        "status4k": 1,
                        "ratingKey": "rk-matrix",
                        "mediaAddedAt": "2026-01-11T08:00:00.000Z"
                      },
                      "requestedBy": {
                        "id": 7,
                        "email": "alice@example.com",
                        "plexUsername": "alice_plex",
                        "plexId": 987654
                      }
                    },
                    {
                      "id": 11,
                      "status": 5,
                      "type": "tv",
                      "is4k": true,
                      "createdAt": "2026-02-01T10:00:00+02:00",
                      "media": {
                        "id": 501,
                        "mediaType": "tv",
                        "tmdbId": 1396,
                        "tvdbId": 81189,
                        "status": 2,
                        "status4k": 4,
                        "jellyfinMediaId4k": "jf-bb-4k",
                        "updatedAt": "2026-02-02T10:00:00.000Z"
                      },
                      "requestedBy": {
                        "id": 8,
                        "displayName": "Bob",
                        "plexId": "112233",
                        "jellyfinUserId": "a1b2c3d4-e5f6-4708-8901-23456789abcd"
                      }
                    },
                    {
                      "id": 12,
                      "status": 1,
                      "type": "unknown_type"
                    }
                  ]
                }
                """.trimIndent()

            val engine =
                MockEngine {
                    if (attempts.incrementAndGet() == 1) {
                        respond(
                            content = "",
                            status = HttpStatusCode.TooManyRequests,
                            headers = headersOf(HttpHeaders.RetryAfter, "2"),
                        )
                    } else {
                        respond(
                            content = payload,
                            status = HttpStatusCode.OK,
                            headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                        )
                    }
                }
            val client =
                KtorSeerrClient(
                    engineProvider = { engine },
                    validateSsrfDns = false,
                    httpConfig = ExternalIntegrationHttpClientConfig(maxRateLimitRetries = 2),
                    delayFn = { ms -> waited += ms },
                )

            val page = client.fetchRequestsPage("http://seerr.local:5055", "api-key-123", take = 50, skip = 0).shouldBeRight()
            attempts.get() shouldBe 2
            waited shouldBe listOf(2_000L)
            page.page shouldBe 1
            page.totalPages shouldBe 2
            page.totalResults shouldBe 3
            page.results shouldHaveSize 2

            val movie = page.results[0]
            movie.requestId shouldBe 10L
            movie.status shouldBe ExternalRequestStatus.APPROVED
            movie.mediaStatus shouldBe ExternalMediaAvailabilityStatus.AVAILABLE
            movie.is4k shouldBe false
            movie.mediaType shouldBe ExternalMediaType.MOVIE
            movie.tmdbId shouldBe 603L
            movie.ratingKey shouldBe "rk-matrix"
            movie.requester.externalUserId shouldBe 7L
            movie.requester.plexId shouldBe "987654"
            movie.requester.email shouldBe "alice@example.com"
            movie.requester.displayName shouldBe "alice_plex"
            movie.requestedAtMs shouldBe 1_768_046_400_000L
            movie.availableAtMs shouldBe 1_768_118_400_000L

            val tv = page.results[1]
            tv.requestId shouldBe 11L
            tv.status shouldBe ExternalRequestStatus.COMPLETED
            tv.mediaStatus shouldBe ExternalMediaAvailabilityStatus.PARTIALLY_AVAILABLE
            tv.is4k shouldBe true
            tv.mediaType shouldBe ExternalMediaType.TV
            tv.tmdbId shouldBe 1396L
            tv.tvdbId shouldBe 81189L
            tv.jellyfinMediaId4k shouldBe "jf-bb-4k"
            tv.requester.plexId shouldBe "112233"
            tv.requester.jellyfinUserId shouldBe "a1b2c3d4-e5f6-4708-8901-23456789abcd"
            tv.requester.displayName shouldBe "Bob"
            // Falls back to media.updatedAt when mediaAddedAt is absent and status is PARTIALLY_AVAILABLE
            tv.availableAtMs shouldBe 1_770_026_400_000L
        }

        test("maps all Seerr request and media status codes deterministically") {
            mapSeerrRequestStatus(1) shouldBe ExternalRequestStatus.PENDING
            mapSeerrRequestStatus(2) shouldBe ExternalRequestStatus.APPROVED
            mapSeerrRequestStatus(3) shouldBe ExternalRequestStatus.DECLINED
            mapSeerrRequestStatus(4) shouldBe ExternalRequestStatus.FAILED
            mapSeerrRequestStatus(5) shouldBe ExternalRequestStatus.COMPLETED
            mapSeerrRequestStatus(99) shouldBe ExternalRequestStatus.UNKNOWN

            mapSeerrMediaStatus(1) shouldBe ExternalMediaAvailabilityStatus.UNKNOWN
            mapSeerrMediaStatus(2) shouldBe ExternalMediaAvailabilityStatus.PENDING
            mapSeerrMediaStatus(3) shouldBe ExternalMediaAvailabilityStatus.PROCESSING
            mapSeerrMediaStatus(4) shouldBe ExternalMediaAvailabilityStatus.PARTIALLY_AVAILABLE
            mapSeerrMediaStatus(5) shouldBe ExternalMediaAvailabilityStatus.AVAILABLE
            mapSeerrMediaStatus(6) shouldBe ExternalMediaAvailabilityStatus.DELETED
            mapSeerrMediaStatus(99) shouldBe ExternalMediaAvailabilityStatus.UNKNOWN
        }

        test("enforces streaming response size cap before buffering full payloads in memory") {
            val apiKey = TestCredentials.apiKey(prefix = "seerr", seed = "seerr-stream-cap")
            val maxBytes = 2048

            // 1. Declared Content-Length exceeding cap rejected immediately
            val headerCapClient =
                KtorSeerrClient(
                    engineProvider = {
                        MockEngine {
                            respond(
                                content = """{"pageInfo":{"pages":1,"pageSize":1,"results":0,"page":1},"results":[]}""",
                                status = HttpStatusCode.OK,
                                headers =
                                    headersOf(
                                        HttpHeaders.ContentType to listOf(ContentType.Application.Json.toString()),
                                        HttpHeaders.ContentLength to listOf((maxBytes + 128).toString()),
                                    ),
                            )
                        }
                    },
                    validateSsrfDns = false,
                    maxResponseBodyBytes = maxBytes,
                )
            val hdrErr =
                headerCapClient
                    .fetchRequestsPage("http://seerr.local:5055", apiKey, take = 10, skip = 0)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            hdrErr.message shouldContain "exceeds maximum size"

            // 2. Chunked / unknown-length oversized stream aborts early without draining producer
            val channel = ByteChannel(autoFlush = true)
            val chunksWritten = AtomicInteger(0)
            val writerJob =
                launch(Dispatchers.IO) {
                    val chunk = ByteArray(16 * 1024) { 'a'.code.toByte() }
                    try {
                        // Attempt to stream 32 MiB (far exceeding Ktor's 1 MiB ByteChannel buffer)
                        repeat(2048) {
                            channel.writeFully(chunk, 0, chunk.size)
                            chunksWritten.incrementAndGet()
                        }
                        channel.close()
                    } catch (_: Throwable) {
                        // Expected once streaming reader aborts at maxBytes
                    }
                }
            try {
                val streamingClient =
                    KtorSeerrClient(
                        engineProvider = {
                            MockEngine {
                                respond(
                                    content = channel,
                                    status = HttpStatusCode.OK,
                                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                                )
                            }
                        },
                        validateSsrfDns = false,
                        maxResponseBodyBytes = maxBytes,
                    )
                val streamErr =
                    streamingClient
                        .fetchRequestsPage("http://seerr.local:5055", apiKey, take = 10, skip = 0)
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                streamErr.message shouldContain "exceeds maximum size"
                // Must stop well before draining 32 MiB (2048 chunks), allowing headroom for Ktor's 2-stage ByteChannel buffers
                chunksWritten.get() shouldBeLessThan 512
            } finally {
                writerJob.cancel()
                channel.close()
            }

            // 3. Oversized /api/v1/status degrades gracefully (version = null) during testConnection
            val oversizedStatusClient =
                KtorSeerrClient(
                    engineProvider = {
                        MockEngine { req ->
                            when (req.url.encodedPath) {
                                "/api/v1/request" ->
                                    respond(
                                        content = """{"pageInfo":{"pages":0,"pageSize":1,"results":0,"page":1},"results":[]}""",
                                        status = HttpStatusCode.OK,
                                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                                    )
                                "/api/v1/status" ->
                                    respond(
                                        content = "x".repeat(maxBytes + 64),
                                        status = HttpStatusCode.OK,
                                        headers =
                                            headersOf(
                                                HttpHeaders.ContentType to listOf(ContentType.Application.Json.toString()),
                                                HttpHeaders.ContentLength to listOf((maxBytes + 64).toString()),
                                            ),
                                    )
                                else -> respond("", HttpStatusCode.NotFound)
                            }
                        }
                    },
                    validateSsrfDns = false,
                    maxResponseBodyBytes = maxBytes,
                )
            val testRes = oversizedStatusClient.testConnection("http://seerr.local:5055", apiKey).shouldBeRight()
            testRes.ok shouldBe true
            testRes.version shouldBe null
        }

        test("fetchMediaDetails parses >64 KiB TMDB payloads including title, year, and posterPath") {
            val apiKey = TestCredentials.apiKey(prefix = "seerr", seed = "seerr-media-details-large")
            val padding = "x".repeat(160 * 1024)
            val largePayload =
                """{"title":"The Odyssey","releaseDate":"2026-07-17","posterPath":"/odysseyPoster_1.jpg","overview":"$padding"}"""
            val client =
                KtorSeerrClient(
                    engineProvider = {
                        MockEngine {
                            respond(
                                content = largePayload,
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        }
                    },
                    validateSsrfDns = false,
                )

            val details =
                client
                    .fetchMediaDetails(
                        baseUrl = "http://seerr.local:5055",
                        apiKey = apiKey,
                        mediaType = app.hononeko.miru.canonical.CanonicalRequestMediaType.MOVIE,
                        tmdbId = 1170608L,
                    ).shouldBeRight()
            details.title shouldBe "The Odyssey"
            details.releaseDate shouldBe "2026-07-17"
            details.posterPath shouldBe "/odysseyPoster_1.jpg"
        }

        test("getWebhookSettings and updateWebhookSettings parse and serialize Seerr webhook settings with defaults") {
            val apiKey = TestCredentials.apiKey(prefix = "seerr", seed = "seerr-webhook-crud")
            val bearer = TestCredentials.token(seed = "seerr-webhook-bearer")
            val customSecret = TestCredentials.token(seed = "seerr-webhook-custom-hdr")
            var capturedPostBody: String? = null
            var capturedPath: String? = null

            val engine =
                MockEngine { req ->
                    capturedPath = req.url.encodedPath
                    when (req.method.value) {
                        "GET" ->
                            respond(
                                content =
                                    """
                                    {
                                      "enabled": true,
                                      "embedPoster": false,
                                      "types": 7902,
                                      "options": {
                                        "webhookUrl": "http://miru:8080/api/v1/webhooks/inbound/ep-1",
                                        "authHeader": "Bearer $bearer",
                                        "jsonPayload": "{\"notification_type\":\"{{notification_type}}\"}",
                                        "customHeaders": [{"key":"X-Test","value":"$customSecret"}],
                                        "supportVariables": false
                                      }
                                    }
                                    """.trimIndent(),
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        "POST" -> {
                            capturedPostBody = (req.body as? TextContent)?.text
                            // Seerr >= 3.3.0 returns base64(JSON.stringify("{}")) = base64("\"{}\"") = "Int9Ig=="
                            respond(
                                content = """{"enabled":false,"types":0,"options":{"jsonPayload":"Int9Ig=="}}""",
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        }
                        else -> respond("", HttpStatusCode.MethodNotAllowed)
                    }
                }

            val client = KtorSeerrClient(engineProvider = { engine }, validateSsrfDns = false)
            val fetched = client.getWebhookSettings("http://seerr.local:5055", apiKey).shouldBeRight()
            capturedPath shouldBe "/api/v1/settings/notifications/webhook"
            fetched.enabled shouldBe true
            fetched.embedPoster shouldBe false
            fetched.types shouldBe 7902
            fetched.webhookUrl shouldBe "http://miru:8080/api/v1/webhooks/inbound/ep-1"
            fetched.authHeader shouldBe "Bearer $bearer"
            fetched.jsonPayload shouldBe """{"notification_type":"{{notification_type}}"}"""
            fetched.customHeaders shouldHaveSize 1
            fetched.customHeaders[0].key shouldBe "X-Test"

            // Updating with defaults (enabled=false, types=0) must explicitly encode false/0 values
            val disableSettings =
                SeerrWebhookAgentSettings(
                    enabled = false,
                    embedPoster = false,
                    types = 0,
                    webhookUrl = "",
                    authHeader = "",
                    jsonPayload = "{}",
                    customHeaders = emptyList(),
                    supportVariables = false,
                )
            client.updateWebhookSettings("http://seerr.local:5055", apiKey, disableSettings).shouldBeRight()
            capturedPostBody!! shouldContain """"enabled":false"""
            capturedPostBody!! shouldContain """"types":0"""
            capturedPostBody!! shouldContain """"supportVariables":false"""
            capturedPostBody!! shouldContain """"jsonPayload":"{}""""
        }

        test("testWebhookSettings handles 204 success, 500 delivery failure with secret redaction, and 401 auth errors") {
            val apiKey = TestCredentials.apiKey(prefix = "seerr", seed = "seerr-webhook-test")
            val bearer = TestCredentials.token(seed = "seerr-webhook-test-bearer")
            val customSecret = TestCredentials.token(seed = "seerr-webhook-test-hdr")
            val sampleSettings =
                SeerrWebhookAgentSettings(
                    enabled = true,
                    types = SeerrNotificationTypeFlags.ALL_REQUEST_EVENTS,
                    webhookUrl = "http://miru:8080/api/v1/webhooks/inbound/ep-1",
                    authHeader = "Bearer $bearer",
                    jsonPayload = """{"notification_type":"{{notification_type}}"}""",
                    customHeaders = listOf(SeerrWebhookCustomHeader("X-Secret", customSecret)),
                )

            // 204 No Content -> ok=true
            val okClient =
                KtorSeerrClient(
                    engineProvider = { MockEngine { respond("", HttpStatusCode.NoContent) } },
                    validateSsrfDns = false,
                )
            val okRes = okClient.testWebhookSettings("http://seerr.local:5055", apiKey, sampleSettings).shouldBeRight()
            okRes.ok shouldBe true

            // 500 with JSON error echoing secrets -> ok=false with secrets redacted
            val failClient =
                KtorSeerrClient(
                    engineProvider = {
                        MockEngine {
                            respond(
                                content = """{"message":"Failed to deliver with $bearer and $customSecret"}""",
                                status = HttpStatusCode.InternalServerError,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        }
                    },
                    validateSsrfDns = false,
                )
            val failRes = failClient.testWebhookSettings("http://seerr.local:5055", apiKey, sampleSettings).shouldBeRight()
            failRes.ok shouldBe false
            failRes.message!! shouldContain "Failed to deliver"
            failRes.message!! shouldNotContain bearer
            failRes.message!! shouldNotContain customSecret

            // 500 with empty body -> default message
            val emptyFailClient =
                KtorSeerrClient(
                    engineProvider = { MockEngine { respond("", HttpStatusCode.InternalServerError) } },
                    validateSsrfDns = false,
                )
            val emptyFail = emptyFailClient.testWebhookSettings("http://seerr.local:5055", apiKey, sampleSettings).shouldBeRight()
            emptyFail.ok shouldBe false
            emptyFail.message!! shouldContain "HTTP 500"

            // 401 -> UpstreamAuthError
            val unauthClient =
                KtorSeerrClient(
                    engineProvider = { MockEngine { respond("Unauthorized", HttpStatusCode.Unauthorized) } },
                    validateSsrfDns = false,
                )
            unauthClient
                .testWebhookSettings("http://seerr.local:5055", apiKey, sampleSettings)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamAuthError>()
        }

        test("detects legacy Overseerr/Jellyseerr double-encoded jsonPayload dialect, decodes object payloads, and redacts decode errors") {
            val apiKey = TestCredentials.apiKey(prefix = "seerr", seed = "seerr-legacy-dialect")
            val bearer = TestCredentials.token(seed = "seerr-legacy-bearer")
            val postedPayloads = mutableListOf<String>()
            val testPayloads = mutableListOf<String>()

            // Legacy Overseerr/Jellyseerr/Seerr <= 3.2.0 base64-encodes req.body.options.jsonPayload verbatim without JSON.stringify
            val legacyEngine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/api/v1/settings/notifications/webhook" ->
                            if (req.method.value == "GET") {
                                // Object-typed jsonPayload (e.g. legacy corrupted settings) must decode cleanly without throwing
                                val objectPayloadJson =
                                    """{"enabled":true,"types":2,"options":{""" +
                                        """"webhookUrl":"http://miru:8080/api/v1/webhooks/inbound/ep-1",""" +
                                        """"authHeader":"Bearer $bearer",""" +
                                        """"jsonPayload":{"notification_type":"{{notification_type}}"}}}"""
                                respond(
                                    content = objectPayloadJson,
                                    status = HttpStatusCode.OK,
                                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                                )
                            } else {
                                val text = (req.body as? TextContent)?.text.orEmpty()
                                postedPayloads += text
                                val parsed = SeerrJson.decodeFromString<SeerrWebhookAgentRequestDto>(text)
                                val b64 = java.util.Base64.getEncoder().encodeToString(parsed.options.jsonPayload.toByteArray())
                                respond(
                                    content = """{"enabled":true,"types":2,"options":{"jsonPayload":"$b64"}}""",
                                    status = HttpStatusCode.OK,
                                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                                )
                            }
                        "/api/v1/settings/notifications/webhook/test" -> {
                            val text = (req.body as? TextContent)?.text.orEmpty()
                            testPayloads += text
                            val parsed = SeerrJson.decodeFromString<SeerrWebhookAgentRequestDto>(text)
                            // Legacy server requires double-encoded string starting with '"'
                            if (parsed.options.jsonPayload.trim().startsWith("\"")) {
                                respond("", HttpStatusCode.NoContent)
                            } else {
                                respond(
                                    content = """{"message":"Unexpected token o in JSON"}""",
                                    status = HttpStatusCode.InternalServerError,
                                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                                )
                            }
                        }
                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }

            val client = KtorSeerrClient(engineProvider = { legacyEngine }, validateSsrfDns = false)
            val fetched = client.getWebhookSettings("http://overseerr.local:5055", apiKey).shouldBeRight()
            fetched.jsonPayload shouldContain "notification_type"

            val settings =
                SeerrWebhookAgentSettings(
                    enabled = true,
                    types = SeerrNotificationTypeFlags.ALL_REQUEST_EVENTS,
                    webhookUrl = "http://miru:8080/api/v1/webhooks/inbound/ep-1",
                    authHeader = "Bearer $bearer",
                    jsonPayload = """{"notification_type":"{{notification_type}}"}""",
                )
            client.updateWebhookSettings("http://overseerr.local:5055", apiKey, settings).shouldBeRight()
            // First POST detected legacy raw `{...}` base64 -> immediate second POST double-encoded it!
            postedPayloads shouldHaveSize 2
            val secondDto = SeerrJson.decodeFromString<SeerrWebhookAgentRequestDto>(postedPayloads[1])
            secondDto.options.jsonPayload.startsWith("\"") shouldBe true

            // Cached legacy dialect means testWebhookSettings succeeds on the VERY FIRST attempt!
            val testRes = client.testWebhookSettings("http://overseerr.local:5055", apiKey, settings).shouldBeRight()
            testRes.ok shouldBe true
            testPayloads shouldHaveSize 1

            // Cold client (uncached) also auto-retries legacy double-encoded test payload on 500
            val coldClient = KtorSeerrClient(engineProvider = { legacyEngine }, validateSsrfDns = false)
            coldClient.testWebhookSettings("http://overseerr.local:5055", apiKey, settings).shouldBeRight().ok shouldBe true

            // Malformed GET /webhook payload must NEVER leak authHeader or webhookUrl path tokens into MiruError.message
            val malformedClient =
                KtorSeerrClient(
                    engineProvider = {
                        MockEngine {
                            val badJson =
                                """{"enabled":"not-a-bool","options":{"authHeader":"Bearer $bearer",""" +
                                    """"webhookUrl":"https://discord.com/api/webhooks/1/SECRET_PATH"}}"""
                            respond(
                                content = badJson,
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                            )
                        }
                    },
                    validateSsrfDns = false,
                )
            val decodeErr = malformedClient.getWebhookSettings("http://seerr.local:5055", apiKey).shouldBeLeft()
            decodeErr.message shouldNotContain bearer
            decodeErr.message shouldNotContain "SECRET_PATH"

            // DTO toString() redacts all secret fields
            val dtoStr = settings.toRequestDto().toString()
            dtoStr shouldNotContain bearer
            dtoStr shouldNotContain "ep-1"
            SeerrWebhookCustomHeaderDto("X-Key", "super-val").toString() shouldNotContain "super-val"
        }
    })
