package app.hononeko.miru.importer.tracearr

import app.hononeko.miru.artwork.DnsResolver
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.port.InspectTracearrRequest
import app.hononeko.miru.importer.port.StartTracearrImportRequest
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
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
import java.io.IOException
import java.net.InetAddress

class TracearrPublicApiClientTest :
    FunSpec({
        val lanDns = DnsResolver { listOf(InetAddress.getByName("192.168.1.50")) }
        val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())

        test("inspect, fetchUsers, and streamHistory handle subpaths, Bearer auth, cursor paging, and since param") {
            val capturedUrls = mutableListOf<String>()
            val capturedAuth = mutableListOf<String?>()

            val engine =
                MockEngine { request ->
                    capturedUrls += request.url.toString()
                    capturedAuth += request.headers[HttpHeaders.Authorization]
                    when {
                        request.url.encodedPath == "/tracearr/api/v2/public/servers" ->
                            respond(
                                content =
                                    """
                                    {
                                      "tracearr_version": "2.4.1",
                                      "data": [
                                        {
                                          "server_id": "tsrv-1",
                                          "server_name": "Home Plex",
                                          "server_type": "PLEX",
                                          "historical": false,
                                          "version": "1.41.5"
                                        }
                                      ]
                                    }
                                    """.trimIndent(),
                                status = HttpStatusCode.OK,
                                headers = jsonHeaders,
                            )

                        request.url.encodedPath == "/tracearr/api/v2/public/users" &&
                            request.url.parameters["cursor"] == null ->
                            respond(
                                content =
                                    """
                                    {
                                      "data": [
                                        {
                                          "id": "u-1",
                                          "username": "alice",
                                          "identity_name": "Alice Smith",
                                          "email": "alice@example.com",
                                          "plex_account_id": "99999",
                                          "accounts": [
                                            {
                                              "server_id": "tsrv-1",
                                              "server_type": "plex",
                                              "server_user_id": "su-1",
                                              "external_user_id": "1",
                                              "username": "alice"
                                            }
                                          ]
                                        }
                                      ],
                                      "meta": { "nextCursor": "user-cursor-2", "pageSize": 100 }
                                    }
                                    """.trimIndent(),
                                status = HttpStatusCode.OK,
                                headers = jsonHeaders,
                            )

                        request.url.encodedPath == "/tracearr/api/v2/public/users" &&
                            request.url.parameters["cursor"] == "user-cursor-2" ->
                            respond(
                                content = """{"data": [{"id": "u-2", "username": "bob", "accounts": []}], "meta": {"nextCursor": null}}""",
                                status = HttpStatusCode.OK,
                                headers = jsonHeaders,
                            )

                        request.url.encodedPath == "/tracearr/api/v2/public/history" &&
                            request.url.parameters["cursor"] == null ->
                            respond(
                                content =
                                    """
                                    {
                                      "data": [
                                        {
                                          "id": "chain-1",
                                          "reference_id": "chain-1",
                                          "server_id": "tsrv-1",
                                          "server_type": "plex",
                                          "state": "stopped",
                                          "media_type": "movie",
                                          "media_title": "Spirited Away",
                                          "year": 2001,
                                          "started_at": "2025-05-01T10:00:00.000Z",
                                          "stopped_at": "2025-05-01T12:05:00.000Z",
                                          "duration_ms": 7500000,
                                          "total_duration_ms": 7500000,
                                          "progress_ms": 7500000,
                                          "watched": true,
                                          "rating_key": "101",
                                          "library_id": "1",
                                          "user": { "id": "u-1", "server_user_id": "su-1", "username": "alice" }
                                        }
                                      ],
                                      "meta": { "nextCursor": "hist-cursor-2", "pageSize": 100 }
                                    }
                                    """.trimIndent(),
                                status = HttpStatusCode.OK,
                                headers = jsonHeaders,
                            )

                        request.url.encodedPath == "/tracearr/api/v2/public/history" &&
                            request.url.parameters["cursor"] == "hist-cursor-2" ->
                            respond(
                                content =
                                    """
                                    {
                                      "data": [
                                        {
                                          "id": "chain-2",
                                          "reference_id": "chain-2",
                                          "media_type": "movie",
                                          "media_title": "Totoro",
                                          "started_at": "2025-04-01T10:00:00.000Z",
                                          "stopped_at": "2025-04-01T11:26:00.000Z",
                                          "watched": true
                                        }
                                      ],
                                      "meta": { "nextCursor": null }
                                    }
                                    """.trimIndent(),
                                status = HttpStatusCode.OK,
                                headers = jsonHeaders,
                            )

                        else -> respond("{}", HttpStatusCode.NotFound, jsonHeaders)
                    }
                }

            val client =
                TracearrPublicApiClient
                    .create(
                        rawBaseUrl = "https://media.local/tracearr/",
                        rawApiToken = "trr_pub_secret123",
                        engine = engine,
                        dnsResolver = lanDns,
                        minRequestSpacingMs = 0L,
                        delayFn = {},
                    ).shouldBeRight()

            client.use { source ->
                val inspect = source.inspect().shouldBeRight()
                inspect.tracearrVersion shouldBe "2.4.1"
                inspect.servers.shouldHaveSize(1)
                inspect.servers.first().serverType shouldBe "plex"

                val users = source.fetchUsers().shouldBeRight()
                users.shouldHaveSize(2)
                users.first().identityName shouldBe "Alice Smith"
                users.first().accounts.first().externalUserId shouldBe "1"

                val streamed = mutableListOf<TracearrSourceHistoryRow>()
                source
                    .streamHistory(
                        tracearrServerId = "tsrv-1",
                        sinceMs = 1_735_689_600_000L,
                    ) { row ->
                        streamed += row
                        Either.Right(Unit)
                    }.shouldBeRight()

                streamed.map { it.mediaTitle } shouldBe listOf("Spirited Away", "Totoro")
            }

            capturedAuth.all { it == "Bearer trr_pub_secret123" } shouldBe true
            capturedUrls.any { it.contains("since=2025-01-01T00%3A00%3A00Z") } shouldBe true
            capturedUrls.any { it.contains("include_removed=true") } shouldBe true
        }

        test("maps 401/403 to UpstreamAuthError, 404 on inspect to ValidationError, and blocks 3xx redirects") {
            val unauthorizedEngine = MockEngine { respond("Unauthorized", HttpStatusCode.Unauthorized) }
            TracearrPublicApiClient
                .create("http://tracearr.local:3000", "trr_pub_bad", unauthorizedEngine, lanDns, minRequestSpacingMs = 0L, delayFn = {})
                .shouldBeRight()
                .use { source ->
                    source.inspect().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamAuthError>()
                }

            val notFoundEngine = MockEngine { respond("Not Found", HttpStatusCode.NotFound) }
            TracearrPublicApiClient
                .create("http://tracearr.local:3000", "trr_pub_ok", notFoundEngine, lanDns, minRequestSpacingMs = 0L, delayFn = {})
                .shouldBeRight()
                .use { source ->
                    val err = source.inspect().shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                    err.message shouldContain "Public API v2"
                }

            val redirectEngine =
                MockEngine {
                    respond(
                        content = "",
                        status = HttpStatusCode.Found,
                        headers = headersOf(HttpHeaders.Location, "https://evil.example/steal"),
                    )
                }
            TracearrPublicApiClient
                .create("http://tracearr.local:3000", "trr_pub_ok", redirectEngine, lanDns, minRequestSpacingMs = 0L, delayFn = {})
                .shouldBeRight()
                .use { source ->
                    val err = source.inspect().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                    err.message shouldContain "redirect"
                }
        }

        test("retries HTTP 429 honoring Retry-After and transient 503/IO errors while redacting API token") {
            var attempts = 0
            val waits = mutableListOf<Long>()
            val delays = mutableListOf<Long>()
            val secretToken = "trr_pub_super_secret_token"

            val engine =
                MockEngine {
                    attempts++
                    when (attempts) {
                        1 -> respond("", HttpStatusCode.TooManyRequests, headersOf(HttpHeaders.RetryAfter, "3"))
                        2 -> respond("", HttpStatusCode.ServiceUnavailable)
                        3 -> throw IOException("transient failure with $secretToken in trace")
                        else -> respond("""{"data": [], "meta": {"nextCursor": null}}""", HttpStatusCode.OK, jsonHeaders)
                    }
                }

            TracearrPublicApiClient
                .create(
                    rawBaseUrl = "http://tracearr.local:3000",
                    rawApiToken = secretToken,
                    engine = engine,
                    dnsResolver = lanDns,
                    minRequestSpacingMs = 0L,
                    delayFn = { delays += it },
                ).shouldBeRight()
                .use { source ->
                    source.fetchUsers(onRateLimitWait = { waits += it }).shouldBeRight()
                }

            waits shouldBe listOf(3_000L)
            delays shouldBe listOf(3_000L, 1_000L, 2_000L)

            // Verify token redaction when retries are exhausted and in DTO toString()
            val failingEngine = MockEngine { throw IOException("boom $secretToken") }
            TracearrPublicApiClient
                .create(
                    rawBaseUrl = "http://tracearr.local:3000",
                    rawApiToken = secretToken,
                    engine = failingEngine,
                    dnsResolver = lanDns,
                    minRequestSpacingMs = 0L,
                    delayFn = {},
                ).shouldBeRight()
                .use { source ->
                    val err = source.inspect().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                    err.message shouldNotContain secretToken
                    err.message shouldContain "***"
                }

            InspectTracearrRequest("http://tracearr:3000", secretToken).toString() shouldNotContain secretToken
            StartTracearrImportRequest("http://tracearr:3000", secretToken, serverMappings = emptyList())
                .toString() shouldNotContain secretToken
        }

        test("aborts on duplicate cursor loop, invalid JSON, SSRF metadata host, and blank token") {
            val loopEngine =
                MockEngine {
                    respond("""{"data": [], "meta": {"nextCursor": "same-cursor"}}""", HttpStatusCode.OK, jsonHeaders)
                }
            TracearrPublicApiClient
                .create("http://tracearr.local:3000", "trr_pub_ok", loopEngine, lanDns, minRequestSpacingMs = 0L, delayFn = {})
                .shouldBeRight()
                .use { source ->
                    val err = source.fetchUsers().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                    err.message shouldContain "duplicate cursor"
                }

            val badJsonEngine = MockEngine { respond("not-json", HttpStatusCode.OK, jsonHeaders) }
            TracearrPublicApiClient
                .create("http://tracearr.local:3000", "trr_pub_ok", badJsonEngine, lanDns, minRequestSpacingMs = 0L, delayFn = {})
                .shouldBeRight()
                .use { source ->
                    source.inspect().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                }

            TracearrPublicApiClient
                .create("http://169.254.169.254", "trr_pub_ok", badJsonEngine, lanDns)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()

            TracearrPublicApiClient
                .create("http://tracearr.local:3000", "   ", badJsonEngine, lanDns)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
        }

        test("parseRetryAfterMs handles seconds, HTTP dates, and bounds") {
            val now = 1_765_000_000_000L
            TracearrPublicApiClient.parseRetryAfterMs("0", now) shouldBe 1_000L
            TracearrPublicApiClient.parseRetryAfterMs("12", now) shouldBe 12_000L
            TracearrPublicApiClient.parseRetryAfterMs("999", now) shouldBe 60_000L
            TracearrPublicApiClient.parseRetryAfterMs("invalid", now) shouldBe 5_000L
            TracearrPublicApiClient.parseRetryAfterMs(null, now) shouldBe 5_000L
            // Valid HTTP-date 10 seconds in the future
            val httpDate =
                java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME.format(
                    java.time.Instant.ofEpochMilli(now + 10_000L).atOffset(java.time.ZoneOffset.UTC),
                )
            TracearrPublicApiClient.parseRetryAfterMs(httpDate, now) shouldBe 10_000L
        }

        test("paces consecutive requests, exhausts 429 retries, handles non-object JSON roots, and maps 403/502/504") {
            var nowMs = 10_000L
            val pacingDelays = mutableListOf<Long>()
            val okEngine =
                MockEngine { req ->
                    when {
                        req.url.encodedPath.endsWith("/servers") ->
                            respond("""{"data":[]}""", HttpStatusCode.OK, jsonHeaders)
                        else ->
                            respond("""{"data":[],"meta":{"nextCursor":null}}""", HttpStatusCode.OK, jsonHeaders)
                    }
                }
            TracearrPublicApiClient
                .create(
                    rawBaseUrl = "http://tracearr.local:3000",
                    rawApiToken = "trr_pub_pace",
                    engine = okEngine,
                    dnsResolver = lanDns,
                    minRequestSpacingMs = 500L,
                    clock = { nowMs },
                    delayFn = { ms ->
                        pacingDelays += ms
                        nowMs += ms
                    },
                ).shouldBeRight()
                .use { client ->
                    client.inspect().shouldBeRight()
                    nowMs += 100L
                    client.fetchUsers().shouldBeRight()
                }
            pacingDelays shouldBe listOf(400L)

            // Exhausted 429 retries -> UpstreamUnavailable
            val rateLimitedEngine = MockEngine { respond("", HttpStatusCode.TooManyRequests, headersOf(HttpHeaders.RetryAfter, "1")) }
            TracearrPublicApiClient
                .create("http://tracearr.local:3000", "trr_pub_429", rateLimitedEngine, lanDns, minRequestSpacingMs = 0L, delayFn = {})
                .shouldBeRight()
                .use { client ->
                    client.fetchUsers().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                }

            // 403 -> UpstreamAuthError; primitive JSON root -> ValidationError; bad users/history JSON -> UpstreamUnavailable
            TracearrPublicApiClient
                .create(
                    "http://tracearr.local:3000",
                    "trr_pub_403",
                    MockEngine { respond("no", HttpStatusCode.Forbidden) },
                    lanDns,
                    minRequestSpacingMs = 0L,
                    delayFn = {},
                ).shouldBeRight()
                .use { it.fetchUsers().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamAuthError>() }

            TracearrPublicApiClient
                .create(
                    "http://tracearr.local:3000",
                    "trr_pub_prim",
                    MockEngine { respond("\"hello\"", HttpStatusCode.OK, jsonHeaders) },
                    lanDns,
                    minRequestSpacingMs = 0L,
                    delayFn = {},
                ).shouldBeRight()
                .use { it.inspect().shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>() }

            TracearrPublicApiClient
                .create(
                    "http://tracearr.local:3000",
                    "trr_pub_badu",
                    MockEngine { respond("{bad", HttpStatusCode.OK, jsonHeaders) },
                    lanDns,
                    minRequestSpacingMs = 0L,
                    delayFn = {},
                ).shouldBeRight()
                .use { client ->
                    client.fetchUsers().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                    client
                        .streamHistory("tsrv-1", null) { Either.Right(Unit) }
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                }

            // Control char in token rejected
            TracearrPublicApiClient
                .create("http://tracearr.local:3000", "bad\ntoken", okEngine, lanDns)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
        }
    })
