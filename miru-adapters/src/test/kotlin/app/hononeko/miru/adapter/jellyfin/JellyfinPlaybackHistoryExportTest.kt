package app.hononeko.miru.adapter.jellyfin

import app.hononeko.miru.adapter.HistoryExportMode
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.domain.error.MiruError
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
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

private const val JF_HIST_URL = "http://jellyfin.history.local:8096"
private const val JF_HIST_KEY = "jf-secret-history-key-654"

private fun jfJsonHeaders() = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())

class JellyfinPlaybackHistoryExportTest :
    FunSpec({
        test("iterates users and non-excluded sections, extracts ProviderIds/RunTimeTicks, and flags null dates") {
            val recorded = mutableListOf<HttpRequestData>()
            val engine =
                MockEngine { req ->
                    recorded += req
                    when (req.url.encodedPath) {
                        "/Users" ->
                            respond(
                                content =
                                    """[""" +
                                        """{"Id":"u-1","Name":"alice","Policy":{"IsAdministrator":true}},""" +
                                        """{"Id":"u-2","Name":"bob","Policy":{"IsAdministrator":false}},""" +
                                        """{"Id":"u-disabled","Name":"disabled","Policy":{"IsDisabled":true}}""" +
                                        """]""",
                                headers = jfJsonHeaders(),
                            )

                        "/Library/VirtualFolders" ->
                            respond(
                                content =
                                    """[""" +
                                        """{"ItemId":"sec-movies","Name":"Movies","CollectionType":"movies"},""" +
                                        """{"ItemId":"sec-shows","Name":"TV Shows","CollectionType":"tvshows"},""" +
                                        """{"ItemId":"sec-excluded","Name":"Home Videos","CollectionType":"movies"},""" +
                                        """{"ItemId":"sec-photos","Name":"Photos","CollectionType":"photos"}""" +
                                        """]""",
                                headers = jfJsonHeaders(),
                            )

                        "/Users/u-1/Items" ->
                            when (req.url.parameters["ParentId"]) {
                                "sec-movies" ->
                                    respond(
                                        content =
                                            """{"TotalRecordCount":2,"StartIndex":0,"Items":[""" +
                                                """{"Id":"mov-1","Name":"Arrival","Type":"Movie","ProductionYear":2016,""" +
                                                """"RunTimeTicks":69600000000,"DateCreated":"2020-01-01T00:00:00Z",""" +
                                                """"ProviderIds":{"Tmdb":"329865","Imdb":"tt2543164"},""" +
                                                """"UserData":{"Played":true,"PlayCount":2,""" +
                                                """"LastPlayedDate":"2025-05-01T18:30:00.1234567Z"}},""" +
                                                """{"Id":"mov-nodate","Name":"Manual Mark Watched","Type":"Movie",""" +
                                                """"ProductionYear":2018,"DateCreated":"2020-01-01T00:00:00Z",""" +
                                                """"UserData":{"Played":true,"PlayCount":1,"LastPlayedDate":null}}""" +
                                                """]}""",
                                        headers = jfJsonHeaders(),
                                    )

                                "sec-shows" ->
                                    respond(
                                        content = """{"TotalRecordCount":0,"StartIndex":0,"Items":[]}""",
                                        headers = jfJsonHeaders(),
                                    )

                                else -> respond("", status = HttpStatusCode.NotFound)
                            }

                        "/Users/u-2/Items" ->
                            when (req.url.parameters["ParentId"]) {
                                "sec-movies" ->
                                    respond(
                                        content = """{"TotalRecordCount":0,"StartIndex":0,"Items":[]}""",
                                        headers = jfJsonHeaders(),
                                    )

                                "sec-shows" ->
                                    respond(
                                        content =
                                            """{"TotalRecordCount":1,"StartIndex":0,"Items":[""" +
                                                """{"Id":"ep-1","Name":"Pilot","Type":"Episode",""" +
                                                """"SeriesName":"Severance","SeasonName":"Season 1",""" +
                                                """"ParentIndexNumber":1,"IndexNumber":1,"RunTimeTicks":34200000000,""" +
                                                """"ProviderIds":{"Tvdb":"8999991"},""" +
                                                """"UserData":{"Played":true,"LastPlayedDate":"2025-05-02T20:00:00+00:00"}}""" +
                                                """]}""",
                                        headers = jfJsonHeaders(),
                                    )

                                else -> respond("", status = HttpStatusCode.NotFound)
                            }

                        else -> respond("", status = HttpStatusCode.NotFound)
                    }
                }

            val adapter =
                JellyfinMediaServerAdapter(
                    config = JellyfinConfig(baseUrl = JF_HIST_URL, apiKey = JF_HIST_KEY),
                    httpClient =
                        createJellyfinHttpClient(
                            engine = engine,
                            allowedOrigins = jellyfinAllowedRestOrigins(JF_HIST_URL),
                        ),
                )
            adapter.capabilities.historyExportMode shouldBe HistoryExportMode.LAST_PLAYED_ONLY

            val page1 =
                adapter
                    .fetchPlaybackHistory(cursor = null, pageSize = 10, excludedSectionKeys = setOf("sec-excluded"))
                    .shouldBeRight()
            page1.items shouldHaveSize 2

            val arrival = page1.items[0]
            arrival.userExternalId shouldBe "u-1"
            arrival.userName shouldBe "alice"
            arrival.media.mediaType shouldBe MediaType.MOVIE
            arrival.media.ratingKey shouldBe "mov-1"
            arrival.media.librarySectionId shouldBe "sec-movies"
            arrival.media.providerGuid shouldBe "tmdb://329865"
            arrival.media.externalGuids shouldContainAll listOf("tmdb://329865", "imdb://tt2543164")
            arrival.media.durationMs shouldBe 6_960_000L
            arrival.stoppedAtMs shouldBe 1_746_124_200_123L
            arrival.startedAtMs shouldBe (1_746_124_200_123L - 6_960_000L)
            arrival.watchedDurationSec shouldBe 6_960
            arrival.reportedCompletionPercent shouldBe 100.0
            arrival.reportedWatched shouldBe true
            arrival.sourcePlayId shouldBe "u-1:mov-1:1746124200123"
            arrival.missingTimestamp shouldBe false

            // Missing LastPlayedDate must NEVER fabricate DateCreated or now()
            val noDate = page1.items[1]
            noDate.media.ratingKey shouldBe "mov-nodate"
            noDate.missingTimestamp shouldBe true
            noDate.startedAtMs.shouldBeNull()
            noDate.stoppedAtMs.shouldBeNull()
            noDate.sourcePlayId.shouldBeNull()

            // Page 2 automatically skips empty (u-1, sec-shows) and (u-2, sec-movies) to return (u-2, sec-shows)
            val page2 =
                adapter
                    .fetchPlaybackHistory(
                        cursor = page1.nextCursor,
                        pageSize = 10,
                        excludedSectionKeys = setOf("sec-excluded"),
                    ).shouldBeRight()
            page2.nextCursor.shouldBeNull()
            page2.items shouldHaveSize 1
            val ep = page2.items.single()
            ep.userExternalId shouldBe "u-2"
            ep.userName shouldBe "bob"
            ep.media.mediaType shouldBe MediaType.EPISODE
            ep.media.grandparentTitle shouldBe "Severance"
            ep.media.parentTitle shouldBe "Season 1"
            ep.media.parentIndex shouldBe 1
            ep.media.index shouldBe 1
            ep.media.librarySectionId shouldBe "sec-shows"
            ep.media.providerGuid shouldBe "tvdb://8999991"

            // Excluded and photo sections were NEVER queried
            val queriedParents = recorded.mapNotNull { it.url.parameters["ParentId"] }.toSet()
            queriedParents shouldBe setOf("sec-movies", "sec-shows")
            val itemReq = recorded.first { it.url.encodedPath == "/Users/u-1/Items" }
            itemReq.url.parameters["Filters"] shouldBe "IsPlayed"
            itemReq.url.parameters["SortBy"] shouldBe "DatePlayed"
            itemReq.url.parameters["SortOrder"] shouldBe "Descending"
            itemReq.url.parameters["IncludeItemTypes"] shouldBe "Movie,Episode,Audio"
            itemReq.url.parameters["CollapseBoxSetItems"] shouldBe "false"
        }

        test("early-stops section pagination once LastPlayedDate < sinceMs and exposes TotalRecordCount on single bucket") {
            var itemPageCalls = 0
            val engine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/Users" ->
                            respond(
                                content = """[{"Id":"u-1","Name":"alice","Policy":{"IsAdministrator":true}}]""",
                                headers = jfJsonHeaders(),
                            )

                        "/Library/VirtualFolders" ->
                            respond(
                                content = """[{"ItemId":"sec-movies","Name":"Movies","CollectionType":"movies"}]""",
                                headers = jfJsonHeaders(),
                            )

                        "/Users/u-1/Items" -> {
                            itemPageCalls++
                            respond(
                                content =
                                    """{"TotalRecordCount":50,"StartIndex":0,"Items":[""" +
                                        """{"Id":"m-new","Name":"New Movie","Type":"Movie","RunTimeTicks":60000000000,""" +
                                        """"UserData":{"Played":true,"LastPlayedDate":"2025-06-10T12:00:00Z"}},""" +
                                        """{"Id":"m-old","Name":"Old Movie","Type":"Movie","RunTimeTicks":60000000000,""" +
                                        """"UserData":{"Played":true,"LastPlayedDate":"2025-01-01T12:00:00Z"}}""" +
                                        """]}""",
                                headers = jfJsonHeaders(),
                            )
                        }

                        else -> respond("", status = HttpStatusCode.NotFound)
                    }
                }

            val adapter =
                JellyfinMediaServerAdapter(
                    config = JellyfinConfig(baseUrl = JF_HIST_URL, apiKey = JF_HIST_KEY),
                    httpClient = createJellyfinHttpClient(engine = engine),
                )

            // sinceMs = 2025-06-01T00:00:00Z (1748736000000)
            val page =
                adapter
                    .fetchPlaybackHistory(cursor = null, pageSize = 2, sinceMs = 1_748_736_000_000L)
                    .shouldBeRight()
            itemPageCalls shouldBe 1
            page.totalEstimated shouldBe 50
            page.items shouldHaveSize 1
            page.items.single().media.ratingKey shouldBe "m-new"
            // Early-stopped: nextCursor is null even though TotalRecordCount was 50
            page.nextCursor.shouldBeNull()
        }

        test("validates cursor/pageSize, ignores unparseable/zero dates safely, and redacts API key on IO errors") {
            val engine = MockEngine { throw IOException("Failed calling Jellyfin with key $JF_HIST_KEY") }
            val adapter =
                JellyfinMediaServerAdapter(
                    config = JellyfinConfig(baseUrl = JF_HIST_URL, apiKey = JF_HIST_KEY),
                    httpClient = createJellyfinHttpClient(engine = engine),
                )

            adapter.fetchPlaybackHistory(pageSize = 0).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            adapter.fetchPlaybackHistory(cursor = "bad").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            adapter.fetchPlaybackHistory(cursor = "0:-1:0").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()

            parseEpochMillis(null).shouldBeNull()
            parseEpochMillis("not-a-date").shouldBeNull()
            parseEpochMillis("0001-01-01T00:00:00Z").shouldBeNull()

            val ioErr = adapter.fetchPlaybackHistory().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            ioErr.message shouldNotContain JF_HIST_KEY
        }

        test("pushes allowedExternalUserIds down so unselected Jellyfin users are never queried") {
            val queriedPaths = mutableListOf<String>()
            val engine =
                MockEngine { req ->
                    queriedPaths += req.url.encodedPath
                    when (req.url.encodedPath) {
                        "/Users" ->
                            respond(
                                content =
                                    """[""" +
                                        """{"Id":"aaaa-1111","Name":"alice","Policy":{"IsAdministrator":true}},""" +
                                        """{"Id":"bbbb-2222","Name":"bob","Policy":{"IsAdministrator":false}}""" +
                                        """]""",
                                headers = jfJsonHeaders(),
                            )

                        "/Library/VirtualFolders" ->
                            respond(
                                content = """[{"ItemId":"sec-movies","Name":"Movies","CollectionType":"movies"}]""",
                                headers = jfJsonHeaders(),
                            )

                        "/Users/bbbb-2222/Items" ->
                            respond(
                                content =
                                    """{"TotalRecordCount":1,"StartIndex":0,"Items":[""" +
                                        """{"Id":"mov-bob","Name":"Bob Movie","Type":"Movie","RunTimeTicks":60000000000,""" +
                                        """"UserData":{"Played":true,"LastPlayedDate":"2025-05-01T18:00:00Z"}}""" +
                                        """]}""",
                                headers = jfJsonHeaders(),
                            )

                        else -> respond("", status = HttpStatusCode.NotFound)
                    }
                }

            val adapter =
                JellyfinMediaServerAdapter(
                    config = JellyfinConfig(baseUrl = JF_HIST_URL, apiKey = JF_HIST_KEY),
                    httpClient = createJellyfinHttpClient(engine = engine),
                )

            // Match hyphenless compact UUID as well as exact ID; alice (/Users/aaaa-1111/Items) is never queried
            val page =
                adapter
                    .fetchPlaybackHistory(allowedExternalUserIds = setOf("BBBB2222"))
                    .shouldBeRight()
            page.items shouldHaveSize 1
            page.items.single().userExternalId shouldBe "bbbb-2222"
            queriedPaths.none { it.contains("aaaa-1111") } shouldBe true

            // Unmatched user filter returns empty immediately without fetching library sections or user items
            queriedPaths.clear()
            val emptyPage =
                adapter
                    .fetchPlaybackHistory(allowedExternalUserIds = setOf("nonexistent"))
                    .shouldBeRight()
            emptyPage.items shouldHaveSize 0
            emptyPage.totalEstimated shouldBe 0
            queriedPaths.none { it == "/Library/VirtualFolders" || it.endsWith("/Items") } shouldBe true
        }
    })
