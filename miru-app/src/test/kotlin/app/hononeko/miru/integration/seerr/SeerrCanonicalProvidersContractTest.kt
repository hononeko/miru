package app.hononeko.miru.integration.seerr

import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.canonical.CanonicalMediaType
import app.hononeko.miru.canonical.CanonicalRequestMediaType
import app.hononeko.miru.canonical.CanonicalSourceRef
import app.hononeko.miru.canonical.RecordedCanonicalRequest
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.integration.http.ExternalIntegrationHttpClientConfig
import app.hononeko.miru.issues.CanonicalIssueCapabilities
import app.hononeko.miru.issues.CanonicalIssueCategory
import app.hononeko.miru.issues.CanonicalIssueProvider
import app.hononeko.miru.issues.CanonicalIssueProviderContractSpec
import app.hononeko.miru.issues.CanonicalIssueStatus
import app.hononeko.miru.requests.CanonicalRequestCapabilities
import app.hononeko.miru.requests.CanonicalRequestDecision
import app.hononeko.miru.requests.CanonicalRequestDecisionOutcome
import app.hononeko.miru.requests.CanonicalRequestProvider
import app.hononeko.miru.requests.CanonicalRequestProviderContractSpec
import app.hononeko.miru.requests.CanonicalRequestStatus
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

private const val SEERR_BASE_URL = "http://seerr.internal:5055"
private const val SEERR_EXTERNAL_URL = "https://requests.example.com"
private val SEERR_API_KEY = TestCredentials.apiKey(prefix = "seerr", seed = "seerr-canonical-contract")

private fun MockRequestHandleScope.respondJson(
    body: String,
    status: HttpStatusCode = HttpStatusCode.OK,
): HttpResponseData =
    respond(
        content = body,
        status = status,
        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
    )

private fun HttpRequestData.toRecorded(): RecordedCanonicalRequest =
    RecordedCanonicalRequest(
        method = method.value,
        url = url.toString(),
        headers = headers.entries().associate { (k, v) -> k to v.joinToString(",") },
    )

private fun buildSeerrClient(
    handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
): Pair<KtorSeerrClient, () -> List<RecordedCanonicalRequest>> {
    val recorded = mutableListOf<RecordedCanonicalRequest>()
    val engine =
        MockEngine { request ->
            recorded += request.toRecorded()
            handler(request)
        }
    val client =
        KtorSeerrClient(
            engineProvider = { engine },
            validateSsrfDns = false,
            httpConfig =
                ExternalIntegrationHttpClientConfig(
                    maxRateLimitRetries = 2,
                    defaultRetryAfterMs = 1L,
                    minRetryAfterMs = 0L,
                    maxRetryAfterMs = 10L,
                ),
            delayFn = {},
        )
    return client to { recorded.toList() }
}

private fun seerrSource(externalBaseUrl: String? = SEERR_EXTERNAL_URL): CanonicalSourceRef =
    CanonicalSourceRef(
        providerType = "seerr",
        instanceId = "ext-seerr-1",
        displayName = "Seerr",
        serverId = null,
        externalBaseUrl = externalBaseUrl,
    )

private val SEERR_REQUESTS_PAGE_1 =
    """
    {
      "pageInfo": { "pages": 2, "pageSize": 2, "results": 3, "page": 1 },
      "results": [
        {
          "id": 42,
          "status": 1,
          "type": "movie",
          "is4k": true,
          "createdAt": "2026-12-20T10:00:00.000Z",
          "updatedAt": "2026-12-20T10:05:00.000Z",
          "media": {
            "mediaType": "movie",
            "tmdbId": 693134,
            "status": 2,
            "status4k": 3,
            "ratingKey4k": "rk-4k-1"
          },
          "requestedBy": {
            "id": 5,
            "displayName": "Alice",
            "email": "alice@example.com",
            "plexId": 1001
          }
        },
        {
          "id": 43,
          "status": 2,
          "type": "tv",
          "is4k": false,
          "seasons": [{ "seasonNumber": 1 }, { "seasonNumber": 2 }],
          "createdAt": "2026-12-19T10:00:00.000Z",
          "updatedAt": "2026-12-19T12:00:00.000Z",
          "media": {
            "mediaType": "tv",
            "tmdbId": 95396,
            "tvdbId": 371980,
            "status": 4,
            "mediaAddedAt": "2026-12-19T15:00:00.000Z"
          },
          "requestedBy": {
            "id": 8,
            "jellyfinUsername": "bob",
            "jellyfinUserId": "jf-user-8"
          }
        }
      ]
    }
    """.trimIndent()

private val SEERR_REQUESTS_PAGE_2 =
    """
    {
      "pageInfo": { "pages": 2, "pageSize": 2, "results": 3, "page": 2 },
      "results": [
        {
          "id": 44,
          "status": 5,
          "type": "movie",
          "is4k": false,
          "createdAt": "2026-12-18T10:00:00.000Z",
          "updatedAt": "2026-12-18T12:00:00.000Z",
          "media": { "mediaType": "movie", "tmdbId": 949, "status": 5 }
        }
      ]
    }
    """.trimIndent()

private val SEERR_ISSUES_PAGE_1 =
    """
    {
      "pageInfo": { "pages": 2, "pageSize": 2, "results": 3, "page": 1 },
      "results": [
        {
          "id": 77,
          "issueType": 3,
          "status": 1,
          "problemSeason": 1,
          "problemEpisode": 2,
          "createdAt": "2026-12-20T09:00:00.000Z",
          "updatedAt": "2026-12-20T10:00:00.000Z",
          "createdBy": { "id": 5, "displayName": "Alice", "email": "alice@example.com" },
          "media": { "mediaType": "tv", "tmdbId": 95396, "tvdbId": 371980 },
          "comments": [
            {
              "id": 301,
              "message": "Missing English subs",
              "createdAt": "2026-12-20T09:00:00.000Z",
              "user": { "id": 5, "displayName": "Alice" }
            }
          ]
        },
        {
          "id": 78,
          "issueType": 2,
          "status": 2,
          "problemSeason": 0,
          "problemEpisode": 0,
          "createdAt": "2026-12-19T09:00:00.000Z",
          "updatedAt": "2026-12-19T11:00:00.000Z",
          "createdBy": { "id": 8, "username": "bob" },
          "media": { "mediaType": "movie", "tmdbId": 949 },
          "comments": []
        }
      ]
    }
    """.trimIndent()

private val SEERR_ISSUES_PAGE_2 =
    """
    {
      "pageInfo": { "pages": 2, "pageSize": 2, "results": 3, "page": 2 },
      "results": [
        {
          "id": 79,
          "issueType": 1,
          "status": 1,
          "problemSeason": 0,
          "problemEpisode": 0,
          "createdAt": "2026-12-18T09:00:00.000Z",
          "updatedAt": "2026-12-18T09:30:00.000Z",
          "media": { "mediaType": "movie", "tmdbId": 693134 },
          "comments": []
        }
      ]
    }
    """.trimIndent()

private val SEERR_ISSUE_DETAIL =
    """
    {
      "id": 77,
      "issueType": 3,
      "status": 1,
      "problemSeason": 1,
      "problemEpisode": 2,
      "createdAt": "2026-12-20T09:00:00.000Z",
      "updatedAt": "2026-12-20T10:00:00.000Z",
      "createdBy": { "id": 5, "displayName": "Alice", "email": "alice@example.com" },
      "media": { "mediaType": "tv", "tmdbId": 95396, "tvdbId": 371980 },
      "comments": [
        {
          "id": 301,
          "message": "Missing English subs",
          "createdAt": "2026-12-20T09:00:00.000Z",
          "user": { "id": 5, "displayName": "Alice" }
        },
        {
          "id": 302,
          "message": "Investigating now",
          "createdAt": "2026-12-20T09:30:00.000Z",
          "user": { "id": 1, "displayName": "Admin" }
        }
      ]
    }
    """.trimIndent()

private fun seerrRequestDecisionJson(statusCode: Int): String =
    """
    {
      "id": 42,
      "status": $statusCode,
      "type": "movie",
      "is4k": true,
      "createdAt": "2026-12-20T10:00:00.000Z",
      "updatedAt": "2026-12-20T10:15:00.000Z",
      "media": { "mediaType": "movie", "tmdbId": 693134, "status": 3, "status4k": 3 }
    }
    """.trimIndent()

private object SeerrRequestContractHarness : CanonicalRequestProviderContractSpec.Harness {
    override val expectedProviderType: String = "seerr"
    override val secretToken: String = SEERR_API_KEY
    override val internalBaseUrl: String = SEERR_BASE_URL
    override val externalBaseUrl: String = SEERR_EXTERNAL_URL
    override val expectedCapabilities: CanonicalRequestCapabilities = SeerrCanonicalRequestProvider.CAPABILITIES
    override val sampleRequestId: String = "42"
    override val invalidCursor: String = "not-a-seerr-cursor"

    override fun assertAuthHeader(request: RecordedCanonicalRequest) {
        request.headers["X-Api-Key"] shouldBe SEERR_API_KEY
    }

    override fun createHealthyProvider(
        externalBaseUrl: String?,
    ): Pair<CanonicalRequestProvider, () -> List<RecordedCanonicalRequest>> {
        val (client, recorded) =
            buildSeerrClient { req ->
                val path = req.url.encodedPath
                when {
                    path == "/api/v1/request/count" ->
                        respondJson(
                            """
                            {
                              "total": 10, "movie": 6, "tv": 4, "pending": 2, "approved": 5,
                              "declined": 1, "processing": 3, "available": 4, "completed": 2
                            }
                            """.trimIndent(),
                        )
                    path == "/api/v1/request" && req.url.parameters["skip"] == "0" ->
                        respondJson(SEERR_REQUESTS_PAGE_1)
                    path == "/api/v1/request" && req.url.parameters["skip"] == "2" ->
                        respondJson(SEERR_REQUESTS_PAGE_2)
                    path == "/api/v1/request/42/approve" -> respondJson(seerrRequestDecisionJson(2))
                    path == "/api/v1/request/42/decline" -> respondJson(seerrRequestDecisionJson(3))
                    path == "/api/v1/request/42/retry" -> respondJson(seerrRequestDecisionJson(2))
                    path == "/api/v1/request/42" && req.method.value == "DELETE" -> respond("", HttpStatusCode.NoContent)
                    path == "/api/v1/movie/693134" ->
                        respondJson(
                            """{"title":"Dune: Part Two","releaseDate":"2024-02-27","posterPath":"/1pdfLvkbY9ohJlCjQH2CZjjYVvJ.jpg"}""",
                        )
                    path == "/api/v1/tv/95396" ->
                        respondJson("""{"name":"Severance","firstAirDate":"2022-02-17","posterPath":"/pPHpeI2X1qEd1CS1SeyrdhZ4qnT.jpg"}""")
                    else -> respond("", HttpStatusCode.NotFound)
                }
            }
        val provider =
            SeerrCanonicalRequestProvider(
                source = seerrSource(externalBaseUrl),
                enabled = true,
                credentialsResolver = { SeerrResolvedCredentials(SEERR_BASE_URL, SEERR_API_KEY).right() },
                client = client,
            )
        return provider to recorded
    }

    override fun createStatusErrorProvider(statusCode: Int): CanonicalRequestProvider {
        val (client, _) = buildSeerrClient { respond("", HttpStatusCode.fromValue(statusCode)) }
        return SeerrCanonicalRequestProvider(
            source = seerrSource(),
            enabled = true,
            credentialsResolver = { SeerrResolvedCredentials(SEERR_BASE_URL, SEERR_API_KEY).right() },
            client = client,
        )
    }

    override fun createMalformedJsonProvider(): CanonicalRequestProvider {
        val (client, _) = buildSeerrClient { respondJson("{not-json") }
        return SeerrCanonicalRequestProvider(
            source = seerrSource(),
            enabled = true,
            credentialsResolver = { SeerrResolvedCredentials(SEERR_BASE_URL, SEERR_API_KEY).right() },
            client = client,
        )
    }

    override fun createRateLimitedThenOkProvider(): Pair<CanonicalRequestProvider, () -> Int> {
        val attempts = AtomicInteger(0)
        val (client, _) =
            buildSeerrClient {
                if (attempts.incrementAndGet() == 1) {
                    respond("", HttpStatusCode.TooManyRequests, headersOf(HttpHeaders.RetryAfter, "1"))
                } else {
                    respondJson(SEERR_REQUESTS_PAGE_2)
                }
            }
        val provider =
            SeerrCanonicalRequestProvider(
                source = seerrSource(),
                enabled = true,
                credentialsResolver = { SeerrResolvedCredentials(SEERR_BASE_URL, SEERR_API_KEY).right() },
                client = client,
            )
        return provider to { attempts.get() }
    }

    override fun createIoErrorProvider(messageWithSecret: String): CanonicalRequestProvider {
        val (client, _) = buildSeerrClient { throw IOException(messageWithSecret) }
        return SeerrCanonicalRequestProvider(
            source = seerrSource(),
            enabled = true,
            credentialsResolver = { SeerrResolvedCredentials(SEERR_BASE_URL, SEERR_API_KEY).right() },
            client = client,
        )
    }
}

private object SeerrIssueContractHarness : CanonicalIssueProviderContractSpec.Harness {
    override val expectedProviderType: String = "seerr"
    override val secretToken: String = SEERR_API_KEY
    override val internalBaseUrl: String = SEERR_BASE_URL
    override val externalBaseUrl: String = SEERR_EXTERNAL_URL
    override val expectedCapabilities: CanonicalIssueCapabilities = SeerrCanonicalIssueProvider.CAPABILITIES
    override val sampleIssueId: String = "77"
    override val invalidCursor: String = "seerr:v1:-5"

    override fun assertAuthHeader(request: RecordedCanonicalRequest) {
        request.headers["X-Api-Key"] shouldBe SEERR_API_KEY
    }

    override fun createHealthyProvider(
        externalBaseUrl: String?,
    ): Pair<CanonicalIssueProvider, () -> List<RecordedCanonicalRequest>> {
        val (client, recorded) =
            buildSeerrClient { req ->
                val path = req.url.encodedPath
                when {
                    path == "/api/v1/issue/count" ->
                        respondJson("""{"total":5,"video":1,"audio":1,"subtitle":2,"others":1,"open":3,"closed":2}""")
                    path == "/api/v1/issue" && req.url.parameters["skip"] == "0" ->
                        respondJson(SEERR_ISSUES_PAGE_1)
                    path == "/api/v1/issue" && req.url.parameters["skip"] == "2" ->
                        respondJson(SEERR_ISSUES_PAGE_2)
                    path == "/api/v1/issue/77" ->
                        respondJson(SEERR_ISSUE_DETAIL)
                    else -> respond("", HttpStatusCode.NotFound)
                }
            }
        val provider =
            SeerrCanonicalIssueProvider(
                source = seerrSource(externalBaseUrl),
                enabled = true,
                credentialsResolver = { SeerrResolvedCredentials(SEERR_BASE_URL, SEERR_API_KEY).right() },
                client = client,
            )
        return provider to recorded
    }

    override fun createStatusErrorProvider(statusCode: Int): CanonicalIssueProvider {
        val (client, _) = buildSeerrClient { respond("", HttpStatusCode.fromValue(statusCode)) }
        return SeerrCanonicalIssueProvider(
            source = seerrSource(),
            enabled = true,
            credentialsResolver = { SeerrResolvedCredentials(SEERR_BASE_URL, SEERR_API_KEY).right() },
            client = client,
        )
    }

    override fun createMalformedJsonProvider(): CanonicalIssueProvider {
        val (client, _) = buildSeerrClient { respondJson("{not-json") }
        return SeerrCanonicalIssueProvider(
            source = seerrSource(),
            enabled = true,
            credentialsResolver = { SeerrResolvedCredentials(SEERR_BASE_URL, SEERR_API_KEY).right() },
            client = client,
        )
    }

    override fun createRateLimitedThenOkProvider(): Pair<CanonicalIssueProvider, () -> Int> {
        val attempts = AtomicInteger(0)
        val (client, _) =
            buildSeerrClient {
                if (attempts.incrementAndGet() == 1) {
                    respond("", HttpStatusCode.TooManyRequests, headersOf(HttpHeaders.RetryAfter, "1"))
                } else {
                    respondJson(SEERR_ISSUES_PAGE_2)
                }
            }
        val provider =
            SeerrCanonicalIssueProvider(
                source = seerrSource(),
                enabled = true,
                credentialsResolver = { SeerrResolvedCredentials(SEERR_BASE_URL, SEERR_API_KEY).right() },
                client = client,
            )
        return provider to { attempts.get() }
    }

    override fun createIoErrorProvider(messageWithSecret: String): CanonicalIssueProvider {
        val (client, _) = buildSeerrClient { throw IOException(messageWithSecret) }
        return SeerrCanonicalIssueProvider(
            source = seerrSource(),
            enabled = true,
            credentialsResolver = { SeerrResolvedCredentials(SEERR_BASE_URL, SEERR_API_KEY).right() },
            client = client,
        )
    }
}

class SeerrCanonicalProvidersContractTest :
    FunSpec({
        include(CanonicalRequestProviderContractSpec.tests("Seerr", SeerrRequestContractHarness))
        include(CanonicalIssueProviderContractSpec.tests("Seerr", SeerrIssueContractHarness))

        test("Seerr request fetchStatus leaves overlapping done and missing failed counts null") {
            val (provider, _) = SeerrRequestContractHarness.createHealthyProvider()
            val status = provider.fetchStatus().shouldBeRight()
            status.needsApproval shouldBe 2
            status.inProgress shouldBe 3
            status.failed.shouldBeNull()
            status.done.shouldBeNull()
            status.total shouldBe 10
        }

        test("Seerr requests advance skip by raw DTO count even when unparseable items are filtered out") {
            val (client, _) =
                buildSeerrClient { req ->
                    when (req.url.parameters["skip"]) {
                        "0" ->
                            respondJson(
                                """
                                {
                                  "pageInfo": { "pages": 2, "pageSize": 2, "results": 3, "page": 1 },
                                  "results": [
                                    { "id": 999, "status": 1, "type": "unsupported_type" },
                                    {
                                      "id": 42,
                                      "status": 1,
                                      "type": "movie",
                                      "is4k": false,
                                      "media": { "mediaType": "movie", "tmdbId": 10 }
                                    }
                                  ]
                                }
                                """.trimIndent(),
                            )
                        "2" -> respondJson(SEERR_REQUESTS_PAGE_2)
                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }
            val provider =
                SeerrCanonicalRequestProvider(
                    source = seerrSource(),
                    enabled = true,
                    credentialsResolver = { SeerrResolvedCredentials(SEERR_BASE_URL, SEERR_API_KEY).right() },
                    client = client,
                )

            val page1 = provider.fetchRequestsPage(cursor = null, pageSize = 2).shouldBeRight()
            page1.items shouldHaveSize 1
            page1.nextCursor shouldBe "seerr:v1:2"
            page1.items.single().title.shouldBeNull()
            page1.items.single().year.shouldBeNull()

            val page2 = provider.fetchRequestsPage(cursor = page1.nextCursor, pageSize = 2).shouldBeRight()
            page2.items.single().externalId shouldBe "44"
            page2.hasMore shouldBe false
        }

        test("Seerr disabled providers short-circuit DISABLED without decrypting credentials or issuing HTTP calls") {
            val decryptCalls = AtomicInteger(0)
            val (client, recorded) = buildSeerrClient { respond("", HttpStatusCode.InternalServerError) }
            val reqProvider =
                SeerrCanonicalRequestProvider(
                    source = seerrSource(),
                    enabled = false,
                    credentialsResolver = {
                        decryptCalls.incrementAndGet()
                        SeerrResolvedCredentials(SEERR_BASE_URL, SEERR_API_KEY).right()
                    },
                    client = client,
                )
            val issueProvider =
                SeerrCanonicalIssueProvider(
                    source = seerrSource(),
                    enabled = false,
                    credentialsResolver = {
                        decryptCalls.incrementAndGet()
                        SeerrResolvedCredentials(SEERR_BASE_URL, SEERR_API_KEY).right()
                    },
                    client = client,
                )

            val reqStatus = reqProvider.fetchStatus().shouldBeRight()
            reqStatus.enabled shouldBe false
            reqStatus.accessMode shouldBe CanonicalAccessMode.DISABLED
            reqStatus.effectiveDecisions shouldBe emptySet()
            reqProvider.fetchRequestsPage().shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()

            val issueStatus = issueProvider.fetchStatus().shouldBeRight()
            issueStatus.enabled shouldBe false
            issueStatus.accessMode shouldBe CanonicalAccessMode.DISABLED
            issueProvider.fetchIssuesPage().shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()

            decryptCalls.get() shouldBe 0
            recorded() shouldHaveSize 0
        }

        test("Seerr normalizes issue types, episode granularity, comments, and deep-links cleanly") {
            val (reqProvider, _) = SeerrRequestContractHarness.createHealthyProvider()
            reqProvider.buildDeepLinkUrl(mediaType = CanonicalRequestMediaType.TV, tmdbId = 95396L) shouldBe
                "$SEERR_EXTERNAL_URL/tv/95396"
            reqProvider.buildDeepLinkUrl() shouldBe "$SEERR_EXTERNAL_URL/requests"
            val reqPage = reqProvider.fetchRequestsPage(cursor = null, pageSize = 2).shouldBeRight()
            reqPage.items[1].seasons shouldContainExactly listOf(1, 2)
            reqPage.items[0].status shouldBe CanonicalRequestStatus.PENDING

            val (issueProvider, _) = SeerrIssueContractHarness.createHealthyProvider()
            val issueStatus = issueProvider.fetchStatus().shouldBeRight()
            issueStatus.open shouldBe 3
            issueStatus.resolved shouldBe 2
            issueStatus.dismissed.shouldBeNull()

            val detail = issueProvider.fetchIssueDetail("77").shouldBeRight()
            detail.issue.status shouldBe CanonicalIssueStatus.OPEN
            detail.issue.category shouldBe CanonicalIssueCategory.SUBTITLES
            detail.issue.target.mediaType shouldBe CanonicalMediaType.EPISODE
            detail.issue.target.seasonNumber shouldBe 1
            detail.issue.target.episodeNumber shouldBe 2
            detail.issue.target.title.shouldBeNull()
            detail.issue.reporter.shouldNotBeNull().displayName shouldBe "Alice"
            detail.activity shouldHaveSize 2
            detail.activity[0].authorRole shouldBe "reporter"
            detail.activity[1].authorRole.shouldBeNull()
            issueProvider.buildDeepLinkUrl(null) shouldBe "$SEERR_EXTERNAL_URL/issues"
        }

        test("Seerr guards cursor overflow, null resolvedAtMs without timestamps, and 400 on GET reads") {
            encodeSeerrNextCursor(
                currentSkip = Int.MAX_VALUE,
                rawCount = 1,
                requestedPageSize = 50,
                pageInfo = SeerrPageInfoDto(pages = 0, pageSize = 50, results = 0, page = 1),
            ).shouldBeNull()

            val resolvedNoTimestamps =
                SeerrIssueDto(
                    id = 99L,
                    issueType = 1,
                    status = 2,
                    createdAt = null,
                    updatedAt = null,
                ).toCanonicalMediaIssue()
            resolvedNoTimestamps.resolvedAtMs.shouldBeNull()

            SeerrRequestContractHarness
                .createStatusErrorProvider(400)
                .fetchRequestsPage()
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()

            SeerrIssueContractHarness
                .createStatusErrorProvider(400)
                .fetchIssueDetail("77")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
        }

        test("Seerr cancel dispatches DELETE returning Removed and fetchMediaTitleInfo resolves movie/tv metadata") {
            val (provider, recorded) = SeerrRequestContractHarness.createHealthyProvider()

            val cancelled = provider.applyDecision(CanonicalRequestDecision.Cancel("42")).shouldBeRight()
            cancelled shouldBe CanonicalRequestDecisionOutcome.Removed
            recorded().any { it.method == "DELETE" && it.url.endsWith("/api/v1/request/42") } shouldBe true

            val movieInfo = provider.fetchMediaTitleInfo(CanonicalRequestMediaType.MOVIE, 693134L).shouldBeRight().shouldNotBeNull()
            movieInfo.title shouldBe "Dune: Part Two"
            movieInfo.year shouldBe 2024
            movieInfo.posterPath shouldBe "/1pdfLvkbY9ohJlCjQH2CZjjYVvJ.jpg"

            val tvInfo = provider.fetchMediaTitleInfo(CanonicalRequestMediaType.TV, 95396L).shouldBeRight().shouldNotBeNull()
            tvInfo.title shouldBe "Severance"
            tvInfo.year shouldBe 2022
            tvInfo.posterPath shouldBe "/pPHpeI2X1qEd1CS1SeyrdhZ4qnT.jpg"

            provider.fetchMediaTitleInfo(CanonicalRequestMediaType.MOVIE, 0L).shouldBeRight().shouldBeNull()
        }

        test("Seerr fetchMediaTitleInfoBatch resolves credentials once and skips non-positive IDs") {
            val credentialCalls = AtomicInteger(0)
            val (client, recorded) =
                buildSeerrClient { req ->
                    when (req.url.encodedPath) {
                        "/api/v1/movie/693134" ->
                            respondJson("""{"title":"Dune: Part Two","releaseDate":"2024-02-27","posterPath":"/dune2.jpg"}""")
                        "/api/v1/tv/95396" ->
                            respondJson("""{"name":"Severance","firstAirDate":"2022-02-17","posterPath":"/sev.jpg"}""")
                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }
            val provider =
                SeerrCanonicalRequestProvider(
                    source = seerrSource(),
                    enabled = true,
                    credentialsResolver = {
                        credentialCalls.incrementAndGet()
                        SeerrResolvedCredentials(SEERR_BASE_URL, SEERR_API_KEY).right()
                    },
                    client = client,
                )

            val results =
                provider.fetchMediaTitleInfoBatch(
                    listOf(
                        CanonicalRequestMediaType.MOVIE to 0L,
                        CanonicalRequestMediaType.MOVIE to 693134L,
                        CanonicalRequestMediaType.TV to 95396L,
                        CanonicalRequestMediaType.MOVIE to 693134L,
                    ),
                )
            credentialCalls.get() shouldBe 1
            recorded() shouldHaveSize 2
            results[CanonicalRequestMediaType.MOVIE to 0L]?.shouldBeRight().shouldBeNull()
            results[CanonicalRequestMediaType.MOVIE to 693134L]?.shouldBeRight()?.title shouldBe "Dune: Part Two"
            results[CanonicalRequestMediaType.TV to 95396L]?.shouldBeRight()?.posterPath shouldBe "/sev.jpg"
        }

        test("Seerr maps APPROVED+AVAILABLE to COMPLETED, keeps PARTIALLY_AVAILABLE APPROVED, and validates posterPath") {
            val approvedAvailable =
                SeerrRequestDto(
                    id = 50L,
                    status = 2,
                    type = "movie",
                    media = SeerrRequestMediaDto(mediaType = "movie", tmdbId = 100L, status = 5),
                ).toCanonicalMediaRequest().shouldNotBeNull()
            approvedAvailable.status shouldBe CanonicalRequestStatus.COMPLETED
            approvedAvailable.status.toQueueView() shouldBe app.hononeko.miru.requests.CanonicalRequestQueueView.DONE

            val approvedPartial =
                SeerrRequestDto(
                    id = 51L,
                    status = 2,
                    type = "tv",
                    media = SeerrRequestMediaDto(mediaType = "tv", tmdbId = 101L, status = 4),
                ).toCanonicalMediaRequest().shouldNotBeNull()
            approvedPartial.status shouldBe CanonicalRequestStatus.APPROVED
            approvedPartial.status.toQueueView() shouldBe app.hononeko.miru.requests.CanonicalRequestQueueView.IN_PROGRESS

            val validPoster = SeerrMediaDetailsDto(title = "Ok", posterPath = "/valid_1.webp").toCanonicalTitleInfo()
            validPoster?.posterPath shouldBe "/valid_1.webp"

            val malformedPosters =
                listOf(
                    "/../secret.jpg",
                    "/nested/poster.jpg",
                    "https://evil.example/poster.jpg",
                    "/poster.jpg?token=1",
                    "/poster.svg",
                    "/" + "a".repeat(130) + ".jpg",
                )
            for (bad in malformedPosters) {
                SeerrMediaDetailsDto(title = "Bad", posterPath = bad)
                    .toCanonicalTitleInfo()
                    ?.posterPath
                    .shouldBeNull()
            }
        }
    })
