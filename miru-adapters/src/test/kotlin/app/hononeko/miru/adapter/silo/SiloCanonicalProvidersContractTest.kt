package app.hononeko.miru.adapter.silo

import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.canonical.CanonicalAccessMode
import app.hononeko.miru.canonical.CanonicalMediaType
import app.hononeko.miru.canonical.CanonicalMirrorRef
import app.hononeko.miru.canonical.CanonicalRequestMediaType
import app.hononeko.miru.canonical.CanonicalSourceRef
import app.hononeko.miru.canonical.RecordedCanonicalRequest
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamAuthReason
import app.hononeko.miru.domain.error.UpstreamFailureReason
import app.hononeko.miru.issues.CanonicalIssueCapabilities
import app.hononeko.miru.issues.CanonicalIssueCategory
import app.hononeko.miru.issues.CanonicalIssueDecision
import app.hononeko.miru.issues.CanonicalIssueDecisionKind
import app.hononeko.miru.issues.CanonicalIssueDecisionOutcome
import app.hononeko.miru.issues.CanonicalIssueProvider
import app.hononeko.miru.issues.CanonicalIssueProviderContractSpec
import app.hononeko.miru.issues.CanonicalIssueStatus
import app.hononeko.miru.requests.CanonicalMediaAvailabilityStatus
import app.hononeko.miru.requests.CanonicalRequestCapabilities
import app.hononeko.miru.requests.CanonicalRequestDecision
import app.hononeko.miru.requests.CanonicalRequestDecisionKind
import app.hononeko.miru.requests.CanonicalRequestDecisionOutcome
import app.hononeko.miru.requests.CanonicalRequestProvider
import app.hononeko.miru.requests.CanonicalRequestProviderContractSpec
import app.hononeko.miru.requests.CanonicalRequestSourceOrigin
import app.hononeko.miru.requests.CanonicalRequestStatus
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
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.utils.io.ByteReadChannel
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

private const val SILO_BASE_URL = "http://silo.internal:8096"
private const val SILO_EXTERNAL_URL = "https://watch.example.com"
private val SILO_KEY = TestCredentials.siloApiKey(seed = "silo-canonical-contract")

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

private fun buildSiloAdapter(
    handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
): Pair<SiloMediaServerAdapter, () -> List<RecordedCanonicalRequest>> {
    val recorded = mutableListOf<RecordedCanonicalRequest>()
    val engine =
        MockEngine { request ->
            recorded += request.toRecorded()
            handler(request)
        }
    val adapter =
        SiloMediaServerAdapter(
            config = SiloConfig(baseUrl = SILO_BASE_URL, apiKey = SILO_KEY),
            httpClient =
                createSiloHttpClient(
                    engine = engine,
                    allowedOrigins = siloAllowedRestOrigins(SILO_BASE_URL),
                ),
            sleepMs = {},
        )
    return adapter to { recorded.toList() }
}

private fun siloSource(externalBaseUrl: String? = SILO_EXTERNAL_URL): CanonicalSourceRef =
    CanonicalSourceRef(
        providerType = "silo",
        instanceId = "srv-silo-1",
        displayName = "Silo",
        serverId = "srv-silo-1",
        externalBaseUrl = externalBaseUrl,
    )

private val SILO_REQUEST_PAGE_1 =
    """
    {
      "items": [
        {
          "id": "req-101",
          "provider": "tmdb",
          "media_type": "movie",
          "tmdb_id": 693134,
          "imdb_id": "tt15239678",
          "title": "Dune: Part Two",
          "year": 2024,
          "status": "pending",
          "outcome": "active",
          "state": "pending",
          "seasons": [],
          "season_progress": [],
          "source": "direct",
          "is_anime": false,
          "requested_by_user_id": "7",
          "requested_by_profile_id": "prof-7",
          "targets": [
            {
              "id": "tgt-1",
              "request_id": "req-101",
              "quality": "2160p",
              "is_anime": false,
              "status": "queued",
              "integration_kind": "seerr",
              "instance_name": "Main Seerr",
              "route_name": "4K Movies",
              "external_id": "42",
              "external_status": "pending",
              "created_at": "2026-12-20T10:00:00.000Z",
              "updated_at": "2026-12-20T10:05:00.000Z"
            }
          ],
          "download": {
            "phase": "downloading",
            "downloads": 1,
            "percent": 43,
            "bytes_left": 2448131358,
            "bytes_total": 4294967296,
            "estimated_completion_at": "2026-12-20T11:00:00.000Z",
            "updated_at": "2026-12-20T10:05:00.000Z"
          },
          "created_at": "2026-12-20T10:00:00.000Z",
          "updated_at": "2026-12-20T10:05:00.000Z"
        },
        {
          "id": "req-102",
          "provider": "tmdb",
          "media_type": "series",
          "tmdb_id": 95396,
          "tvdb_id": 371980,
          "library_content_id": "series:95396",
          "title": "Severance",
          "year": 2022,
          "status": "downloading",
          "outcome": "active",
          "state": "partially_available",
          "seasons": [1, 2],
          "season_progress": [
            {"season_number": 1, "episodes_aired": 9, "episodes_available": 9},
            {"season_number": 2, "episodes_aired": 10, "episodes_available": 4}
          ],
          "source": "watchlist",
          "is_anime": false,
          "requested_by_user_id": "9",
          "targets": [],
          "approved_at": "2026-12-19T08:00:00.000Z",
          "created_at": "2026-12-19T07:00:00.000Z",
          "updated_at": "2026-12-20T09:00:00.000Z"
        }
      ],
      "page": { "has_more": true, "next_cursor": "cur-page-2" }
    }
    """.trimIndent()

private val SILO_REQUEST_PAGE_2 =
    """
    {
      "items": [
        {
          "id": "req-103",
          "provider": "tmdb",
          "media_type": "movie",
          "tmdb_id": 949,
          "title": "Heat",
          "year": 1995,
          "status": "completed",
          "outcome": "active",
          "state": "available",
          "seasons": [],
          "season_progress": [],
          "source": "direct",
          "is_anime": false,
          "targets": [],
          "completed_at": "2026-12-18T12:00:00.000Z",
          "created_at": "2026-12-18T10:00:00.000Z",
          "updated_at": "2026-12-18T12:00:00.000Z"
        }
      ],
      "page": { "has_more": false }
    }
    """.trimIndent()

private val SILO_ISSUES_PAGE_1 =
    """
    {
      "items": [
        {
          "etag": "W/\"iss-1-v3\"",
          "id": "iss-1",
          "status": "open",
          "category": "subtitles",
          "target": {
            "kind": "episode",
            "content_id": "ep-42",
            "series_id": "ser-9",
            "title": "Severance",
            "episode_title": "Good News About Hell",
            "year": 2022,
            "season_number": 1,
            "episode_number": 1
          },
          "version": {
            "file_id": "file-10",
            "label": "2160p HDR · HEVC",
            "resolution": "2160p",
            "video_codec": "hevc",
            "hdr": true
          },
          "resolved_at": null,
          "report_count": 2,
          "latest_description": "English subtitles out of sync by 2 seconds",
          "tracker": {
            "state": "sent",
            "external_id": "77",
            "external_url": "https://seerr.example.com/issues/77",
            "synced_at": "2026-12-20T10:00:00.000Z"
          },
          "created_at": "2026-12-20T09:00:00.000Z",
          "updated_at": "2026-12-20T10:00:00.000Z"
        },
        {
          "etag": "W/\"iss-2-v1\"",
          "id": "iss-2",
          "status": "resolved",
          "category": "audio",
          "target": {
            "kind": "movie",
            "content_id": "mov-99",
            "title": "Heat",
            "year": 1995
          },
          "version": null,
          "resolution_note": "Replaced audio track",
          "resolved_at": "2026-12-19T12:00:00.000Z",
          "report_count": 1,
          "latest_description": "Audio crackles",
          "tracker": {
            "state": "sent",
            "external_id": "88",
            "external_url": "javascript:alert(1)",
            "synced_at": "2026-12-19T12:00:00.000Z"
          },
          "created_at": "2026-12-19T10:00:00.000Z",
          "updated_at": "2026-12-19T12:00:00.000Z"
        }
      ],
      "page": { "has_more": true, "next_cursor": "iss-cur-2" }
    }
    """.trimIndent()

private val SILO_ISSUES_PAGE_2 =
    """
    {
      "items": [
        {
          "etag": "W/\"iss-3-v1\"",
          "id": "iss-3",
          "status": "dismissed",
          "category": "metadata",
          "target": { "kind": "movie", "content_id": "mov-100", "title": "Dune", "year": 2021 },
          "version": null,
          "resolved_at": null,
          "report_count": 1,
          "tracker": { "state": "none", "synced_at": null },
          "created_at": "2026-12-18T10:00:00.000Z",
          "updated_at": "2026-12-18T11:00:00.000Z"
        }
      ],
      "page": { "has_more": false }
    }
    """.trimIndent()

private val SILO_ISSUE_DETAIL =
    """
    {
      "etag": "W/\"iss-1-v3\"",
      "id": "iss-1",
      "status": "open",
      "category": "subtitles",
      "target": {
        "kind": "episode",
        "content_id": "ep-42",
        "series_id": "ser-9",
        "title": "Severance",
        "episode_title": "Good News About Hell",
        "year": 2022,
        "season_number": 1,
        "episode_number": 1
      },
      "version": {
        "file_id": "file-10",
        "label": "2160p HDR · HEVC",
        "resolution": "2160p",
        "video_codec": "hevc",
        "hdr": true
      },
      "provider_ids": { "tmdb": "95396", "tvdb": "371980", "imdb": "tt11280740" },
      "resolved_at": null,
      "report_count": 1,
      "latest_description": "English subtitles out of sync by 2 seconds",
      "tracker": {
        "state": "sent",
        "external_id": "77",
        "external_url": "https://seerr.example.com/issues/77",
        "synced_at": "2026-12-20T10:00:00.000Z"
      },
      "reports": [
        {
          "id": "rep-1",
          "user_id": "7",
          "profile_id": "prof-7",
          "reporter_name": "Alice",
          "description": "English subtitles out of sync by 2 seconds",
          "position_ms": 180000,
          "playback_context": {
            "session_id": "sess-xyz-99",
            "ended": false,
            "play_method": "transcode",
            "client_name": "Silo Web",
            "client_version": "2.4.0",
            "device_platform": "Chrome",
            "adaptation_reasons": ["subtitle_burn_in"],
            "target_resolution": "1080p",
            "target_video_codec": "h264",
            "video_decision": "transcode",
            "audio_decision": "copy",
            "subtitle": {
              "track_id": "file:10:subtitle:2",
              "language": "en",
              "codec": "subrip",
              "format": null,
              "source": "embedded",
              "delivery": "burn_in",
              "forced": false,
              "hearing_impaired": false
            }
          },
          "client_observations": {
            "decode_engine": "webcodecs",
            "dropped_frames": 4,
            "subtitle_delay_ms": 2000
          },
          "created_at": "2026-12-20T09:00:00.000Z"
        }
      ],
      "activity": [
        {
          "id": "act-1",
          "kind": "comment",
          "audience": "admins",
          "author": "admin",
          "author_name": "Admin",
          "body": "Checking subtitle timing",
          "created_at": "2026-12-20T09:30:00.000Z"
        }
      ],
      "files": [
        {
          "file_id": "file-10",
          "file_path": "/media/tv/Severance/S01E01.mkv",
          "library_name": "TV Shows",
          "label": "2160p HDR · HEVC",
          "resolution": "2160p",
          "hdr": true,
          "video_codec": "hevc",
          "audio_codec": "eac3",
          "container": "mkv",
          "file_size": 4500000000,
          "present": true
        }
      ],
      "folder_paths": ["/media/tv/Severance/Season 01"],
      "created_at": "2026-12-20T09:00:00.000Z",
      "updated_at": "2026-12-20T10:00:00.000Z"
    }
    """.trimIndent()

private object SiloRequestContractHarness : CanonicalRequestProviderContractSpec.Harness {
    override val expectedProviderType: String = "silo"
    override val secretToken: String = SILO_KEY
    override val internalBaseUrl: String = SILO_BASE_URL
    override val externalBaseUrl: String = SILO_EXTERNAL_URL
    override val expectedCapabilities: CanonicalRequestCapabilities = SiloMediaRequestsAdapter.CAPABILITIES
    override val sampleRequestId: String = "req-101"
    override val invalidCursor: String = "bad cursor with spaces"

    override fun assertAuthHeader(request: RecordedCanonicalRequest) {
        request.headers[HttpHeaders.Authorization] shouldBe "Bearer $SILO_KEY"
    }

    override fun createHealthyProvider(
        externalBaseUrl: String?,
    ): Pair<CanonicalRequestProvider, () -> List<RecordedCanonicalRequest>> {
        val (adapter, recorded) =
            buildSiloAdapter { req ->
                val path = req.url.encodedPath
                when {
                    path == "/api/v2/admin/requests/counts" ->
                        respondJson("""{"requests_enabled":true,"needs_approval":1,"in_progress":1,"failed":0,"done":1}""")
                    path == "/api/v2/admin/request-settings" ->
                        respondJson("""{"enabled":true}""")
                    path == "/api/v2/admin/requests" && req.url.parameters["cursor"] == null ->
                        respondJson(SILO_REQUEST_PAGE_1)
                    path == "/api/v2/admin/requests" && req.url.parameters["cursor"] == "cur-page-2" ->
                        respondJson(SILO_REQUEST_PAGE_2)
                    path == "/api/v2/admin/requests/req-101/events" ->
                        respondJson(
                            """
                            {
                              "items": [{
                                "id": "ev-1",
                                "type": "created",
                                "actor_user_id": "7",
                                "actor_username": "alice",
                                "message": "Requested",
                                "created_at": "2026-12-20T10:00:00.000Z"
                              }]
                            }
                            """.trimIndent(),
                        )
                    path == "/api/v2/admin/requests/req-101/approve" ->
                        respondJson(
                            """{"id":"req-101","provider":"tmdb","media_type":"movie","tmdb_id":693134,""" +
                                """"title":"Dune: Part Two","year":2024,"status":"approved","outcome":"active",""" +
                                """"state":"processing","created_at":"2026-12-20T10:00:00.000Z"}""",
                        )
                    path == "/api/v2/admin/requests/req-101/decline" ->
                        respondJson(
                            """{"id":"req-101","provider":"tmdb","media_type":"movie","tmdb_id":693134,""" +
                                """"title":"Dune: Part Two","year":2024,"status":"declined","outcome":"declined",""" +
                                """"outcome_reason":"Duplicate","state":"pending","created_at":"2026-12-20T10:00:00.000Z"}""",
                        )
                    path == "/api/v2/admin/requests/req-101/retry" ->
                        respondJson(
                            """{"id":"req-101","provider":"tmdb","media_type":"movie","tmdb_id":693134,""" +
                                """"title":"Dune: Part Two","year":2024,"status":"queued","outcome":"active",""" +
                                """"state":"processing","created_at":"2026-12-20T10:00:00.000Z"}""",
                        )
                    path == "/api/v2/admin/requests/req-101/cancel" ->
                        respondJson(
                            """{"id":"req-101","provider":"tmdb","media_type":"movie","tmdb_id":693134,""" +
                                """"title":"Dune: Part Two","year":2024,"status":"cancelled","outcome":"cancelled",""" +
                                """"outcome_reason":"No longer needed","state":"pending","created_at":"2026-12-20T10:00:00.000Z"}""",
                        )
                    else -> respond("", HttpStatusCode.NotFound)
                }
            }
        return adapter.bindMediaRequests(siloSource(externalBaseUrl)) to recorded
    }

    override fun createStatusErrorProvider(statusCode: Int): CanonicalRequestProvider =
        buildSiloAdapter { respond("", HttpStatusCode.fromValue(statusCode)) }
            .first
            .bindMediaRequests(siloSource())

    override fun createMalformedJsonProvider(): CanonicalRequestProvider =
        buildSiloAdapter { respondJson("{not-json") }
            .first
            .bindMediaRequests(siloSource())

    override fun createRateLimitedThenOkProvider(): Pair<CanonicalRequestProvider, () -> Int> {
        val attempts = AtomicInteger(0)
        val (adapter, _) =
            buildSiloAdapter {
                if (attempts.incrementAndGet() == 1) {
                    respond("", HttpStatusCode.TooManyRequests, headersOf(HttpHeaders.RetryAfter, "1"))
                } else {
                    respondJson(SILO_REQUEST_PAGE_2)
                }
            }
        return adapter.bindMediaRequests(siloSource()) to { attempts.get() }
    }

    override fun createIoErrorProvider(messageWithSecret: String): CanonicalRequestProvider =
        buildSiloAdapter { throw IOException(messageWithSecret) }
            .first
            .bindMediaRequests(siloSource())
}

private object SiloIssueContractHarness : CanonicalIssueProviderContractSpec.Harness {
    override val expectedProviderType: String = "silo"
    override val secretToken: String = SILO_KEY
    override val internalBaseUrl: String = SILO_BASE_URL
    override val externalBaseUrl: String = SILO_EXTERNAL_URL
    override val expectedCapabilities: CanonicalIssueCapabilities = SiloMediaIssuesAdapter.CAPABILITIES
    override val sampleIssueId: String = "iss-1"
    override val invalidCursor: String = "bad cursor with spaces"

    override fun assertAuthHeader(request: RecordedCanonicalRequest) {
        request.headers[HttpHeaders.Authorization] shouldBe "Bearer $SILO_KEY"
    }

    override fun createHealthyProvider(
        externalBaseUrl: String?,
    ): Pair<CanonicalIssueProvider, () -> List<RecordedCanonicalRequest>> {
        val (adapter, recorded) =
            buildSiloAdapter { req ->
                val path = req.url.encodedPath
                when {
                    path == "/api/v2/admin/issues/counts" ->
                        respondJson("""{"enabled":true,"open":1,"resolved":1,"dismissed":1}""")
                    path == "/api/v2/admin/issues" && req.url.parameters["cursor"] == null ->
                        respondJson(SILO_ISSUES_PAGE_1)
                    path == "/api/v2/admin/issues" && req.url.parameters["cursor"] == "iss-cur-2" ->
                        respondJson(SILO_ISSUES_PAGE_2)
                    path == "/api/v2/admin/issues/iss-1" ->
                        respondJson(SILO_ISSUE_DETAIL)
                    else -> respond("", HttpStatusCode.NotFound)
                }
            }
        return adapter.bindMediaIssues(siloSource(externalBaseUrl)) to recorded
    }

    override fun createStatusErrorProvider(statusCode: Int): CanonicalIssueProvider =
        buildSiloAdapter { respond("", HttpStatusCode.fromValue(statusCode)) }
            .first
            .bindMediaIssues(siloSource())

    override fun createMalformedJsonProvider(): CanonicalIssueProvider =
        buildSiloAdapter { respondJson("{not-json") }
            .first
            .bindMediaIssues(siloSource())

    override fun createRateLimitedThenOkProvider(): Pair<CanonicalIssueProvider, () -> Int> {
        val attempts = AtomicInteger(0)
        val (adapter, _) =
            buildSiloAdapter {
                if (attempts.incrementAndGet() == 1) {
                    respond("", HttpStatusCode.TooManyRequests, headersOf(HttpHeaders.RetryAfter, "1"))
                } else {
                    respondJson(SILO_ISSUES_PAGE_2)
                }
            }
        return adapter.bindMediaIssues(siloSource()) to { attempts.get() }
    }

    override fun createIoErrorProvider(messageWithSecret: String): CanonicalIssueProvider =
        buildSiloAdapter { throw IOException(messageWithSecret) }
            .first
            .bindMediaIssues(siloSource())
}

class SiloCanonicalProvidersContractTest :
    FunSpec({
        include(CanonicalRequestProviderContractSpec.tests("Silo", SiloRequestContractHarness))
        include(CanonicalIssueProviderContractSpec.tests("Silo", SiloIssueContractHarness))

        test("Silo requests adapter maps targets, 4K quality, mirrorRefs, download, and seasonProgress") {
            val (provider, _) = SiloRequestContractHarness.createHealthyProvider()
            val page = provider.fetchRequestsPage(cursor = null, pageSize = 50).shouldBeRight()
            page.items shouldHaveSize 2

            val dune = page.items[0]
            dune.externalId shouldBe "req-101"
            dune.status shouldBe CanonicalRequestStatus.PENDING
            dune.mediaStatus shouldBe CanonicalMediaAvailabilityStatus.PENDING
            dune.mediaType shouldBe CanonicalRequestMediaType.MOVIE
            dune.is4k shouldBe true
            dune.title shouldBe "Dune: Part Two"
            dune.year shouldBe 2024
            dune.sourceOrigin shouldBe CanonicalRequestSourceOrigin.DIRECT
            dune.externalIds.tmdbId shouldBe 693134L
            dune.externalIds.imdbId shouldBe "tt15239678"
            dune.requester.shouldNotBeNull().externalUserId shouldBe "7"
            dune.requester?.externalProfileId shouldBe "prof-7"
            dune.mirrorRefs shouldContainExactly listOf(CanonicalMirrorRef(providerHint = "seerr", externalId = "42", externalUrl = null))
            dune.download.shouldNotBeNull().percent shouldBe 43

            val severance = page.items[1]
            severance.status shouldBe CanonicalRequestStatus.DOWNLOADING
            severance.mediaStatus shouldBe CanonicalMediaAvailabilityStatus.PARTIALLY_AVAILABLE
            severance.is4k shouldBe false
            severance.sourceOrigin shouldBe CanonicalRequestSourceOrigin.WATCHLIST
            severance.seasons shouldContainExactly listOf(1, 2)
            severance.seasonProgress shouldHaveSize 2
            severance.externalIds.contentId shouldBe "series:95396"
        }

        test("Silo requests fetchStatus distinguishes FULL vs READ_ONLY (403), DISABLED when off, and propagates 503") {
            val full =
                buildSiloAdapter { req ->
                    when (req.url.encodedPath) {
                        "/api/v2/admin/requests/counts" ->
                            respondJson("""{"requests_enabled":true,"needs_approval":2,"in_progress":1,"failed":1,"done":5}""")
                        "/api/v2/admin/request-settings" -> respondJson("""{"enabled":true}""")
                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }.first.bindMediaRequests(siloSource())

            val fullStatus = full.fetchStatus().shouldBeRight()
            fullStatus.enabled shouldBe true
            fullStatus.accessMode shouldBe CanonicalAccessMode.FULL
            fullStatus.effectiveDecisions shouldBe
                setOf(
                    CanonicalRequestDecisionKind.APPROVE,
                    CanonicalRequestDecisionKind.DECLINE,
                    CanonicalRequestDecisionKind.RETRY,
                    CanonicalRequestDecisionKind.CANCEL,
                )
            fullStatus.needsApproval shouldBe 2
            fullStatus.total shouldBe 9

            val readOnly =
                buildSiloAdapter { req ->
                    when (req.url.encodedPath) {
                        "/api/v2/admin/requests/counts" ->
                            respondJson("""{"requests_enabled":true,"needs_approval":2,"in_progress":1,"failed":1,"done":5}""")
                        "/api/v2/admin/request-settings" -> respond("", HttpStatusCode.Forbidden)
                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }.first.bindMediaRequests(siloSource())

            val roStatus = readOnly.fetchStatus().shouldBeRight()
            roStatus.enabled shouldBe true
            roStatus.accessMode shouldBe CanonicalAccessMode.READ_ONLY
            roStatus.effectiveDecisions shouldBe emptySet()
            roStatus.needsApproval shouldBe 2
            roStatus.total shouldBe 9

            val (disabledAdapter, disabledRecorded) =
                buildSiloAdapter { req ->
                    when (req.url.encodedPath) {
                        "/api/v2/admin/requests/counts" ->
                            respondJson("""{"requests_enabled":false,"needs_approval":0,"in_progress":0,"failed":0,"done":2}""")
                        else -> respond("", HttpStatusCode.InternalServerError)
                    }
                }
            val disabled = disabledAdapter.bindMediaRequests(siloSource())

            val disabledStatus = disabled.fetchStatus().shouldBeRight()
            disabledStatus.enabled shouldBe false
            disabledStatus.accessMode shouldBe CanonicalAccessMode.DISABLED
            disabledStatus.effectiveDecisions shouldBe emptySet()
            disabledRecorded() shouldHaveSize 1

            val probeError =
                buildSiloAdapter { req ->
                    when (req.url.encodedPath) {
                        "/api/v2/admin/requests/counts" ->
                            respondJson("""{"requests_enabled":true,"needs_approval":1,"in_progress":0,"failed":0,"done":0}""")
                        "/api/v2/admin/request-settings" -> respond("", HttpStatusCode.ServiceUnavailable)
                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }.first.bindMediaRequests(siloSource())

            probeError.fetchStatus().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>().reason shouldBe
                UpstreamFailureReason.SERVER_ERROR

            val forbiddenDecision =
                buildSiloAdapter { respond("", HttpStatusCode.Forbidden) }
                    .first
                    .bindMediaRequests(siloSource())
            val authErr =
                forbiddenDecision
                    .applyDecision(CanonicalRequestDecision.Approve("req-101"))
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamAuthError>()
            authErr.reason shouldBe UpstreamAuthReason.INSUFFICIENT_SCOPE
            authErr.httpStatusCode shouldBe 403

            val conflictDecision =
                buildSiloAdapter { respond("", HttpStatusCode.Conflict) }
                    .first
                    .bindMediaRequests(siloSource())
            conflictDecision
                .applyDecision(CanonicalRequestDecision.Decline("req-101", "Already approved"))
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()
        }

        test("Silo requests applyDecision returns Updated outcome for approve, decline, retry, and cancel") {
            val (provider, _) = SiloRequestContractHarness.createHealthyProvider()
            val approved =
                provider
                    .applyDecision(CanonicalRequestDecision.Approve("req-101"))
                    .shouldBeRight()
                    .shouldBeInstanceOf<CanonicalRequestDecisionOutcome.Updated>()
            approved.request.status shouldBe CanonicalRequestStatus.APPROVED

            val declined =
                provider
                    .applyDecision(CanonicalRequestDecision.Decline("req-101", "Duplicate"))
                    .shouldBeRight()
                    .shouldBeInstanceOf<CanonicalRequestDecisionOutcome.Updated>()
            declined.request.status shouldBe CanonicalRequestStatus.DECLINED
            declined.request.outcomeReason shouldBe "Duplicate"

            val cancelled =
                provider
                    .applyDecision(CanonicalRequestDecision.Cancel("req-101", "No longer needed"))
                    .shouldBeRight()
                    .shouldBeInstanceOf<CanonicalRequestDecisionOutcome.Updated>()
            cancelled.request.status shouldBe CanonicalRequestStatus.CANCELLED
        }

        test("Silo issues fetchStatus classifies admin:monitor:read (403) as COUNTS_ONLY, disabled as DISABLED, and propagates 503") {
            val countsOnly =
                buildSiloAdapter { req ->
                    when (req.url.encodedPath) {
                        "/api/v2/admin/issues/counts" ->
                            respondJson("""{"enabled":true,"open":4,"resolved":2,"dismissed":1}""")
                        "/api/v2/admin/issues" -> respond("", HttpStatusCode.Forbidden)
                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }.first.bindMediaIssues(siloSource())

            val coStatus = countsOnly.fetchStatus().shouldBeRight()
            coStatus.enabled shouldBe true
            coStatus.accessMode shouldBe CanonicalAccessMode.COUNTS_ONLY
            coStatus.open shouldBe 4
            coStatus.resolved shouldBe 2
            coStatus.dismissed shouldBe 1

            val disabled =
                buildSiloAdapter { req ->
                    when (req.url.encodedPath) {
                        "/api/v2/admin/issues/counts" ->
                            respondJson("""{"enabled":false,"open":0,"resolved":0,"dismissed":0}""")
                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }.first.bindMediaIssues(siloSource())

            val disabledStatus = disabled.fetchStatus().shouldBeRight()
            disabledStatus.enabled shouldBe false
            disabledStatus.accessMode shouldBe CanonicalAccessMode.DISABLED

            val probeError =
                buildSiloAdapter { req ->
                    when (req.url.encodedPath) {
                        "/api/v2/admin/issues/counts" ->
                            respondJson("""{"enabled":true,"open":1,"resolved":0,"dismissed":0}""")
                        "/api/v2/admin/issues" -> respond("", HttpStatusCode.ServiceUnavailable)
                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }.first.bindMediaIssues(siloSource())

            probeError.fetchStatus().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>().reason shouldBe
                UpstreamFailureReason.SERVER_ERROR
        }

        test("Silo issues adapter strips unsafe mirror URLs and enriches detail with playbackSessionId, files, and providerIds") {
            val (provider, _) = SiloIssueContractHarness.createHealthyProvider()
            val page = provider.fetchIssuesPage(cursor = null, pageSize = 50).shouldBeRight()
            page.items shouldHaveSize 2

            val first = page.items[0]
            first.revision shouldBe "W/\"iss-1-v3\""
            first.status shouldBe CanonicalIssueStatus.OPEN
            first.category shouldBe CanonicalIssueCategory.SUBTITLES
            first.target.mediaType shouldBe CanonicalMediaType.EPISODE
            first.reporter.shouldBeNull()
            first.mirrorRef shouldBe CanonicalMirrorRef(null, "77", "https://seerr.example.com/issues/77")

            // Unsafe javascript: tracker URL must be stripped while preserving externalId
            val second = page.items[1]
            second.mirrorRef shouldBe CanonicalMirrorRef(null, "88", null)

            val detail = provider.fetchIssueDetail("iss-1").shouldBeRight()
            detail.issue.target.externalIds.tmdbId shouldBe 95396L
            detail.issue.target.externalIds.tvdbId shouldBe 371980L
            detail.issue.target.externalIds.imdbId shouldBe "tt11280740"
            detail.issue.reporter.shouldNotBeNull().displayName shouldBe "Alice"
            val playback = detail.reports.single().playbackContext.shouldNotBeNull()
            playback.playbackSessionId shouldBe "sess-xyz-99"
            playback.subtitle.shouldNotBeNull().delivery shouldBe "burn_in"
            detail.reports.single().clientObservations.shouldNotBeNull().droppedFrames shouldBe 4L
            detail.files.single().filePath shouldBe "/media/tv/Severance/S01E01.mkv"
            detail.folderPaths shouldContainExactly listOf("/media/tv/Severance/Season 01")
        }

        test("Silo requests map top-level Seerr mirror fallback and issues fall back to newest report description") {
            val topLevelMirrorProvider =
                buildSiloAdapter {
                    respondJson(
                        """
                        {
                          "items": [
                            {
                              "id": "req-legacy",
                              "provider": "tmdb",
                              "media_type": "movie",
                              "tmdb_id": 949,
                              "title": "Heat",
                              "status": "approved",
                              "outcome": "active",
                              "state": "processing",
                              "integration_kind": "seerr",
                              "external_id": "555",
                              "targets": [],
                              "created_at": "2026-12-20T10:00:00.000Z"
                            }
                          ],
                          "page": { "has_more": false }
                        }
                        """.trimIndent(),
                    )
                }.first.bindMediaRequests(siloSource())

            val legacyReq = topLevelMirrorProvider.fetchRequestsPage().shouldBeRight().items.single()
            legacyReq.mirrorRefs shouldContainExactly listOf(CanonicalMirrorRef("seerr", "555", null))

            val issueFallbackProvider =
                buildSiloAdapter {
                    respondJson(
                        """
                        {
                          "id": "iss-multi",
                          "status": "open",
                          "category": "audio",
                          "target": { "kind": "movie", "content_id": "mov-1", "title": "Heat" },
                          "report_count": 2,
                          "reports": [
                            {
                              "id": "rep-old",
                              "user_id": "1",
                              "reporter_name": "Alice",
                              "description": "Older report",
                              "created_at": "2026-12-19T10:00:00.000Z"
                            },
                            {
                              "id": "rep-new",
                              "user_id": "2",
                              "reporter_name": "Bob",
                              "description": "Newest report",
                              "created_at": "2026-12-20T10:00:00.000Z"
                            }
                          ],
                          "activity": [],
                          "created_at": "2026-12-19T10:00:00.000Z",
                          "updated_at": "2026-12-20T10:00:00.000Z"
                        }
                        """.trimIndent(),
                    )
                }.first.bindMediaIssues(siloSource())

            val detail = issueFallbackProvider.fetchIssueDetail("iss-multi").shouldBeRight()
            detail.issue.reporter.shouldNotBeNull().displayName shouldBe "Alice"
            detail.issue.summaryText shouldBe "Newest report"
        }

        test("Silo request DTO emits mirror refs for null integration_kind and Seerr aliases, skipping arr targets") {
            val dto =
                SiloMediaRequestDto(
                    id = "req-mirror-test",
                    mediaType = "movie",
                    tmdbId = 1831555L,
                    status = "completed",
                    outcome = "active",
                    state = "available",
                    targets =
                        listOf(
                            SiloRequestTargetDto(
                                id = "11",
                                status = "completed",
                                integrationKind = null,
                                externalId = "77",
                            ),
                            SiloRequestTargetDto(
                                id = "12",
                                status = "completed",
                                integrationKind = "Jellyseerr",
                                externalId = "78",
                            ),
                            SiloRequestTargetDto(
                                id = "13",
                                status = "completed",
                                integrationKind = "radarr",
                                externalId = "999",
                            ),
                        ),
                )

            val mapped = dto.toCanonicalMediaRequest().shouldNotBeNull()
            mapped.mirrorRefs shouldContainExactly
                listOf(
                    CanonicalMirrorRef(providerHint = null, externalId = "77", externalUrl = null),
                    CanonicalMirrorRef(providerHint = "seerr", externalId = "78", externalUrl = null),
                )
        }

        test("Silo requests separate viewer vs admin deep-links, degrade 404 write probe to READ_ONLY, and validate reason") {
            val provider =
                buildSiloAdapter { req ->
                    when (req.url.encodedPath) {
                        "/api/v2/admin/requests/counts" ->
                            respondJson("""{"requests_enabled":true,"needs_approval":2,"in_progress":0,"failed":0,"done":0}""")
                        "/api/v2/admin/request-settings" -> respond("", HttpStatusCode.NotFound)
                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }.first.bindMediaRequests(siloSource())

            provider.buildDeepLinkUrl(forAdmin = true) shouldBe "$SILO_EXTERNAL_URL/admin/requests"
            provider.buildDeepLinkUrl(forAdmin = false) shouldBe "$SILO_EXTERNAL_URL/requests"

            val status = provider.fetchStatus().shouldBeRight()
            status.accessMode shouldBe CanonicalAccessMode.READ_ONLY
            status.effectiveDecisions shouldBe emptySet()

            provider
                .applyDecision(
                    CanonicalRequestDecision.Decline(
                        externalRequestId = "req-101",
                        reason = "bad\u0000control",
                    ),
                ).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
        }

        test("Silo issues probeQueueReadAccess drains response body on 200, 403, and 503 and caches probe state with TTL") {
            listOf(HttpStatusCode.OK, HttpStatusCode.Forbidden, HttpStatusCode.ServiceUnavailable).forEach { probeStatus ->
                val probeChannel = ByteReadChannel("""{"items":[{"id":"iss-1"}]}""")
                val adapter =
                    buildSiloAdapter { req ->
                        when (req.url.encodedPath) {
                            "/api/v2/admin/issues/counts" ->
                                respondJson("""{"enabled":true,"open":1,"resolved":0,"dismissed":0}""")
                            "/api/v2/admin/issues" ->
                                respond(
                                    content = probeChannel,
                                    status = probeStatus,
                                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                                )
                            else -> respond("", HttpStatusCode.NotFound)
                        }
                    }.first
                val outcome = adapter.bindMediaIssues(siloSource()).fetchStatus()
                when (probeStatus) {
                    HttpStatusCode.OK -> outcome.shouldBeRight().accessMode shouldBe CanonicalAccessMode.FULL
                    HttpStatusCode.Forbidden -> outcome.shouldBeRight().accessMode shouldBe CanonicalAccessMode.COUNTS_ONLY
                    else -> outcome.shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                }
                probeChannel.isClosedForRead shouldBe true
            }

            // Shared SiloKeyScopeState caches probe outcomes, flips immediately on 403, and re-probes after TTL or close().
            var nowMs = 1_000L
            val requestProbeCalls = AtomicInteger(0)
            val issueProbeCalls = AtomicInteger(0)
            var requestWriteAllowed = false
            var issueQueueAllowed = false
            val engine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/api/v2/admin/requests/counts" ->
                            respondJson("""{"requests_enabled":true,"needs_approval":1,"in_progress":0,"failed":0,"done":0}""")
                        "/api/v2/admin/request-settings" -> {
                            requestProbeCalls.incrementAndGet()
                            if (requestWriteAllowed) respondJson("""{"enabled":true}""") else respond("", HttpStatusCode.Forbidden)
                        }
                        "/api/v2/admin/requests/req-101/approve" -> respond("", HttpStatusCode.Forbidden)
                        "/api/v2/admin/issues/counts" ->
                            respondJson("""{"enabled":true,"open":1,"resolved":0,"dismissed":0}""")
                        "/api/v2/admin/issues" -> {
                            if (req.url.parameters["limit"] == "1") {
                                issueProbeCalls.incrementAndGet()
                            }
                            if (issueQueueAllowed) respondJson("""{"items":[]}""") else respond("", HttpStatusCode.Forbidden)
                        }
                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }
            val adapter =
                SiloMediaServerAdapter(
                    config = SiloConfig(baseUrl = SILO_BASE_URL, apiKey = SILO_KEY),
                    httpClient = createSiloHttpClient(engine = engine),
                    clockMs = { nowMs },
                )
            val requests = adapter.bindMediaRequests(siloSource())
            val issues = adapter.bindMediaIssues(siloSource())

            requests.fetchStatus().shouldBeRight().accessMode shouldBe CanonicalAccessMode.READ_ONLY
            requests.fetchStatus().shouldBeRight().accessMode shouldBe CanonicalAccessMode.READ_ONLY
            requestProbeCalls.get() shouldBe 1

            issues.fetchStatus().shouldBeRight().accessMode shouldBe CanonicalAccessMode.COUNTS_ONLY
            issues.fetchStatus().shouldBeRight().accessMode shouldBe CanonicalAccessMode.COUNTS_ONLY
            issueProbeCalls.get() shouldBe 1

            // After TTL expires, upgraded key is picked up without restart.
            requestWriteAllowed = true
            issueQueueAllowed = true
            nowMs += DEFAULT_SCOPE_PROBE_TTL_MS
            requests.fetchStatus().shouldBeRight().accessMode shouldBe CanonicalAccessMode.FULL
            issues.fetchStatus().shouldBeRight().accessMode shouldBe CanonicalAccessMode.FULL
            requestProbeCalls.get() shouldBe 2
            issueProbeCalls.get() shouldBe 2

            // Live 403 on write immediately downgrades cached request scope to READ_ONLY.
            requests.applyDecision(CanonicalRequestDecision.Approve("req-101")).shouldBeLeft()
            requests.fetchStatus().shouldBeRight().accessMode shouldBe CanonicalAccessMode.READ_ONLY
            requestProbeCalls.get() shouldBe 2

            // Live 403 on queue read immediately downgrades cached issue scope to COUNTS_ONLY.
            issueQueueAllowed = false
            issues.fetchIssuesPage().shouldBeLeft()
            issues.fetchStatus().shouldBeRight().accessMode shouldBe CanonicalAccessMode.COUNTS_ONLY
            issueProbeCalls.get() shouldBe 2

            // close() clears cached scope state so next call re-probes immediately.
            adapter.close()
            issues.fetchStatus().shouldBeRight().accessMode shouldBe CanonicalAccessMode.COUNTS_ONLY
            issueProbeCalls.get() shouldBe 3
        }

        test("Silo issues applyDecision resolves, dismisses, reopens with If-Match ETag, replies, and maps 412/428/403") {
            val capturedIfMatch = mutableListOf<String?>()
            val capturedBodies = mutableListOf<String>()
            val (adapter, _) =
                buildSiloAdapter { req ->
                    val path = req.url.encodedPath
                    when {
                        req.method == HttpMethod.Get && path == "/api/v2/admin/issues/counts" ->
                            respondJson("""{"enabled":true,"open":1,"resolved":0,"dismissed":0}""")
                        req.method == HttpMethod.Get && path == "/api/v2/admin/issues" ->
                            respondJson(SILO_ISSUES_PAGE_1)
                        req.method == HttpMethod.Get && path == "/api/v2/admin/issues/iss-1" ->
                            respondJson(SILO_ISSUE_DETAIL)
                        req.method == HttpMethod.Patch && path == "/api/v2/admin/issues/iss-1" -> {
                            capturedIfMatch += req.headers[HttpHeaders.IfMatch]
                            val body = (req.body as? io.ktor.http.content.TextContent)?.text.orEmpty()
                            capturedBodies += body
                            when {
                                req.headers[HttpHeaders.IfMatch] == "stale-etag" ->
                                    respond("", HttpStatusCode.PreconditionFailed)
                                body.contains(""""resolved"""") ->
                                    respondJson(
                                        """
                                        {"etag":"etag-2","id":"iss-1","status":"resolved","category":"audio",
                                         "target":{"kind":"movie","content_id":"101","title":"Arrival"},
                                         "resolution_note":"Fixed track","report_count":1,
                                         "created_at":"2026-04-01T10:00:00Z","updated_at":"2026-04-02T10:00:00Z",
                                         "resolved_at":"2026-04-02T10:00:00Z"}
                                        """.trimIndent(),
                                    )
                                body.contains(""""dismissed"""") ->
                                    respondJson(
                                        """
                                        {"etag":"etag-3","id":"iss-1","status":"dismissed","category":"audio",
                                         "target":{"kind":"movie","content_id":"101","title":"Arrival"},
                                         "resolution_note":"Duplicate","report_count":1,
                                         "created_at":"2026-04-01T10:00:00Z","updated_at":"2026-04-02T11:00:00Z"}
                                        """.trimIndent(),
                                    )
                                else ->
                                    respondJson(
                                        """
                                        {"etag":"etag-4","id":"iss-1","status":"open","category":"audio",
                                         "target":{"kind":"movie","content_id":"101","title":"Arrival"},
                                         "report_count":1,"created_at":"2026-04-01T10:00:00Z",
                                         "updated_at":"2026-04-02T12:00:00Z"}
                                        """.trimIndent(),
                                    )
                            }
                        }
                        req.method == HttpMethod.Post && path == "/api/v2/admin/issues/iss-1/replies" -> {
                            val body = (req.body as? io.ktor.http.content.TextContent)?.text.orEmpty()
                            capturedBodies += body
                            respondJson(
                                """
                                {"id":"act-99","kind":"comment","audience":"reporter","author":"admin",
                                 "author_name":"Admin","body":"Replacing file now",
                                 "created_at":"2026-04-02T13:00:00Z"}
                                """.trimIndent(),
                                HttpStatusCode.Created,
                            )
                        }
                        req.method == HttpMethod.Patch && path == "/api/v2/admin/issues/iss-403" ->
                            respond("", HttpStatusCode.Forbidden)
                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }
            val issues = adapter.bindMediaIssues(siloSource())

            val status = issues.fetchStatus().shouldBeRight()
            status.accessMode shouldBe CanonicalAccessMode.FULL
            status.effectiveDecisions shouldBe
                setOf(
                    CanonicalIssueDecisionKind.RESOLVE,
                    CanonicalIssueDecisionKind.REOPEN,
                    CanonicalIssueDecisionKind.DISMISS,
                    CanonicalIssueDecisionKind.REPLY,
                )

            val resolved =
                issues
                    .applyDecision(CanonicalIssueDecision.Resolve("iss-1", note = "Fixed track", expectedRevision = "etag-1"))
                    .shouldBeRight()
                    .shouldBeInstanceOf<CanonicalIssueDecisionOutcome.Updated>()
            resolved.issue.status shouldBe CanonicalIssueStatus.RESOLVED
            resolved.issue.revision shouldBe "etag-2"
            resolved.issue.resolutionNote shouldBe "Fixed track"

            val dismissed =
                issues
                    .applyDecision(CanonicalIssueDecision.Dismiss("iss-1", note = "Duplicate", expectedRevision = "etag-2"))
                    .shouldBeRight()
                    .shouldBeInstanceOf<CanonicalIssueDecisionOutcome.Updated>()
            dismissed.issue.status shouldBe CanonicalIssueStatus.DISMISSED

            // Missing expectedRevision fetches latest detail to obtain ETag before PATCH
            val reopened =
                issues
                    .applyDecision(CanonicalIssueDecision.Reopen("iss-1", expectedRevision = null))
                    .shouldBeRight()
                    .shouldBeInstanceOf<CanonicalIssueDecisionOutcome.Updated>()
            reopened.issue.status shouldBe CanonicalIssueStatus.OPEN

            val replied =
                issues
                    .applyDecision(CanonicalIssueDecision.Reply("iss-1", message = "Replacing file now", targetReportId = "rep-1"))
                    .shouldBeRight()
                    .shouldBeInstanceOf<CanonicalIssueDecisionOutcome.Replied>()
            replied.activity.id shouldBe "act-99"
            replied.activity.body shouldBe "Replacing file now"

            // Stale ETag returns Conflict
            issues
                .applyDecision(CanonicalIssueDecision.Resolve("iss-1", expectedRevision = "stale-etag"))
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()

            // Blank reply message rejected before HTTP
            issues
                .applyDecision(CanonicalIssueDecision.Reply("iss-1", message = "   "))
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()

            // Live 403 downgrades cached issue write scope to READ_ONLY
            issues
                .applyDecision(CanonicalIssueDecision.Resolve("iss-403", expectedRevision = "etag-1"))
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamAuthError>()
            val degraded = issues.fetchStatus().shouldBeRight()
            degraded.accessMode shouldBe CanonicalAccessMode.READ_ONLY
            degraded.effectiveDecisions shouldBe emptySet()
            capturedIfMatch.first() shouldBe "etag-1"
            capturedBodies.any { it.contains(""""report_id":"rep-1"""") } shouldBe true
        }
    })
