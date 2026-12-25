package app.hononeko.miru.adapter.plex

import app.hononeko.miru.adapter.HistoryExportMode
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.config.PlexConfig
import app.hononeko.miru.domain.error.MiruError
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.io.IOException

private const val PLEX_HIST_URL = "http://plex.history.local:32400"
private const val PLEX_TV_HIST_URL = "http://plextv.history.local"
private const val PLEX_HIST_TOKEN = "plex-secret-history-token-987"

private fun plexJsonHeaders() = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())

class PlexPlaybackHistoryExportTest :
    FunSpec({
        test("paginates /status/sessions/history/all, caches /devices, reconciles owner 1, and filters excluded/unsupported items") {
            val recorded = mutableListOf<HttpRequestData>()
            var deviceFetches = 0
            val engine =
                MockEngine { req ->
                    recorded += req
                    when (req.url.encodedPath) {
                        "/status/sessions/history/all" -> {
                            when (req.url.parameters["X-Plex-Container-Start"]) {
                                "0" ->
                                    respond(
                                        content =
                                            """{"MediaContainer":{"size":4,"totalSize":6,"offset":0,"Metadata":[""" +
                                                """{"historyKey":"/status/sessions/history/101","ratingKey":"501","type":"movie",""" +
                                                """"title":"Inception","originallyAvailableAt":"2010-07-16","librarySectionID":"1",""" +
                                                """"accountID":1,"deviceID":11,"viewedAt":1750003600,"duration":8880000,""" +
                                                """"thumb":"/library/metadata/501/thumb/1"},""" +
                                                """{"historyKey":"/status/sessions/history/102","ratingKey":"601","type":"episode",""" +
                                                """"title":"Kassa","parentTitle":"Season 1","grandparentTitle":"Andor",""" +
                                                """"parentIndex":1,"index":1,"librarySectionID":"2","accountID":4200,""" +
                                                """"deviceID":12,"viewedAt":1750002000,""" +
                                                """"grandparentThumb":"/library/metadata/600/thumb"},""" +
                                                """{"historyKey":"/status/sessions/history/103","ratingKey":"701",""" +
                                                """"type":"movie","title":"Excluded Home Movie","librarySectionID":"9",""" +
                                                """"accountID":1,"viewedAt":1750001500},""" +
                                                """{"historyKey":"/status/sessions/history/104","ratingKey":"801",""" +
                                                """"type":"clip","title":"Trailer Clip","librarySectionID":"1",""" +
                                                """"accountID":1,"viewedAt":1750001000}""" +
                                                """]}}""",
                                        headers = plexJsonHeaders(),
                                    )

                                "4" ->
                                    respond(
                                        content =
                                            """{"MediaContainer":{"size":2,"totalSize":6,"offset":4,"Metadata":[""" +
                                                """{"historyKey":"/status/sessions/history/105",""" +
                                                """"key":"/library/metadata/901","type":"track",""" +
                                                """"title":"Time","parentTitle":"Inception OST","grandparentTitle":"Hans Zimmer",""" +
                                                """"librarySectionID":"3","accountID":4200,"deviceID":11,"viewedAt":1750000500},""" +
                                                """{"historyKey":"/status/sessions/history/106","type":"movie",""" +
                                                """"title":"Purged Movie","librarySectionID":"1","accountID":4200}""" +
                                                """]}}""",
                                        headers = plexJsonHeaders(),
                                    )

                                else -> respond("", status = HttpStatusCode.NotFound)
                            }
                        }

                        "/devices" -> {
                            deviceFetches++
                            respond(
                                content =
                                    """{"MediaContainer":{"size":2,"Device":[""" +
                                        """{"id":11,"name":"Living Room Apple TV","product":"Plex for Apple TV",""" +
                                        """"platform":"tvOS","clientIdentifier":"atv-id-1"},""" +
                                        """{"id":12,"name":"Chrome","platform":"Web","clientIdentifier":"web-id-2"}""" +
                                        """]}}""",
                                headers = plexJsonHeaders(),
                            )
                        }

                        "/accounts" ->
                            respond(
                                content = """{"MediaContainer":{"Account":[{"id":1,"name":"owner-local"}]}}""",
                                headers = plexJsonHeaders(),
                            )

                        "/api/v2/user" ->
                            respond(
                                content = """{"id":99001,"username":"alice","title":"Alice"}""",
                                headers = plexJsonHeaders(),
                            )

                        else -> respond("", status = HttpStatusCode.NotFound)
                    }
                }

            val adapter =
                PlexMediaServerAdapter(
                    config = PlexConfig(baseUrl = PLEX_HIST_URL, token = PLEX_HIST_TOKEN, clientIdentifier = "miru-test"),
                    httpClient =
                        createPlexHttpClient(
                            engine = engine,
                            allowedOrigins = plexAllowedRestOrigins(PLEX_HIST_URL, PLEX_TV_HIST_URL),
                        ),
                    plexTvBaseUrl = PLEX_TV_HIST_URL,
                )
            adapter.capabilities.historyExportMode shouldBe HistoryExportMode.PER_PLAY_LOG

            val page1 =
                adapter
                    .fetchPlaybackHistory(cursor = null, pageSize = 4, excludedSectionKeys = setOf("9"))
                    .shouldBeRight()
            page1.totalEstimated shouldBe 6
            page1.nextCursor shouldBe "4"
            page1.skippedExcludedLibrary shouldBe 1
            page1.skippedUnsupportedMedia shouldBe 1
            page1.items shouldHaveSize 2

            val movie = page1.items[0]
            movie.sourcePlayId shouldBe "101"
            movie.userExternalId shouldBe "99001"
            movie.userName shouldBe "alice"
            movie.media.mediaType shouldBe MediaType.MOVIE
            movie.media.ratingKey shouldBe "501"
            movie.media.year shouldBe 2010
            movie.media.librarySectionId shouldBe "1"
            movie.stoppedAtMs shouldBe 1_750_003_600_000L
            movie.startedAtMs shouldBe (1_750_003_600_000L - 8_880_000L)
            movie.watchedDurationSec shouldBe 8_880
            movie.reportedWatched shouldBe true
            movie.player.shouldNotBeNull().name shouldBe "Living Room Apple TV"
            movie.player!!.platform shouldBe "tvOS"
            movie.player!!.machineIdentifier shouldBe "atv-id-1"
            movie.player!!.location.shouldBeNull()

            val episode = page1.items[1]
            episode.sourcePlayId shouldBe "102"
            episode.userExternalId shouldBe "4200"
            episode.media.mediaType shouldBe MediaType.EPISODE
            episode.media.grandparentTitle shouldBe "Andor"
            episode.media.parentIndex shouldBe 1
            episode.media.index shouldBe 1
            // No duration in Plex row -> point-in-time fallback until bulk cache hydration
            episode.startedAtMs shouldBe 1_750_002_000_000L
            episode.stoppedAtMs shouldBe 1_750_002_000_000L
            episode.watchedDurationSec.shouldBeNull()
            episode.player.shouldNotBeNull().name shouldBe "Chrome"

            val page2 =
                adapter
                    .fetchPlaybackHistory(cursor = page1.nextCursor, pageSize = 4, excludedSectionKeys = setOf("9"))
                    .shouldBeRight()
            page2.nextCursor.shouldBeNull()
            page2.items shouldHaveSize 2
            val track = page2.items[0]
            track.media.ratingKey shouldBe "901"
            track.media.mediaType shouldBe MediaType.TRACK
            track.media.grandparentTitle shouldBe "Hans Zimmer"

            val purged = page2.items[1]
            purged.media.ratingKey shouldBe "plex-deleted:106"
            purged.missingTimestamp shouldBe true
            purged.startedAtMs.shouldBeNull()
            purged.stoppedAtMs.shouldBeNull()

            // /devices must be fetched only once across pages
            deviceFetches shouldBe 1
            recorded.first { it.url.encodedPath == "/status/sessions/history/all" }.url.parameters["sort"] shouldBe "viewedAt:desc"
        }

        test("pushes viewedAt>= filter for sinceMs, early-stops on older rows, and degrades gracefully when /devices fails") {
            var capturedRawUrl = ""
            val engine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/status/sessions/history/all" -> {
                            capturedRawUrl = req.url.toString()
                            respond(
                                content =
                                    """{"MediaContainer":{"size":3,"totalSize":50,"offset":0,"Metadata":[""" +
                                        """{"historyKey":"/status/sessions/history/201","ratingKey":"11",""" +
                                        """"type":"movie","title":"Recent Film","librarySectionID":"1",""" +
                                        """"accountID":1,"deviceID":9,"viewedAt":1750005000},""" +
                                        """{"historyKey":"/status/sessions/history/201b","ratingKey":"11b",""" +
                                        """"type":"movie","title":"Exact Boundary Film","librarySectionID":"1",""" +
                                        """"accountID":1,"deviceID":9,"viewedAt":1750000000},""" +
                                        """{"historyKey":"/status/sessions/history/202","ratingKey":"12",""" +
                                        """"type":"movie","title":"Older Film","librarySectionID":"1",""" +
                                        """"accountID":1,"deviceID":9,"viewedAt":1749990000}""" +
                                        """]}}""",
                                headers = plexJsonHeaders(),
                            )
                        }

                        "/devices" -> respond("", status = HttpStatusCode.InternalServerError)
                        "/accounts" ->
                            respond(
                                """{"MediaContainer":{"Account":[{"id":1,"name":"local-owner"}]}}""",
                                headers = plexJsonHeaders(),
                            )
                        else -> respond("", status = HttpStatusCode.NotFound)
                    }
                }

            val adapter =
                PlexMediaServerAdapter(
                    config = PlexConfig(baseUrl = PLEX_HIST_URL, token = PLEX_HIST_TOKEN),
                    httpClient = createPlexHttpClient(engine = engine),
                    plexTvBaseUrl = null,
                )

            val page =
                adapter
                    .fetchPlaybackHistory(cursor = null, pageSize = 20, sinceMs = 1_750_000_000_000L)
                    .shouldBeRight()
            capturedRawUrl shouldContain "viewedAt>=1750000000"
            page.items shouldHaveSize 2
            page.items[0].media.title shouldBe "Recent Film"
            page.items[0].userExternalId shouldBe "1"
            page.items[0].player.shouldBeNull()
            page.items[1].media.title shouldBe "Exact Boundary Film"
            // Stopped early because an entry older than sinceMs was reached
            page.nextCursor.shouldBeNull()
        }

        test("fails closed when plex.tv is configured and unreachable during owner account 1 reconciliation") {
            val engine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/status/sessions/history/all" ->
                            respond(
                                content =
                                    """{"MediaContainer":{"size":1,"totalSize":1,"offset":0,"Metadata":[""" +
                                        """{"historyKey":"/status/sessions/history/301","ratingKey":"55",""" +
                                        """"type":"movie","title":"Owner Movie","librarySectionID":"1",""" +
                                        """"accountID":1,"viewedAt":1750005000}""" +
                                        """]}}""",
                                headers = plexJsonHeaders(),
                            )

                        "/api/v2/user" -> respond("", status = HttpStatusCode.ServiceUnavailable)
                        "/accounts" ->
                            respond(
                                """{"MediaContainer":{"Account":[{"id":1,"name":"local-owner"}]}}""",
                                headers = plexJsonHeaders(),
                            )

                        else -> respond("", status = HttpStatusCode.NotFound)
                    }
                }

            val adapter =
                PlexMediaServerAdapter(
                    config = PlexConfig(baseUrl = PLEX_HIST_URL, token = PLEX_HIST_TOKEN),
                    httpClient =
                        createPlexHttpClient(
                            engine = engine,
                            allowedOrigins = plexAllowedRestOrigins(PLEX_HIST_URL, PLEX_TV_HIST_URL),
                        ),
                    plexTvBaseUrl = PLEX_TV_HIST_URL,
                )

            val err = adapter.fetchPlaybackHistory().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            err.message shouldContain "plex.tv"
            err.message shouldContain "'1'"
        }

        test("validates cursor/pageSize and redacts token on IO errors") {
            val engine = MockEngine { throw IOException("Network failure with token $PLEX_HIST_TOKEN") }
            val adapter =
                PlexMediaServerAdapter(
                    config = PlexConfig(baseUrl = PLEX_HIST_URL, token = PLEX_HIST_TOKEN),
                    httpClient = createPlexHttpClient(engine = engine),
                )

            adapter.fetchPlaybackHistory(pageSize = 0).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            adapter.fetchPlaybackHistory(cursor = "-5").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            adapter.fetchPlaybackHistory(cursor = "abc").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()

            val ioErr = adapter.fetchPlaybackHistory().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            ioErr.message shouldNotContain PLEX_HIST_TOKEN
        }
    })
