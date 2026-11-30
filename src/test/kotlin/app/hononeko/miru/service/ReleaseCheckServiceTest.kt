package app.hononeko.miru.service

import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.comparables.shouldBeGreaterThan
import io.kotest.matchers.comparables.shouldBeLessThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes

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
                val result = service.checkForUpdate().shouldBeRight()
                result.currentVersion shouldBe "1.6.0"
                result.updateAvailable shouldBe false
                result.latestRelease.shouldBeNull()
                result.checkedAtMs.shouldBeNull()
                calls.get() shouldBe 0
            } finally {
                client.close()
            }
        }

        test("returns updateAvailable=true with release metadata and caches until TTL expires") {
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
                        successCacheTtl = 6.hours,
                        failureCacheTtl = 15.minutes,
                        clockMs = { nowMs.get() },
                    )

                val first = service.checkForUpdate().shouldBeRight()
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

                capturedAccept shouldBe "application/vnd.github+json"
                capturedApiVersion shouldBe "2022-11-28"
                capturedUserAgent shouldBe "Miru/1.6.0"

                // Within TTL -> cached
                nowMs.addAndGet(5.hours.inWholeMilliseconds)
                val cached = service.checkForUpdate().shouldBeRight()
                cached shouldBe first
                calls.get() shouldBe 1

                // Past TTL -> refetches
                nowMs.addAndGet(2.hours.inWholeMilliseconds)
                val refreshed = service.checkForUpdate().shouldBeRight()
                refreshed.latestRelease.shouldNotBeNull().version shouldBe "1.8.0"
                calls.get() shouldBe 2
            } finally {
                client.close()
            }
        }

        test("returns updateAvailable=false when current version is up to date, newer, dev, or edge") {
            val payload =
                """
                {
                  "tag_name": "v1.6.0",
                  "name": "Miru v1.6.0",
                  "body": "Notes",
                  "html_url": "https://github.com/hononeko/miru/releases/tag/v1.6.0",
                  "draft": false,
                  "prerelease": false
                }
                """.trimIndent()
            for (version in listOf("1.6.0", "1.7.0", "dev", "edge")) {
                val client = createReleaseCheckHttpClient(MockEngine { respond(payload, HttpStatusCode.OK, jsonHeaders) })
                try {
                    val service = ReleaseCheckService(currentVersion = version, enabled = true, httpClientProvider = { client })
                    val result = service.checkForUpdate().shouldBeRight()
                    result.currentVersion shouldBe version
                    result.updateAvailable shouldBe false
                    result.latestRelease.shouldBeNull()
                } finally {
                    client.close()
                }
            }
        }

        test("fails open and caches for failureCacheTtl on HTTP error, network error, invalid JSON, draft, prerelease, or bad tag") {
            val scenarios: List<suspend () -> String?> =
                listOf(
                    { null }, // handled via 403
                    { "not-json" },
                    { """{"tag_name":"v1.9.0","draft":true,"prerelease":false}""" },
                    { """{"tag_name":"v1.9.0","draft":false,"prerelease":true}""" },
                    { """{"tag_name":"nightly","draft":false,"prerelease":false}""" },
                )

            scenarios.forEachIndexed { index, bodyProvider ->
                val calls = AtomicInteger(0)
                val nowMs = AtomicLong(1_700_000_000_000L)
                val client =
                    createReleaseCheckHttpClient(
                        MockEngine {
                            val n = calls.incrementAndGet()
                            if (n == 2) {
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
                            } else if (index == 0) {
                                respond("Rate limited", HttpStatusCode.Forbidden)
                            } else {
                                respond(bodyProvider()!!, HttpStatusCode.OK, jsonHeaders)
                            }
                        },
                    )
                try {
                    val service =
                        ReleaseCheckService(
                            currentVersion = "1.6.0",
                            enabled = true,
                            httpClientProvider = { client },
                            failureCacheTtl = 15.minutes,
                            clockMs = { nowMs.get() },
                        )
                    val failed = service.checkForUpdate().shouldBeRight()
                    failed.updateAvailable shouldBe false
                    failed.latestRelease.shouldBeNull()
                    failed.checkedAtMs shouldBe 1_700_000_000_000L

                    // Cached failure for 15 minutes
                    nowMs.addAndGet(10.minutes.inWholeMilliseconds)
                    service.checkForUpdate().shouldBeRight().updateAvailable shouldBe false
                    calls.get() shouldBe 1

                    // Recovers after failureCacheTtl
                    nowMs.addAndGet(6.minutes.inWholeMilliseconds)
                    val recovered = service.checkForUpdate().shouldBeRight()
                    recovered.updateAvailable shouldBe true
                    recovered.latestRelease.shouldNotBeNull().version shouldBe "2.0.0"
                    calls.get() shouldBe 2
                } finally {
                    client.close()
                }
            }

            // Network exception fallback
            val netClient =
                createReleaseCheckHttpClient(
                    MockEngine { throw IOException("Network unreachable") },
                )
            try {
                val service = ReleaseCheckService(currentVersion = "1.6.0", enabled = true, httpClientProvider = { netClient })
                val res = service.checkForUpdate().shouldBeRight()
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
                val res = service.checkForUpdate().shouldBeRight()
                val rel = res.latestRelease.shouldNotBeNull()
                rel.name shouldBe "v1.7.0"
                rel.htmlUrl shouldBe ReleaseCheckService.DEFAULT_RELEASES_HTML_URL
                rel.body.length shouldBe ReleaseCheckService.MAX_RELEASE_NOTES_CHARS
                rel.publishedAtMs.shouldBeNull()
            } finally {
                client.close()
            }
        }

        test("createReleaseCheckHttpClient constructs a working Java-backed client") {
            val defaultClient = createReleaseCheckHttpClient()
            defaultClient.close()
        }
    })
