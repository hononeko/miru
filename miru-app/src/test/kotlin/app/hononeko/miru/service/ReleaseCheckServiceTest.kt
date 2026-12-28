package app.hononeko.miru.service

import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.exposed.ExposedReleaseCheckStateRepository
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.io.IOException
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.minutes
import app.hononeko.miru.service.http.DEFAULT_MAX_RELEASE_RESPONSE_BYTES
import app.hononeko.miru.service.http.ReleaseCheckService
import app.hononeko.miru.service.http.createReleaseCheckHttpClient

class ReleaseCheckServiceTest :
    FunSpec({
        val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())

        test("SemVer parses valid versions, strips prefix/build metadata, and rejects invalid versions") {
            SemVer.parse("1.6.0") shouldBe SemVer(1, 6, 0, null)
            SemVer.parse(" v1.7.2 ") shouldBe SemVer(1, 7, 2, null)
            SemVer.parse("V2.0.0+build.456") shouldBe SemVer(2, 0, 0, null)
            SemVer.parse("v1.8.0-rc.1+sha.abc") shouldBe SemVer(1, 8, 0, listOf("rc", "1"))

            SemVer.parse("dev").shouldBeNull()
            SemVer.parse("edge").shouldBeNull()
            SemVer.parse("").shouldBeNull()
            SemVer.parse("1.2").shouldBeNull()
            SemVer.parse("1.2.3.4").shouldBeNull()
            SemVer.parse("v1.2.x").shouldBeNull()
            SemVer.parse("1.2.3-").shouldBeNull()
            SemVer.parse("1.2.3-rc..1").shouldBeNull()
            SemVer.parse("+1.2.3").shouldBeNull()
        }

        test("SemVer comparison orders core versions, stable vs prerelease, and numeric vs alphanumeric prerelease parts") {
            val v160 = SemVer.parse("1.6.0")!!
            val v170 = SemVer.parse("1.7.0")!!
            val v170Rc1 = SemVer.parse("1.7.0-rc.1")!!
            val v170Rc2 = SemVer.parse("1.7.0-rc.2")!!
            val v170Rc10 = SemVer.parse("1.7.0-rc.10")!!
            val v170RcAlpha = SemVer.parse("1.7.0-rc.alpha")!!
            val v170RcOnly = SemVer.parse("1.7.0-rc")!!

            v170 shouldBeGreaterThan v160
            v160 shouldBeLessThan v170
            v170 shouldBeGreaterThan v170Rc10
            v170Rc10 shouldBeGreaterThan v170Rc2
            v170Rc2 shouldBeGreaterThan v170Rc1
            v170RcAlpha shouldBeGreaterThan v170Rc10
            v170Rc1 shouldBeGreaterThan v170RcOnly
            SemVer.parse("v1.7.0+build.1")!!.compareTo(v170) shouldBe 0
        }

        test("returns updateAvailable=false immediately without network calls when disabled") {
            val calls = AtomicInteger(0)
            val client =
                createReleaseCheckHttpClient(
                    engine =
                        MockEngine {
                            calls.incrementAndGet()
                            respond("{}", HttpStatusCode.OK, jsonHeaders)
                        },
                )
            try {
                val service =
                    ReleaseCheckService(
                        currentVersion = "1.6.0",
                        enabled = false,
                        httpClientProvider = { client },
                    )
                service.isEnabled shouldBe false
                val result = service.getUpdateStatus().shouldBeRight()
                result.currentVersion shouldBe "1.6.0"
                result.updateAvailable shouldBe false
                result.latestRelease.shouldBeNull()
                result.checkedAtMs.shouldBeNull()

                service.refreshUpdateStatus(force = true).shouldBeRight() shouldBe "Release update checks are disabled"
                calls.get() shouldBe 0
            } finally {
                client.close()
            }
        }

        test("getUpdateStatus never calls GitHub; refreshUpdateStatus enforces cron cooldown and manual force bypasses it") {
            val calls = AtomicInteger(0)
            val nowMs = AtomicLong(1_700_000_000_000L)
            var capturedAccept: String? = null
            var capturedApiVersion: String? = null
            var capturedUserAgent: String? = null

            val client =
                createReleaseCheckHttpClient(
                    engine =
                        MockEngine { request ->
                            val callNum = calls.incrementAndGet()
                            capturedAccept = request.headers[HttpHeaders.Accept]
                            capturedApiVersion = request.headers["X-GitHub-Api-Version"]
                            capturedUserAgent = request.headers[HttpHeaders.UserAgent]
                            val tag = if (callNum == 1) "v1.7.0" else "v1.8.0"
                            respond(
                                content =
                                    """
                                    {
                                      "tag_name": "$tag",
                                      "name": "Miru $tag",
                                      "body": "## Highlights\n- Faster playback timeline",
                                      "html_url": "https://github.com/hononeko/miru/releases/tag/$tag",
                                      "published_at": "2026-11-30T12:00:00Z",
                                      "draft": false,
                                      "prerelease": false
                                    }
                                    """.trimIndent(),
                                status = HttpStatusCode.OK,
                                headers = jsonHeaders,
                            )
                        },
                )
            try {
                val service =
                    ReleaseCheckService(
                        currentVersion = "1.6.0",
                        enabled = true,
                        httpClientProvider = { client },
                        cronCooldown = 5.minutes,
                        clockMs = { nowMs.get() },
                    )

                // Before any scheduled check, getUpdateStatus is non-blocking and returns updateAvailable=false
                val cold = service.getUpdateStatus().shouldBeRight()
                cold.currentVersion shouldBe "1.6.0"
                cold.updateAvailable shouldBe false
                cold.latestRelease.shouldBeNull()
                cold.checkedAtMs.shouldBeNull()
                calls.get() shouldBe 0

                // Scheduled check fetches GitHub and updates state
                service.refreshUpdateStatus(force = false).shouldBeRight() shouldBe "Update available: 1.7.0"
                calls.get() shouldBe 1
                capturedAccept shouldBe "application/vnd.github+json"
                capturedApiVersion shouldBe "2022-11-28"
                capturedUserAgent shouldBe "Miru/1.6.0"

                val first = service.getUpdateStatus().shouldBeRight()
                first.currentVersion shouldBe "1.6.0"
                first.updateAvailable shouldBe true
                first.checkedAtMs shouldBe 1_700_000_000_000L
                val release = first.latestRelease.shouldNotBeNull()
                release.version shouldBe "1.7.0"
                release.tagName shouldBe "v1.7.0"
                release.name shouldBe "Miru v1.7.0"
                release.body shouldBe "## Highlights\n- Faster playback timeline"
                release.htmlUrl shouldBe "https://github.com/hononeko/miru/releases/tag/v1.7.0"
                release.publishedAtMs shouldBe 1_796_040_000_000L

                // Aggressive cron within cooldown -> skipped without hitting GitHub
                nowMs.addAndGet(2.minutes.inWholeMilliseconds)
                val skippedSummary = service.refreshUpdateStatus(force = false).shouldBeRight()
                skippedSummary shouldBe "Skipped (checked recently; Update available: 1.7.0)"
                calls.get() shouldBe 1

                // Manual Run Now (force=true) -> bypasses cooldown and refetches immediately
                val forcedSummary = service.refreshUpdateStatus(force = true).shouldBeRight()
                forcedSummary shouldBe "Update available: 1.8.0"
                calls.get() shouldBe 2

                val refreshed = service.getUpdateStatus().shouldBeRight()
                refreshed.latestRelease.shouldNotBeNull().version shouldBe "1.8.0"
                refreshed.checkedAtMs shouldBe 1_700_000_120_000L
            } finally {
                client.close()
            }
        }

        test("detects prerelease-to-stable transitions and reports up to date for equal, newer, dev, or edge versions") {
            val payload =
                """
                {
                  "tag_name": "v1.8.0",
                  "name": "Miru v1.8.0",
                  "body": "Stable release",
                  "html_url": "https://github.com/hononeko/miru/releases/tag/v1.8.0",
                  "draft": false,
                  "prerelease": false
                }
                """.trimIndent()

            // Prerelease -> stable transition
            val rcClient = createReleaseCheckHttpClient(MockEngine { respond(payload, HttpStatusCode.OK, jsonHeaders) })
            try {
                val rcService = ReleaseCheckService(currentVersion = "1.8.0-rc.2", enabled = true, httpClientProvider = { rcClient })
                rcService.refreshUpdateStatus(force = true).shouldBeRight() shouldBe "Update available: 1.8.0"
                val rcStatus = rcService.getUpdateStatus().shouldBeRight()
                rcStatus.updateAvailable shouldBe true
                rcStatus.latestRelease.shouldNotBeNull().version shouldBe "1.8.0"
            } finally {
                rcClient.close()
            }

            // Equal, newer, dev, edge -> up to date
            val expectations =
                listOf(
                    "1.8.0" to "Up to date (1.8.0)",
                    "1.9.0" to "Up to date (1.9.0)",
                    "dev" to "Up to date (dev; latest 1.8.0)",
                    "edge" to "Up to date (edge; latest 1.8.0)",
                )
            for ((version, expectedSummary) in expectations) {
                val client = createReleaseCheckHttpClient(MockEngine { respond(payload, HttpStatusCode.OK, jsonHeaders) })
                try {
                    val service = ReleaseCheckService(currentVersion = version, enabled = true, httpClientProvider = { client })
                    service.refreshUpdateStatus(force = true).shouldBeRight() shouldBe expectedSummary
                    val result = service.getUpdateStatus().shouldBeRight()
                    result.currentVersion shouldBe version
                    result.updateAvailable shouldBe false
                    result.latestRelease.shouldBeNull()
                } finally {
                    client.close()
                }
            }
        }

        test("persists leader check result so HA follower pods serve identical status without calling GitHub") {
            val dir = Files.createTempDirectory("miru-release-ha-test-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            val leaderCalls = AtomicInteger(0)
            val followerCalls = AtomicInteger(0)
            val leaderClient =
                createReleaseCheckHttpClient(
                    engine =
                        MockEngine {
                            leaderCalls.incrementAndGet()
                            respond(
                                content =
                                    """
                                    {
                                      "tag_name": "v1.9.0",
                                      "name": "Miru v1.9.0",
                                      "body": "HA persisted release",
                                      "html_url": "https://github.com/hononeko/miru/releases/tag/v1.9.0",
                                      "published_at": "2026-12-01T10:00:00Z",
                                      "draft": false,
                                      "prerelease": false
                                    }
                                    """.trimIndent(),
                                status = HttpStatusCode.OK,
                                headers = jsonHeaders,
                            )
                        },
                )
            val followerClient =
                createReleaseCheckHttpClient(
                    engine =
                        MockEngine {
                            followerCalls.incrementAndGet()
                            respond("{}", HttpStatusCode.InternalServerError)
                        },
                )
            try {
                val repo = ExposedReleaseCheckStateRepository(handle)
                val leader =
                    ReleaseCheckService(
                        currentVersion = "1.8.0",
                        enabled = true,
                        httpClientProvider = { leaderClient },
                        stateRepository = repo,
                        clockMs = { 1_700_000_500_000L },
                    )
                val follower =
                    ReleaseCheckService(
                        currentVersion = "1.8.0",
                        enabled = true,
                        httpClientProvider = { followerClient },
                        stateRepository = repo,
                    )
                val upgradedPod =
                    ReleaseCheckService(
                        currentVersion = "1.9.0",
                        enabled = true,
                        httpClientProvider = { followerClient },
                        stateRepository = repo,
                    )

                leader.refreshUpdateStatus(force = true).shouldBeRight() shouldBe "Update available: 1.9.0"
                leaderCalls.get() shouldBe 1

                val leaderStatus = leader.getUpdateStatus().shouldBeRight()
                val followerStatus = follower.getUpdateStatus().shouldBeRight()
                followerStatus shouldBe leaderStatus
                followerStatus.updateAvailable shouldBe true
                followerStatus.latestRelease.shouldNotBeNull().version shouldBe "1.9.0"
                followerCalls.get() shouldBe 0

                // Upgraded pod sharing the same DB immediately reports up to date
                val upgradedStatus = upgradedPod.getUpdateStatus().shouldBeRight()
                upgradedStatus.updateAvailable shouldBe false
                upgradedStatus.latestRelease.shouldBeNull()
                upgradedStatus.checkedAtMs shouldBe 1_700_000_500_000L
                followerCalls.get() shouldBe 0
            } finally {
                leaderClient.close()
                followerClient.close()
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("fails open on HTTP error, network error, invalid JSON, draft, prerelease, or bad tag while preserving last good state") {
            val scenarios: List<Pair<String, suspend () -> Pair<HttpStatusCode, String>>> =
                listOf(
                    "HTTP 403" to { HttpStatusCode.Forbidden to "Rate limited" },
                    "invalid JSON" to { HttpStatusCode.OK to "not-json" },
                    "draft" to { HttpStatusCode.OK to """{"tag_name":"v1.9.0","draft":true,"prerelease":false}""" },
                    "prerelease" to { HttpStatusCode.OK to """{"tag_name":"v1.9.0","draft":false,"prerelease":true}""" },
                    "bad tag" to { HttpStatusCode.OK to """{"tag_name":"nightly","draft":false,"prerelease":false}""" },
                )

            scenarios.forEach { (_, responseProvider) ->
                val calls = AtomicInteger(0)
                val nowMs = AtomicLong(1_700_000_000_000L)
                val client =
                    createReleaseCheckHttpClient(
                        engine =
                            MockEngine {
                                val n = calls.incrementAndGet()
                                if (n == 1) {
                                    respond(
                                        """
                                        {
                                          "tag_name": "v2.0.0",
                                          "name": "v2.0.0",
                                          "body": "Ready",
                                          "html_url": "https://github.com/hononeko/miru/releases/tag/v2.0.0"
                                        }
                                        """.trimIndent(),
                                        HttpStatusCode.OK,
                                        jsonHeaders,
                                    )
                                } else {
                                    val (status, body) = responseProvider()
                                    respond(body, status, jsonHeaders)
                                }
                            },
                    )
                try {
                    val service =
                        ReleaseCheckService(
                            currentVersion = "1.6.0",
                            enabled = true,
                            httpClientProvider = { client },
                            clockMs = { nowMs.get() },
                        )
                    service.refreshUpdateStatus(force = true).shouldBeRight() shouldBe "Update available: 2.0.0"

                    // Transient failure returns UpstreamUnavailable for job history, but preserves last good status
                    nowMs.addAndGet(10.minutes.inWholeMilliseconds)
                    val err = service.refreshUpdateStatus(force = true).shouldBeLeft()
                    err.shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                    err.provider shouldBe "github"

                    val statusAfterFailure = service.getUpdateStatus().shouldBeRight()
                    statusAfterFailure.updateAvailable shouldBe true
                    statusAfterFailure.latestRelease.shouldNotBeNull().version shouldBe "2.0.0"
                } finally {
                    client.close()
                }
            }

            // Network exception on cold start fails open cleanly
            val netClient =
                createReleaseCheckHttpClient(
                    MockEngine { throw IOException("Network unreachable") },
                )
            try {
                val service = ReleaseCheckService(currentVersion = "1.6.0", enabled = true, httpClientProvider = { netClient })
                val err = service.refreshUpdateStatus(force = true).shouldBeLeft()
                err.shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                err.message shouldContain "Network unreachable"

                val res = service.getUpdateStatus().shouldBeRight()
                res.updateAvailable shouldBe false
                res.latestRelease.shouldBeNull()
            } finally {
                netClient.close()
            }
        }

        test("sanitizes html_url, truncates long release bodies, and handles invalid published_at") {
            val longBody = "a".repeat(ReleaseCheckService.MAX_RELEASE_NOTES_CHARS + 500)
            val client =
                createReleaseCheckHttpClient(
                    MockEngine {
                        respond(
                            content =
                                """
                                {
                                  "tag_name": "v1.7.0",
                                  "name": "   ",
                                  "body": "$longBody",
                                  "html_url": "https://evil.example.com/phish",
                                  "published_at": "not-an-instant",
                                  "draft": false,
                                  "prerelease": false
                                }
                                """.trimIndent(),
                            status = HttpStatusCode.OK,
                            headers = jsonHeaders,
                        )
                    },
                )
            try {
                val service = ReleaseCheckService(currentVersion = "1.6.0", enabled = true, httpClientProvider = { client })
                service.refreshUpdateStatus(force = true).shouldBeRight() shouldBe "Update available: 1.7.0"
                val res = service.getUpdateStatus().shouldBeRight()
                val rel = res.latestRelease.shouldNotBeNull()
                rel.name shouldBe "v1.7.0"
                rel.htmlUrl shouldBe ReleaseCheckService.DEFAULT_RELEASES_HTML_URL
                rel.body.length shouldBe ReleaseCheckService.MAX_RELEASE_NOTES_CHARS
                rel.publishedAtMs.shouldBeNull()
            } finally {
                client.close()
            }
        }

        test("createReleaseCheckHttpClient constructs a working OkHttp-backed client") {
            val defaultClient = createReleaseCheckHttpClient()
            defaultClient.close()
        }

        test("rejects oversized release responses by Content-Length or streamed size and disables redirects") {
            val oversizedJson = """{"tag_name":"v1.9.0","body":"${"x".repeat(DEFAULT_MAX_RELEASE_RESPONSE_BYTES + 128)}"}"""
            val calls = AtomicInteger(0)
            val client =
                createReleaseCheckHttpClient(
                    MockEngine { request ->
                        when (calls.incrementAndGet()) {
                            1 ->
                                respond(
                                    content = "{}",
                                    status = HttpStatusCode.OK,
                                    headers =
                                        headersOf(
                                            HttpHeaders.ContentType to listOf(ContentType.Application.Json.toString()),
                                            HttpHeaders.ContentLength to listOf((DEFAULT_MAX_RELEASE_RESPONSE_BYTES + 1).toString()),
                                        ),
                                )

                            2 ->
                                respond(
                                    content = oversizedJson,
                                    status = HttpStatusCode.OK,
                                    headers = jsonHeaders,
                                )

                            3 ->
                                respond(
                                    content = "",
                                    status = HttpStatusCode.Found,
                                    headers = headersOf(HttpHeaders.Location, "https://evil.example.com/release.json"),
                                )

                            else -> error("Unexpected request ${request.url}")
                        }
                    },
                )
            try {
                val service = ReleaseCheckService(currentVersion = "1.6.0", enabled = true, httpClientProvider = { client })

                val headerOversized = service.refreshUpdateStatus(force = true).shouldBeLeft()
                headerOversized.shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                headerOversized.message shouldContain "exceeds maximum size"

                val bodyOversized = service.refreshUpdateStatus(force = true).shouldBeLeft()
                bodyOversized.shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                bodyOversized.message shouldContain "exceeds maximum size"

                val redirectBlocked = service.refreshUpdateStatus(force = true).shouldBeLeft()
                redirectBlocked.shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                redirectBlocked.message shouldContain "HTTP 302"

                calls.get() shouldBe 3
            } finally {
                client.close()
            }
        }
    })
