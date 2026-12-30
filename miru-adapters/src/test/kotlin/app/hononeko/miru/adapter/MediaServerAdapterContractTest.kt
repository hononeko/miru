package app.hononeko.miru.adapter

import app.hononeko.miru.adapter.dispatcharr.DispatcharrMediaServerAdapter
import app.hononeko.miru.adapter.dispatcharr.DispatcharrMediaServerProvider
import app.hononeko.miru.adapter.dispatcharr.createDispatcharrHttpClient
import app.hononeko.miru.adapter.jellyfin.JellyfinMediaServerAdapter
import app.hononeko.miru.adapter.jellyfin.JellyfinMediaServerProvider
import app.hononeko.miru.adapter.jellyfin.createJellyfinHttpClient
import app.hononeko.miru.adapter.navidrome.NAVIDROME_AUTH_HEADER
import app.hononeko.miru.adapter.navidrome.NAVIDROME_TOTAL_COUNT_HEADER
import app.hononeko.miru.adapter.navidrome.NavidromeMediaServerAdapter
import app.hononeko.miru.adapter.navidrome.NavidromeMediaServerProvider
import app.hononeko.miru.adapter.navidrome.createNavidromeHttpClient
import app.hononeko.miru.adapter.opensubsonic.OpenSubsonicMediaServerAdapter
import app.hononeko.miru.adapter.opensubsonic.OpenSubsonicMediaServerProvider
import app.hononeko.miru.adapter.plex.PlexMediaServerAdapter
import app.hononeko.miru.adapter.plex.PlexMediaServerProvider
import app.hononeko.miru.adapter.plex.createPlexHttpClient
import app.hononeko.miru.adapter.silo.SiloConfig
import app.hononeko.miru.adapter.silo.SiloMediaServerAdapter
import app.hononeko.miru.adapter.silo.SiloMediaServerProvider
import app.hononeko.miru.adapter.silo.createSiloHttpClient
import app.hononeko.miru.adapter.subsonic.createSubsonicHttpClient
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.adapter.jellyfin.JellyfinConfig
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.adapter.plex.PlexConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.MediaServerRecord
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.io.IOException

private const val PLEX_CONTRACT_URL = "http://plex.contract.local:32400"
private const val PLEX_TV_CONTRACT_URL = "http://plextv.contract.local"
private val PLEX_CONTRACT_TOKEN = TestCredentials.plexToken(seed = "plex-contract")
private const val JF_CONTRACT_URL = "http://jellyfin.contract.local:8096"
private val JF_CONTRACT_KEY = TestCredentials.jellyfinApiKey(seed = "jellyfin-contract")
private const val SILO_CONTRACT_URL = "http://silo.contract.local:8080"
private val SILO_CONTRACT_KEY = TestCredentials.siloApiKey(seed = "silo-contract")

private fun jsonHeaders() = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())

private fun xmlHeaders() = headersOf(HttpHeaders.ContentType, ContentType.Application.Xml.toString())

private fun MockRequestHandleScope.respondJson(
    body: String,
    status: HttpStatusCode = HttpStatusCode.OK,
): HttpResponseData = respond(content = body, status = status, headers = jsonHeaders())

private object PlexContractHarness : MediaServerAdapterContractSpec.Harness {
    override val expectedServerType = "plex"
    override val expectedCapabilities: MediaServerCapabilities =
        MediaServerCapabilities.FULL.copy(historyExportMode = HistoryExportMode.PER_PLAY_LOG)
    override val secretToken = PLEX_CONTRACT_TOKEN
    override val moviesSectionKey = "1"
    override val showsSectionKey = "2"
    override val movieRatingKey = "101"
    override val episodeRatingKey = "202"
    override val seasonRatingKey = "201"
    override val showRatingKey = "200"
    override val terminateSessionId = "plex-term-sess-1"

    override fun assertAuthHeader(request: HttpRequestData) {
        request.headers["X-Plex-Token"] shouldBe PLEX_CONTRACT_TOKEN
    }

    override fun assertRecentItemsQueryParams(request: HttpRequestData) {
        request.url.parameters["sort"] shouldBe "addedAt:desc"
        request.url.parameters["X-Plex-Container-Start"] shouldBe "5"
        request.url.parameters["X-Plex-Container-Size"] shouldBe "2"
        request.url.parameters["type"] shouldBe "4"
    }

    override fun createHealthyAdapter(): Pair<MediaServerAdapter, () -> List<HttpRequestData>> =
        buildAdapter(missingParents = false)

    override fun createMissingParentDetailsAdapter(): MediaServerAdapter =
        buildAdapter(missingParents = true).first

    override fun createEmptySessionsAdapter(): MediaServerAdapter =
        buildSimpleAdapter { respondJson("""{"MediaContainer":{"size":0,"Metadata":[]}}""") }

    override fun createStatusErrorAdapter(status: HttpStatusCode): MediaServerAdapter =
        buildSimpleAdapter { respond("", status = status) }

    override fun createMalformedJsonAdapter(): MediaServerAdapter =
        buildSimpleAdapter { respondJson("{not-valid-json") }

    override fun createIoErrorAdapter(messageWithSecret: String): MediaServerAdapter =
        buildSimpleAdapter { throw IOException(messageWithSecret) }

    private fun buildSimpleAdapter(
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ): MediaServerAdapter {
        val engine = MockEngine { req -> handler(req) }
        return PlexMediaServerAdapter(
            config = PlexConfig(baseUrl = PLEX_CONTRACT_URL, token = PLEX_CONTRACT_TOKEN, clientIdentifier = "miru-contract"),
            httpClient = createPlexHttpClient(engine = engine),
            plexTvBaseUrl = PLEX_TV_CONTRACT_URL,
        )
    }

    private fun buildAdapter(missingParents: Boolean): Pair<MediaServerAdapter, () -> List<HttpRequestData>> {
        val recorded = mutableListOf<HttpRequestData>()
        val engine =
            MockEngine { req ->
                recorded += req
                handlePlexRequest(req, missingParents)
            }
        val adapter =
            PlexMediaServerAdapter(
                config = PlexConfig(baseUrl = PLEX_CONTRACT_URL, token = PLEX_CONTRACT_TOKEN, clientIdentifier = "miru-contract"),
                httpClient = createPlexHttpClient(engine = engine),
                plexTvBaseUrl = PLEX_TV_CONTRACT_URL,
            )
        return adapter to { recorded.toList() }
    }

    @Suppress("CyclomaticComplexMethod")
    private fun MockRequestHandleScope.handlePlexRequest(
        req: HttpRequestData,
        missingParents: Boolean,
    ): HttpResponseData =
        when (req.url.encodedPath) {
            "/" ->
                respondJson(
                    """{"MediaContainer":{"machineIdentifier":"plex-mid-contract",""" +
                        """"friendlyName":"Contract Plex","version":"1.41.2","platform":"Linux"}}""",
                )

            "/status/sessions" -> respondJson(PLEX_CONTRACT_SESSIONS_JSON)

            "/status/sessions/history/all" ->
                respondJson(
                    """{"MediaContainer":{"size":1,"totalSize":1,"offset":0,"Metadata":[""" +
                        """{"historyKey":"/status/sessions/history/77","ratingKey":"101","type":"movie",""" +
                        """"title":"Dune","year":2021,"librarySectionID":"1","accountID":1,"deviceID":10,""" +
                        """"viewedAt":1750000000,"duration":9300000}]}}""",
                )

            "/devices" ->
                respondJson(
                    """{"MediaContainer":{"size":1,"Device":[""" +
                        """{"id":10,"name":"Living Room TV","product":"Plex for Apple TV",""" +
                        """"platform":"tvOS","clientIdentifier":"atv-contract-1"}]}}""",
                )

            "/accounts" ->
                respondJson(
                    """{"MediaContainer":{"Account":[""" +
                        """{"id":1,"name":"alice","thumb":"https://plex.tv/u/1"},""" +
                        """{"id":2002,"name":"bob"}]}}""",
                )

            "/api/v2/user" ->
                respondJson("""{"id":1001,"username":"alice","title":"Alice","email":"alice@example.test"}""")

            "/api/users" ->
                respond(
                    """<MediaContainer><User id="2002" username="bob" title="Bob" email="bob@example.test"/></MediaContainer>""",
                    headers = xmlHeaders(),
                )

            "/api/servers/plex-mid-contract/shared_servers" ->
                respond(
                    """<MediaContainer><SharedServer userID="2002" allLibraries="0" owned="1">""" +
                        """<Section key="1" shared="1"/><Section key="2" shared="0"/></SharedServer></MediaContainer>""",
                    headers = xmlHeaders(),
                )

            "/library/sections" ->
                respondJson(
                    """{"MediaContainer":{"Directory":[""" +
                        """{"key":"1","title":"Movies","type":"movie"},""" +
                        """{"key":"2","title":"TV Shows","type":"show"},""" +
                        """{"key":"3","title":"Music","type":"artist"},""" +
                        """{"key":"4","title":"Photos","type":"photo"}]}}""",
                )

            "/library/sections/2/all" ->
                if (req.url.parameters["X-Plex-Container-Size"] == "0") {
                    respondJson("""{"MediaContainer":{"size":0,"totalSize":25,"Metadata":[]}}""")
                } else {
                    respondJson(PLEX_CONTRACT_ITEMS_PAGE_JSON)
                }

            "/library/metadata/101" -> respondJson(PLEX_CONTRACT_MOVIE_DETAILS_JSON)
            "/library/metadata/202" -> respondJson(PLEX_CONTRACT_EPISODE_DETAILS_JSON)
            "/library/metadata/201" ->
                if (missingParents) {
                    respond("", status = HttpStatusCode.NotFound)
                } else {
                    respondJson(PLEX_CONTRACT_SEASON_DETAILS_JSON)
                }

            "/library/metadata/200" ->
                if (missingParents) {
                    respond("", status = HttpStatusCode.NotFound)
                } else {
                    respondJson(PLEX_CONTRACT_SHOW_DETAILS_JSON)
                }

            "/photo/:/transcode", "/library/metadata/101/thumb", "/library/metadata/101/art" ->
                respond(byteArrayOf(1, 2, 3, 4), headers = headersOf(HttpHeaders.ContentType, "image/png"))

            "/status/sessions/terminate" ->
                if (req.method == HttpMethod.Post && req.url.parameters["sessionId"] == terminateSessionId) {
                    respond("", status = HttpStatusCode.OK)
                } else {
                    respond("", status = HttpStatusCode.NotFound)
                }

            else -> respond("", status = HttpStatusCode.NotFound)
        }
}

private object JellyfinContractHarness : MediaServerAdapterContractSpec.Harness {
    override val expectedServerType = "jellyfin"
    override val expectedCapabilities: MediaServerCapabilities =
        MediaServerCapabilities.FULL.copy(historyExportMode = HistoryExportMode.LAST_PLAYED_ONLY)
    override val secretToken = JF_CONTRACT_KEY
    override val moviesSectionKey = "jf-lib-movies"
    override val showsSectionKey = "jf-lib-shows"
    override val movieRatingKey = "jf-movie-101"
    override val episodeRatingKey = "jf-ep-202"
    override val seasonRatingKey = "jf-season-201"
    override val showRatingKey = "jf-show-200"
    override val terminateSessionId = "jf-term-sess-1"

    override fun assertAuthHeader(request: HttpRequestData) {
        val header = request.headers[HttpHeaders.Authorization].shouldNotBeNull()
        header shouldContain "MediaBrowser "
        header shouldContain """Token="$JF_CONTRACT_KEY""""
    }

    override fun assertRecentItemsQueryParams(request: HttpRequestData) {
        request.url.parameters["SortBy"] shouldBe "DateCreated"
        request.url.parameters["SortOrder"] shouldBe "Descending"
        request.url.parameters["StartIndex"] shouldBe "5"
        request.url.parameters["Limit"] shouldBe "2"
        request.url.parameters["IncludeItemTypes"] shouldBe "Episode"
    }

    override fun createHealthyAdapter(): Pair<MediaServerAdapter, () -> List<HttpRequestData>> =
        buildAdapter(missingParents = false)

    override fun createMissingParentDetailsAdapter(): MediaServerAdapter =
        buildAdapter(missingParents = true).first

    override fun createEmptySessionsAdapter(): MediaServerAdapter =
        buildSimpleAdapter {
            // Includes an idle device session (no NowPlayingItem) to verify idle filtering too
            respondJson("""[{"Id":"idle-1","UserId":"jf-u1","UserName":"alice"}]""")
        }

    override fun createStatusErrorAdapter(status: HttpStatusCode): MediaServerAdapter =
        buildSimpleAdapter { respond("", status = status) }

    override fun createMalformedJsonAdapter(): MediaServerAdapter =
        buildSimpleAdapter { respondJson("{not-valid-json") }

    override fun createIoErrorAdapter(messageWithSecret: String): MediaServerAdapter =
        buildSimpleAdapter { throw IOException(messageWithSecret) }

    private fun buildSimpleAdapter(
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ): MediaServerAdapter {
        val engine = MockEngine { req -> handler(req) }
        return JellyfinMediaServerAdapter(
            config = JellyfinConfig(baseUrl = JF_CONTRACT_URL, apiKey = JF_CONTRACT_KEY, clientIdentifier = "miru-contract"),
            httpClient = createJellyfinHttpClient(engine = engine),
        )
    }

    private fun buildAdapter(missingParents: Boolean): Pair<MediaServerAdapter, () -> List<HttpRequestData>> {
        val recorded = mutableListOf<HttpRequestData>()
        val engine =
            MockEngine { req ->
                recorded += req
                handleJellyfinRequest(req, missingParents)
            }
        val adapter =
            JellyfinMediaServerAdapter(
                config = JellyfinConfig(baseUrl = JF_CONTRACT_URL, apiKey = JF_CONTRACT_KEY, clientIdentifier = "miru-contract"),
                httpClient = createJellyfinHttpClient(engine = engine),
            )
        return adapter to { recorded.toList() }
    }

    @Suppress("CyclomaticComplexMethod")
    private fun MockRequestHandleScope.handleJellyfinRequest(
        req: HttpRequestData,
        missingParents: Boolean,
    ): HttpResponseData =
        when (req.url.encodedPath) {
            "/System/Info" ->
                respondJson(
                    """{"Id":"jf-mid-contract","ServerName":"Contract Jellyfin","Version":"10.10.3","OperatingSystem":"Linux"}""",
                )

            "/Sessions" -> respondJson(JF_CONTRACT_SESSIONS_JSON)

            "/Users" ->
                respondJson(
                    """[""" +
                        """{"Id":"jf-u1","Name":"alice","PrimaryImageTag":"av1",""" +
                        """"Policy":{"IsAdministrator":true,"EnableAllFolders":true}},""" +
                        """{"Id":"jf-u2","Name":"bob","Policy":{"IsAdministrator":false,""" +
                        """"EnableAllFolders":false,"EnabledFolders":["jf-lib-movies"]}}""" +
                        """]""",
                )

            "/Library/VirtualFolders" ->
                respondJson(
                    """[""" +
                        """{"ItemId":"jf-lib-movies","Name":"Movies","CollectionType":"movies"},""" +
                        """{"ItemId":"jf-lib-shows","Name":"TV Shows","CollectionType":"tvshows"},""" +
                        """{"ItemId":"jf-lib-music","Name":"Music","CollectionType":"music"},""" +
                        """{"ItemId":"jf-lib-photos","Name":"Photos","CollectionType":"photos"}]""",
                )

            "/Items" -> {
                val ids = req.url.parameters["Ids"]
                when {
                    ids != null -> {
                        val matched =
                            when (ids) {
                                "jf-movie-101" -> JF_CONTRACT_MOVIE_DETAILS_JSON
                                "jf-ep-202" -> JF_CONTRACT_EPISODE_DETAILS_JSON
                                "jf-season-201" -> if (missingParents) null else JF_CONTRACT_SEASON_DETAILS_JSON
                                "jf-show-200" -> if (missingParents) null else JF_CONTRACT_SHOW_DETAILS_JSON
                                else -> null
                            }
                        if (matched == null) {
                            respondJson("""{"TotalRecordCount":0,"Items":[]}""")
                        } else {
                            respondJson("""{"TotalRecordCount":1,"Items":[$matched]}""")
                        }
                    }

                    req.url.parameters["Limit"] == "0" -> {
                        if (req.url.parameters["CollapseBoxSetItems"] != "false") {
                            respondJson("""{"TotalRecordCount":1,"Items":[]}""")
                        } else {
                            respondJson("""{"TotalRecordCount":25,"Items":[]}""")
                        }
                    }

                    else -> {
                        if (req.url.parameters["CollapseBoxSetItems"] != "false") {
                            respondJson(
                                """{"TotalRecordCount":1,"StartIndex":0,""" +
                                    """"Items":[{"Id":"box-1","Name":"Collection","Type":"BoxSet"}]}""",
                            )
                        } else {
                            respondJson(JF_CONTRACT_ITEMS_PAGE_JSON)
                        }
                    }
                }
            }

            "/Users/jf-u1/Items", "/Users/jf-u2/Items" ->
                if (req.url.parameters["ParentId"] == "jf-lib-movies" && req.url.encodedPath == "/Users/jf-u1/Items") {
                    respondJson(
                        """{"TotalRecordCount":1,"StartIndex":0,"Items":[""" +
                            """{"Id":"jf-movie-101","Name":"Dune","Type":"Movie","ProductionYear":2021,""" +
                            """"RunTimeTicks":93000000000,"ProviderIds":{"Tmdb":"438631"},""" +
                            """"UserData":{"Played":true,"PlayCount":1,"LastPlayedDate":"2025-06-15T20:00:00.0000000Z"}}]}""",
                    )
                } else {
                    respondJson("""{"TotalRecordCount":0,"StartIndex":0,"Items":[]}""")
                }

            "/Items/jf-movie-101",
            "/Items/jf-ep-202",
            "/Items/jf-season-201",
            "/Items/jf-show-200",
            -> respond("", status = HttpStatusCode.MethodNotAllowed)

            "/Items/jf-movie-101/Ancestors" ->
                respondJson("""[{"Id":"jf-lib-movies","Name":"Movies","Type":"CollectionFolder"}]""")

            "/Items/jf-ep-202/Ancestors" ->
                respondJson("""[{"Id":"jf-lib-shows","Name":"TV Shows","Type":"CollectionFolder"}]""")

            "/Items/jf-season-201/Ancestors" ->
                respondJson("""[{"Id":"jf-lib-shows","Name":"TV Shows","Type":"CollectionFolder"}]""")

            "/Items/jf-show-200/Ancestors" ->
                respondJson("""[{"Id":"jf-lib-shows","Name":"TV Shows","Type":"CollectionFolder"}]""")

            "/Items/jf-movie-101/Images/Primary", "/Items/jf-movie-101/Images/Backdrop" ->
                respond(byteArrayOf(1, 2, 3, 4), headers = headersOf(HttpHeaders.ContentType, "image/png"))

            "/Sessions/$terminateSessionId/Message" ->
                if (req.method == HttpMethod.Post) {
                    respond("", status = HttpStatusCode.NoContent)
                } else {
                    respond("", HttpStatusCode.MethodNotAllowed)
                }

            "/Sessions/$terminateSessionId/Playing/Stop" ->
                if (req.method == HttpMethod.Post) {
                    respond("", status = HttpStatusCode.NoContent)
                } else {
                    respond("", HttpStatusCode.MethodNotAllowed)
                }

            else -> respond("", status = HttpStatusCode.NotFound)
        }
}

class MediaServerAdapterContractTest :
    FunSpec({
        include(MediaServerAdapterContractSpec.tests("Plex", PlexContractHarness))
        include(MediaServerAdapterContractSpec.tests("Jellyfin", JellyfinContractHarness))
        include(MediaServerAdapterContractSpec.tests("Silo", SiloContractHarness))
        include(MediaServerAdapterContractSpec.tests("OpenSubsonic", OpenSubsonicContractHarness))
        include(MediaServerAdapterContractSpec.tests("Navidrome", NavidromeContractHarness))
        include(MediaServerAdapterContractSpec.tests("Dispatcharr", DispatcharrContractHarness))
        include(MediaServerAdapterContractSpec.tests("CapabilityRestrictedLiveTv", CapabilityRestrictedLiveTvHarness))

        test("built-in providers expose capabilities, sort order, catalog parity, and deep-link URLs") {
            val plex = PlexMediaServerProvider()
            val jellyfin = JellyfinMediaServerProvider()
            val silo = SiloMediaServerProvider()
            val providers = listOf(plex, jellyfin, silo)

            providers.map { it.serverType }.toSet() shouldBe MediaServerProviderCatalog.BUILT_IN_SERVER_TYPES
            providers.sortedBy { it.sortOrder }.map { it.serverType } shouldBe listOf("plex", "jellyfin", "silo")
            plex.capabilities shouldBe MediaServerCapabilities.FULL.copy(historyExportMode = HistoryExportMode.PER_PLAY_LOG)
            jellyfin.capabilities shouldBe MediaServerCapabilities.FULL.copy(historyExportMode = HistoryExportMode.LAST_PLAYED_ONLY)
            silo.capabilities shouldBe
                MediaServerCapabilities.FULL.copy(
                    supportsMediaChildren = false,
                    serverSideImageScaling = false,
                    hasFastSectionCounts = false,
                    historyExportMode = HistoryExportMode.PER_PLAY_LOG,
                    supportedMediaTypes = MediaServerCapabilities.VOD_MEDIA_TYPES + MediaType.TRACK + MediaType.LIVE_TV,
                    supportsMediaRequests = true,
                    supportsReportedIssues = true,
                )

            fun serverRecord(
                type: String,
                machineId: String,
                externalUrl: String?,
            ) = MediaServerRecord(
                id = "srv-$type",
                name = type,
                serverType = type,
                machineId = machineId,
                baseUrl = "http://internal:8080",
                externalUrl = externalUrl,
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            )

            MediaServerExternalUrl.buildMediaItemUrl(
                serverRecord("plex", "mach-plex-1", "https://plex.example.com/"),
                "12345",
                plex,
            ) shouldBe "https://plex.example.com/web/index.html#!/server/mach-plex-1/details?key=%2Flibrary%2Fmetadata%2F12345"

            MediaServerExternalUrl.buildMediaItemUrl(
                serverRecord("plex", "mach-plex-1", "https://plex.example.com/plex"),
                "12345",
                plex,
            ) shouldBe "https://plex.example.com/plex/web/index.html#!/server/mach-plex-1/details?key=%2Flibrary%2Fmetadata%2F12345"

            MediaServerExternalUrl.buildMediaItemUrl(
                serverRecord("PLEX", "mach-plex-1", "https://APP.PLEX.TV"),
                "12345",
                plex,
            ) shouldBe "https://app.plex.tv/desktop/#!/server/mach-plex-1/details?key=%2Flibrary%2Fmetadata%2F12345"

            MediaServerExternalUrl.buildMediaItemUrl(
                serverRecord("plex", "   ", "https://plex.example.com"),
                "12345",
                plex,
            ).shouldBeNull()

            MediaServerExternalUrl.buildMediaItemUrl(
                serverRecord("jellyfin", "jf-mach-1", "https://media.example.com/jellyfin"),
                "item 1",
                jellyfin,
            ) shouldBe "https://media.example.com/jellyfin/web/#/details?id=item%201&serverId=jf-mach-1"

            MediaServerExternalUrl.buildMediaItemUrl(
                serverRecord("JELLYFIN", "   ", "https://jf.example.com/"),
                "abc123",
                jellyfin,
            ) shouldBe "https://jf.example.com/web/#/details?id=abc123"

            MediaServerExternalUrl.buildMediaItemUrl(
                serverRecord("silo", "silo-mach-1", "https://silo.example.com/"),
                "movie-tmdb-438631",
                silo,
            ) shouldBe "https://silo.example.com/item/movie-tmdb-438631"

            MediaServerExternalUrl.buildMediaItemUrl(
                serverRecord("SILO", "silo-mach-1", "https://media.example.com/silo"),
                "movie:heat 1995",
                silo,
            ) shouldBe "https://media.example.com/silo/item/movie%3Aheat%201995"

            val openSubsonic = OpenSubsonicMediaServerProvider()
            openSubsonic.serverType shouldBe MediaServerProviderCatalog.OPENSUBSONIC
            openSubsonic.category shouldBe MediaServerCategory.MUSIC
            openSubsonic.requiredFeature shouldBe MiruFeature.MUSIC
            openSubsonic.supportedAuthMethods shouldBe setOf(ServerAuthMethod.TOKEN, ServerAuthMethod.USERNAME_PASSWORD)
            openSubsonic.capabilities.supportedMediaTypes shouldBe MediaServerCapabilities.MUSIC_MEDIA_TYPES
            openSubsonic.buildMediaItemUrl("https://music.example.com", "mach-1", "album:1").shouldBeNull()

            val navidrome = NavidromeMediaServerProvider()
            navidrome.serverType shouldBe MediaServerProviderCatalog.NAVIDROME
            navidrome.category shouldBe MediaServerCategory.MUSIC
            navidrome.requiredFeature shouldBe MiruFeature.MUSIC
            navidrome.supportedAuthMethods shouldBe setOf(ServerAuthMethod.USERNAME_PASSWORD, ServerAuthMethod.TOKEN)
            navidrome.capabilities.supportsRealtime shouldBe true
            navidrome.capabilities.supportsDeepLinks shouldBe true
            MediaServerExternalUrl.buildMediaItemUrl(
                serverRecord("navidrome", "nd-mach-1", "https://navidrome.example.com/"),
                "album:al-42",
                navidrome,
            ) shouldBe "https://navidrome.example.com/app/#/album/al-42/show"
            MediaServerExternalUrl.buildMediaItemUrl(
                serverRecord("navidrome", "nd-mach-1", "https://media.example.com/music"),
                "artist:ar 9",
                navidrome,
            ) shouldBe "https://media.example.com/music/app/#/artist/ar%209/show"
            MediaServerExternalUrl.buildMediaItemUrl(
                serverRecord("navidrome", "nd-mach-1", "https://navidrome.example.com"),
                "track:tr-1",
                navidrome,
            ).shouldBeNull()
        }

        test("DelegatingMediaServerAdapter forwards libraryCatalog and reflects null mediaDetails on restricted delegates") {
            val (plexDelegate, recorded) = PlexContractHarness.createHealthyAdapter()
            val delegating = DelegatingMediaServerAdapter(initialDelegate = plexDelegate)

            val page =
                delegating.libraryCatalog
                    .shouldNotBeNull()
                    .fetchRecentLibraryItems("2", start = 5, size = 2, itemType = LibraryItemType.EPISODE)
                    .shouldBeRight()
            page.totalSize shouldBe 25
            PlexContractHarness.assertRecentItemsQueryParams(recorded().last())

            val (liveTvDelegate, _) = CapabilityRestrictedLiveTvHarness.createHealthyAdapter()
            val liveTvDelegating = DelegatingMediaServerAdapter(initialDelegate = liveTvDelegate, serverType = "livetv")
            liveTvDelegating.mediaDetails.shouldBeNull()
        }
    })

private val PLEX_CONTRACT_SESSIONS_JSON =
    """
    {
      "MediaContainer": {
        "size": 5,
        "Metadata": [
          {
            "sessionKey": "1",
            "ratingKey": "101",
            "type": "movie",
            "title": "Dune",
            "year": 2021,
            "duration": 9300000,
            "viewOffset": 120000,
            "thumb": "/library/metadata/101/thumb",
            "art": "/library/metadata/101/art",
            "User": { "id": "1001", "title": "alice" },
            "Player": { "machineIdentifier": "p1", "product": "Plex Web", "state": "playing", "local": true, "address": "192.168.1.20" },
            "Session": { "id": "s-dp", "bandwidth": 24000, "location": "lan" },
            "Media": [{ "videoResolution": "4k", "videoCodec": "hevc", "audioCodec": "truehd", "container": "mkv", "Part": [{ "decision": "directplay" }] }]
          },
          {
            "sessionKey": "2",
            "ratingKey": "202",
            "type": "episode",
            "title": "Pilot",
            "parentTitle": "Season 1",
            "grandparentTitle": "Severance",
            "parentIndex": 1,
            "index": 1,
            "duration": 3000000,
            "viewOffset": 60000,
            "User": { "id": "2002", "title": "bob" },
            "Player": { "machineIdentifier": "p2", "product": "Android TV", "state": "paused", "local": false, "address": "203.0.113.5" },
            "Session": { "id": "s-tc", "bandwidth": 8000, "location": "wan" },
            "TranscodeSession": {
              "videoDecision": "transcode",
              "audioDecision": "transcode",
              "subtitleDecision": "burn",
              "transcodeHwRequested": true,
              "videoCodec": "h264",
              "audioCodec": "aac",
              "container": "mpegts",
              "progress": 45.0
            },
            "Media": [{
              "videoResolution": "1080",
              "videoCodec": "hevc",
              "audioCodec": "dts",
              "container": "mkv",
              "Part": [{ "decision": "transcode", "Stream": [{ "streamType": 3, "decision": "burn" }] }]
            }]
          },
          {
            "sessionKey": "3",
            "ratingKey": "301",
            "type": "clip",
            "title": "Remux Clip",
            "duration": 600000,
            "viewOffset": 10000,
            "User": { "id": "1001", "title": "alice" },
            "Player": { "machineIdentifier": "p3", "product": "Plex iOS", "state": "playing", "local": true, "address": "10.0.0.5" },
            "Session": { "id": "s-ds", "bandwidth": 4000, "location": "lan" },
            "Media": [{ "videoResolution": "1080", "videoCodec": "h264", "audioCodec": "aac", "container": "mkv", "Part": [{ "decision": "copy" }] }]
          },
          {
            "sessionKey": "4",
            "ratingKey": "401",
            "type": "track",
            "title": "Time",
            "parentTitle": "Inception OST",
            "grandparentTitle": "Hans Zimmer",
            "duration": 275000,
            "viewOffset": 15000,
            "User": { "id": "1001", "title": "alice" },
            "Player": { "machineIdentifier": "p4", "product": "Plexamp", "state": "playing", "local": true, "address": "10.0.0.6" },
            "Session": { "id": "s-trk", "bandwidth": 320, "location": "lan" },
            "Media": [{ "audioCodec": "flac", "container": "flac", "Part": [{ "decision": "directplay" }] }]
          },
          {
            "sessionKey": "5",
            "ratingKey": "501",
            "type": "episode",
            "live": 1,
            "title": "Evening News",
            "duration": 1800000,
            "viewOffset": 300000,
            "User": { "id": "2002", "title": "bob" },
            "Player": { "machineIdentifier": "p5", "product": "Apple TV", "state": "playing", "local": true, "address": "192.168.1.9" },
            "Session": { "id": "s-tv", "bandwidth": 6000, "location": "lan" },
            "Media": [{ "videoResolution": "1080", "videoCodec": "h264", "audioCodec": "ac3", "container": "mpegts", "Part": [{ "decision": "directplay" }] }]
          }
        ]
      }
    }
    """.trimIndent()

private val PLEX_CONTRACT_ITEMS_PAGE_JSON =
    """
    {
      "MediaContainer": {
        "size": 1,
        "totalSize": 25,
        "offset": 5,
        "Metadata": [
          {
            "ratingKey": "202",
            "type": "episode",
            "title": "Pilot",
            "parentTitle": "Season 1",
            "grandparentTitle": "Severance",
            "grandparentRatingKey": "200",
            "year": 2022,
            "duration": 3000000,
            "addedAt": 1700000000,
            "Media": [{ "videoResolution": "1080", "videoCodec": "h264", "audioCodec": "aac", "Part": [{ "size": 500000000 }] }]
          }
        ]
      }
    }
    """.trimIndent()

private val PLEX_CONTRACT_MOVIE_DETAILS_JSON =
    """
    {
      "MediaContainer": {
        "Metadata": [
          {
            "ratingKey": "101",
            "type": "movie",
            "title": "Dune",
            "year": 2021,
            "librarySectionID": "1",
            "librarySectionTitle": "Movies",
            "Genre": [{ "tag": "Sci-Fi" }],
            "Director": [{ "tag": "Denis Villeneuve" }],
            "Media": [{ "videoResolution": "4k", "videoCodec": "hevc", "audioCodec": "truehd", "container": "mkv", "bitrate": 24000 }]
          }
        ]
      }
    }
    """.trimIndent()

private val PLEX_CONTRACT_EPISODE_DETAILS_JSON =
    """
    {
      "MediaContainer": {
        "Metadata": [
          {
            "ratingKey": "202",
            "type": "episode",
            "title": "Pilot",
            "parentRatingKey": "201",
            "grandparentRatingKey": "200",
            "parentTitle": "Season 1",
            "grandparentTitle": "Severance",
            "parentIndex": 1,
            "index": 1,
            "librarySectionID": "2",
            "librarySectionTitle": "TV Shows"
          }
        ]
      }
    }
    """.trimIndent()

private val PLEX_CONTRACT_SEASON_DETAILS_JSON =
    """
    {
      "MediaContainer": {
        "Metadata": [
          {
            "ratingKey": "201",
            "type": "season",
            "title": "Season 1",
            "index": 1,
            "parentRatingKey": "200",
            "parentTitle": "Severance",
            "leafCount": 9,
            "librarySectionID": "2"
          }
        ]
      }
    }
    """.trimIndent()

private val PLEX_CONTRACT_SHOW_DETAILS_JSON =
    """
    {
      "MediaContainer": {
        "Metadata": [
          {
            "ratingKey": "200",
            "type": "show",
            "title": "Severance",
            "childCount": 2,
            "leafCount": 20,
            "viewedLeafCount": 15,
            "librarySectionID": "2"
          }
        ]
      }
    }
    """.trimIndent()

private val JF_CONTRACT_SESSIONS_JSON =
    """
    [
      { "Id": "idle-device", "UserId": "jf-u1", "UserName": "alice" },
      {
        "Id": "s-dp",
        "UserId": "jf-u1",
        "UserName": "alice",
        "Client": "Jellyfin Web",
        "DeviceName": "Firefox",
        "DeviceId": "d1",
        "RemoteEndPoint": "192.168.1.20",
        "PlayState": { "PositionTicks": 1200000000, "IsPaused": false, "PlayMethod": "DirectPlay", "MediaSourceId": "ms1" },
        "NowPlayingItem": {
          "Id": "jf-movie-101",
          "Name": "Dune",
          "Type": "Movie",
          "ProductionYear": 2021,
          "RunTimeTicks": 93000000000,
          "ImageTags": { "Primary": "p1" },
          "BackdropImageTags": ["b1"],
          "MediaSources": [{
            "Id": "ms1",
            "Container": "mkv",
            "Bitrate": 24000000,
            "MediaStreams": [
              { "Type": "Video", "Codec": "hevc", "Width": 3840, "Height": 2160 },
              { "Type": "Audio", "Codec": "truehd" }
            ]
          }]
        }
      },
      {
        "Id": "s-tc",
        "UserId": "jf-u2",
        "UserName": "bob",
        "Client": "Android TV",
        "DeviceName": "Shield",
        "DeviceId": "d2",
        "RemoteEndPoint": "203.0.113.5",
        "PlayState": { "PositionTicks": 600000000, "IsPaused": true, "PlayMethod": "Transcode", "SubtitleStreamIndex": 2 },
        "TranscodingInfo": {
          "VideoCodec": "h264",
          "AudioCodec": "aac",
          "Container": "ts",
          "IsVideoDirect": false,
          "IsAudioDirect": false,
          "HardwareAccelerationType": "vaapi",
          "TranscodeReasons": ["SubtitleCodecNotSupported"],
          "Bitrate": 8000000,
          "CompletionPercentage": 45.0
        },
        "NowPlayingItem": {
          "Id": "jf-ep-202",
          "Name": "Pilot",
          "Type": "Episode",
          "SeriesId": "jf-show-200",
          "SeriesName": "Severance",
          "SeasonId": "jf-season-201",
          "SeasonName": "Season 1",
          "ParentIndexNumber": 1,
          "IndexNumber": 1,
          "RunTimeTicks": 30000000000,
          "MediaStreams": [{ "Type": "Video", "Codec": "hevc", "Width": 1920, "Height": 1080 }, { "Type": "Audio", "Codec": "dts" }]
        }
      },
      {
        "Id": "s-ds",
        "UserId": "jf-u1",
        "UserName": "alice",
        "Client": "Swiftfin",
        "DeviceName": "iPhone",
        "DeviceId": "d3",
        "RemoteEndPoint": "10.0.0.5",
        "PlayState": { "PositionTicks": 100000000, "IsPaused": false, "PlayMethod": "DirectStream" },
        "NowPlayingItem": { "Id": "jf-clip-301", "Name": "Remux Clip", "Type": "Video", "RunTimeTicks": 6000000000 }
      },
      {
        "Id": "s-trk",
        "UserId": "jf-u1",
        "UserName": "alice",
        "Client": "Finamp",
        "DeviceName": "Phone",
        "DeviceId": "d4",
        "RemoteEndPoint": "10.0.0.6",
        "PlayState": { "PositionTicks": 150000000, "IsPaused": false, "PlayMethod": "DirectPlay" },
        "NowPlayingItem": { "Id": "jf-trk-401", "Name": "Time", "Type": "Audio", "Album": "Inception OST", "AlbumArtist": "Hans Zimmer", "RunTimeTicks": 2750000000 }
      },
      {
        "Id": "s-tv",
        "UserId": "jf-u2",
        "UserName": "bob",
        "Client": "Jellyfin TV",
        "DeviceName": "Living Room",
        "DeviceId": "d5",
        "RemoteEndPoint": "192.168.1.9",
        "PlayState": { "PositionTicks": 3000000000, "IsPaused": false, "PlayMethod": "DirectPlay" },
        "NowPlayingItem": { "Id": "jf-tv-501", "Name": "Evening News", "Type": "TvChannel", "ChannelName": "Channel 4" }
      }
    ]
    """.trimIndent()

private val JF_CONTRACT_ITEMS_PAGE_JSON =
    """
    {
      "TotalRecordCount": 25,
      "StartIndex": 5,
      "Items": [
        {
          "Id": "jf-ep-202",
          "Name": "Pilot",
          "Type": "Episode",
          "SeriesId": "jf-show-200",
          "SeriesName": "Severance",
          "SeasonName": "Season 1",
          "ProductionYear": 2022,
          "DateCreated": "2024-01-01T00:00:00Z",
          "RunTimeTicks": 30000000000,
          "MediaSources": [{ "Id": "ms-ep", "Size": 500000000, "MediaStreams": [{ "Type": "Video", "Codec": "h264", "Width": 1920, "Height": 1080 }, { "Type": "Audio", "Codec": "aac" }] }]
        }
      ]
    }
    """.trimIndent()

private val JF_CONTRACT_MOVIE_DETAILS_JSON =
    """
    {
      "Id": "jf-movie-101",
      "Name": "Dune",
      "Type": "Movie",
      "ProductionYear": 2021,
      "Genres": ["Sci-Fi"],
      "People": [{ "Name": "Denis Villeneuve", "Type": "Director" }],
      "ImageTags": { "Primary": "p1" },
      "BackdropImageTags": ["b1"],
      "MediaSources": [{ "Id": "ms1", "Container": "mkv", "Bitrate": 24000000, "MediaStreams": [{ "Type": "Video", "Codec": "hevc", "Width": 3840, "Height": 2160 }, { "Type": "Audio", "Codec": "truehd" }] }]
    }
    """.trimIndent()

private val JF_CONTRACT_EPISODE_DETAILS_JSON =
    """
    {
      "Id": "jf-ep-202",
      "Name": "Pilot",
      "Type": "Episode",
      "SeriesId": "jf-show-200",
      "SeriesName": "Severance",
      "SeasonId": "jf-season-201",
      "SeasonName": "Season 1",
      "ParentIndexNumber": 1,
      "IndexNumber": 1
    }
    """.trimIndent()

private val JF_CONTRACT_SEASON_DETAILS_JSON =
    """
    {
      "Id": "jf-season-201",
      "Name": "Season 1",
      "Type": "Season",
      "IndexNumber": 1,
      "SeriesId": "jf-show-200",
      "SeriesName": "Severance",
      "RecursiveItemCount": 9
    }
    """.trimIndent()

private val JF_CONTRACT_SHOW_DETAILS_JSON =
    """
    {
      "Id": "jf-show-200",
      "Name": "Severance",
      "Type": "Series",
      "ChildCount": 2,
      "RecursiveItemCount": 20,
      "UserData": { "UnplayedItemCount": 5 }
    }
    """.trimIndent()

private object SiloContractHarness : MediaServerAdapterContractSpec.Harness {
    override val expectedServerType = "silo"
    override val secretToken = SILO_CONTRACT_KEY
    override val moviesSectionKey = "silo-movies"
    override val showsSectionKey = "silo-shows"
    override val movieRatingKey = "silo-movie-101"
    override val episodeRatingKey = "silo-ep-202"
    override val seasonRatingKey = "silo-season-201"
    override val showRatingKey = "silo-show-200"
    override val terminateSessionId = "silo-term-sess-1"
    override val supportsPlatformIdentity = false
    override val supportsSingleRequestHealthCheck = false
    override val supportsMusicHierarchy = false
    override val supportsExactTotalCount = false
    override val supportsStandaloneSeasons = false
    override val expectedCapabilities: MediaServerCapabilities =
        MediaServerCapabilities.FULL.copy(
            supportsMediaChildren = false,
            serverSideImageScaling = false,
            hasFastSectionCounts = false,
            historyExportMode = HistoryExportMode.PER_PLAY_LOG,
            supportedMediaTypes = MediaServerCapabilities.VOD_MEDIA_TYPES + MediaType.TRACK + MediaType.LIVE_TV,
            supportsMediaRequests = true,
            supportsReportedIssues = true,
        )
    override val supportsShowCounts = false

    override fun assertAuthHeader(request: HttpRequestData) {
        request.headers[HttpHeaders.Authorization] shouldBe "Bearer $SILO_CONTRACT_KEY"
    }

    override fun assertRecentItemsQueryParams(request: HttpRequestData) {
        request.url.parameters["library_id"] shouldBe showsSectionKey
        request.url.parameters["type"] shouldBe "episode"
    }

    override fun createHealthyAdapter(): Pair<MediaServerAdapter, () -> List<HttpRequestData>> =
        buildAdapter(missingParents = false)

    override fun createMissingParentDetailsAdapter(): MediaServerAdapter =
        buildAdapter(missingParents = true).first

    override fun createEmptySessionsAdapter(): MediaServerAdapter =
        buildSimpleAdapter { respondJson("""{"items":[],"page":{"has_more":false}}""") }

    override fun createStatusErrorAdapter(status: HttpStatusCode): MediaServerAdapter =
        buildSimpleAdapter { respond("", status = status) }

    override fun createMalformedJsonAdapter(): MediaServerAdapter =
        buildSimpleAdapter { respondJson("{not-valid-json") }

    override fun createIoErrorAdapter(messageWithSecret: String): MediaServerAdapter =
        buildSimpleAdapter { throw IOException(messageWithSecret) }

    private fun buildSimpleAdapter(
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ): MediaServerAdapter =
        SiloMediaServerAdapter(
            config = SiloConfig(baseUrl = SILO_CONTRACT_URL, apiKey = SILO_CONTRACT_KEY),
            httpClient = createSiloHttpClient(engine = MockEngine { req -> handler(req) }),
        )

    private fun buildAdapter(missingParents: Boolean): Pair<MediaServerAdapter, () -> List<HttpRequestData>> {
        val recorded = mutableListOf<HttpRequestData>()
        val engine =
            MockEngine { req ->
                recorded += req
                handleSiloRequest(req, missingParents)
            }
        val adapter =
            SiloMediaServerAdapter(
                config = SiloConfig(baseUrl = SILO_CONTRACT_URL, apiKey = SILO_CONTRACT_KEY),
                httpClient = createSiloHttpClient(engine = engine),
            )
        return adapter to { recorded.toList() }
    }

    @Suppress("CyclomaticComplexMethod")
    private fun MockRequestHandleScope.handleSiloRequest(
        req: HttpRequestData,
        missingParents: Boolean,
    ): HttpResponseData =
        when (req.url.encodedPath) {
            "/api/v2/admin/server/status" -> respondJson("""{"started_at":"2026-12-01T00:00:00Z"}""")
            "/api/v2/system/identity" -> respondJson("""{"server_id":"silo-mid-contract"}""")
            "/api/v2/system/info" -> respondJson("""{"server_version":"1.2.0","api_major":2}""")
            "/api/v2/theme/branding" -> respondJson("""{"server_name":"Contract Silo"}""")
            "/api/v2/admin/sessions" -> respondJson(SILO_CONTRACT_SESSIONS_JSON)
            "/api/v2/admin/playback-history" -> respondJson(SILO_CONTRACT_HISTORY_JSON)
            "/api/v2/admin/users" -> respondJson(SILO_CONTRACT_USERS_JSON)
            "/api/v2/admin/users/u-1/profiles" -> respond("", status = HttpStatusCode.NotFound)
            "/api/v2/admin/users/u-2/profiles" -> respond("", status = HttpStatusCode.NotFound)
            "/api/v2/libraries" -> respondJson(SILO_CONTRACT_LIBRARIES_JSON)
            "/api/v2/admin/catalog/items" -> handleSiloCatalogRequest(req, missingParents)
            "/api/v2/artwork/dune-contract.png" ->
                respond(
                    content = byteArrayOf(1, 2, 3, 4),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, "image/png"),
                )

            "/api/v2/admin/sessions/$terminateSessionId/terminate" ->
                if (req.method == HttpMethod.Post) {
                    respond("", HttpStatusCode.NoContent)
                } else {
                    respond("", HttpStatusCode.MethodNotAllowed)
                }

            else -> respond("", status = HttpStatusCode.NotFound)
        }

    private fun MockRequestHandleScope.handleSiloCatalogRequest(
        req: HttpRequestData,
        missingParents: Boolean,
    ): HttpResponseData {
        val contentIds = req.url.parameters["content_ids"]
        if (contentIds != null) {
            return when (contentIds) {
                movieRatingKey -> respondJson("""{"items":[$SILO_CONTRACT_MOVIE_JSON]}""")
                episodeRatingKey -> respondJson("""{"items":[$SILO_CONTRACT_EPISODE_JSON]}""")
                showRatingKey ->
                    if (missingParents) {
                        respondJson("""{"items":[]}""")
                    } else {
                        respondJson("""{"items":[$SILO_CONTRACT_SHOW_JSON]}""")
                    }

                else -> respondJson("""{"items":[]}""")
            }
        }
        val items =
            (1..25).joinToString(",") { idx ->
                val epId = if (idx == 6) episodeRatingKey else "silo-ep-other-$idx"
                """{"content_id":"$epId","type":"episode","title":"Pilot","series_id":"$showRatingKey",""" +
                    """"series_title":"Severance","season_number":1,"episode_number":$idx,""" +
                    """"versions":[{"file_id":"f-$idx","library_id":"$showsSectionKey",""" +
                    """"file_size":500000000,"resolution":"1080p","codec_video":"h264","codec_audio":"aac"}]}"""
            }
        return respondJson("""{"items":[$items],"page":{"has_more":false}}""")
    }
}

private val SILO_CONTRACT_SESSIONS_JSON =
    """
    {
      "items": [
        {
          "session_id": "silo-s1",
          "user_id": "u-1",
          "username": "alice",
          "profile_id": "u-1",
          "media_item_id": "silo-movie-101",
          "media_title": "Dune",
          "media_type": "movie",
          "file_duration": 9300,
          "position_seconds": 120,
          "is_paused": false,
          "stream_location": "lan",
          "play_method": "direct",
          "effective_play_method": "direct",
          "source_video_resolution": "2160p",
          "source_video_codec": "hevc",
          "source_audio_codec": "truehd",
          "client_label": "Silo Apple TV",
          "device_id": "atv-1"
        },
        {
          "session_id": "silo-s2",
          "user_id": "u-2",
          "username": "bob",
          "profile_id": "u-2",
          "media_item_id": "silo-ep-202",
          "media_title": "Pilot",
          "media_type": "episode",
          "series_title": "Severance",
          "season_number": 1,
          "episode_number": 1,
          "file_duration": 3000,
          "position_seconds": 600,
          "is_paused": true,
          "stream_location": "wan",
          "play_method": "transcode",
          "effective_play_method": "transcode",
          "video_decision": "transcode",
          "audio_decision": "transcode",
          "transcode_hw_accel": "nvenc",
          "source_video_codec": "hevc",
          "target_video_codec": "h264",
          "source_audio_codec": "dts",
          "target_audio_codec": "aac",
          "subtitle": { "delivery": "burn_in", "codec": "pgs" },
          "client_label": "Silo Web",
          "device_id": "web-2"
        },
        {
          "session_id": "silo-s3",
          "user_id": "u-1",
          "username": "alice",
          "profile_id": "u-1",
          "media_item_id": "silo-clip-301",
          "media_title": "Remux Clip",
          "media_type": "clip",
          "file_duration": 600,
          "position_seconds": 10,
          "is_paused": false,
          "stream_location": "lan",
          "play_method": "remux",
          "effective_play_method": "remux"
        },
        {
          "session_id": "silo-s4",
          "user_id": "u-1",
          "username": "alice",
          "profile_id": "u-1",
          "media_item_id": "silo-track-401",
          "media_title": "Time",
          "media_type": "track",
          "file_duration": 275,
          "position_seconds": 15,
          "is_paused": false,
          "stream_location": "lan",
          "play_method": "direct"
        },
        {
          "session_id": "silo-s5",
          "user_id": "u-2",
          "username": "bob",
          "profile_id": "u-2",
          "media_item_id": "silo-live-501",
          "media_title": "Evening News",
          "media_type": "live_tv",
          "file_duration": 1800,
          "position_seconds": 300,
          "is_paused": false,
          "stream_location": "lan",
          "play_method": "direct"
        }
      ],
      "page": { "has_more": false }
    }
    """.trimIndent()

private val SILO_CONTRACT_HISTORY_JSON =
    """
    {
      "items": [
        {
          "session_id": "silo-hist-1",
          "user_id": "u-1",
          "username": "alice",
          "profile_id": "u-1",
          "profile_name": "alice",
          "media_item_id": "silo-movie-101",
          "media_title": "Dune",
          "media_type": "movie",
          "play_method": "direct_play",
          "started_at": "2026-06-15T18:00:00Z",
          "ended_at": "2026-06-15T20:35:00Z",
          "end_position_seconds": 9300,
          "duration_seconds": 9300,
          "completed": true,
          "measured": true,
          "played_seconds": 9300,
          "library_id": "silo-movies"
        }
      ],
      "page": { "has_more": false }
    }
    """.trimIndent()

private val SILO_CONTRACT_USERS_JSON =
    """
    {
      "items": [
        { "id": "u-1", "username": "alice", "role": "admin", "enabled": true, "library_ids": null },
        { "id": "u-2", "username": "bob", "role": "user", "enabled": true, "library_ids": ["silo-movies"] }
      ],
      "page": { "has_more": false }
    }
    """.trimIndent()

private val SILO_CONTRACT_LIBRARIES_JSON =
    """
    {
      "items": [
        { "id": "silo-movies", "name": "Movies", "type": "movies", "enabled": true },
        { "id": "silo-shows", "name": "TV Shows", "type": "series", "enabled": true },
        { "id": "silo-music", "name": "Music", "type": "music", "enabled": true },
        { "id": "silo-photos", "name": "Photos", "type": "photos", "enabled": true }
      ]
    }
    """.trimIndent()

private val SILO_CONTRACT_MOVIE_JSON =
    """
    {
      "content_id": "silo-movie-101",
      "type": "movie",
      "title": "Dune",
      "year": 2021,
      "genres": ["Sci-Fi"],
      "crew": [{ "name": "Denis Villeneuve", "job": "Director" }],
      "library_ids": ["silo-movies"],
      "poster_url": "/api/v2/artwork/dune-contract.png",
      "versions": [{ "file_id": "f1", "library_id": "silo-movies", "codec_video": "hevc", "resolution": "2160p" }]
    }
    """.trimIndent()

private val SILO_CONTRACT_EPISODE_JSON =
    """
    {
      "content_id": "silo-ep-202",
      "type": "episode",
      "title": "Pilot",
      "library_ids": ["silo-shows"],
      "series_id": "silo-show-200",
      "series_title": "Severance",
      "season_number": 1,
      "episode_number": 1
    }
    """.trimIndent()

private val SILO_CONTRACT_SHOW_JSON =
    """
    {
      "content_id": "silo-show-200",
      "type": "series",
      "title": "Severance",
      "library_ids": ["silo-shows"]
    }
    """.trimIndent()

private const val LIVETV_CONTRACT_URL = "http://livetv.contract.local:9191"
private val LIVETV_CONTRACT_TOKEN = TestCredentials.token(prefix = "livetv", seed = "livetv-contract")

private val LIVE_TV_ONLY_CAPABILITIES =
    MediaServerCapabilities(
        supportsLibraries = false,
        supportsLibraryAccess = false,
        supportsUserRoster = false,
        supportsTermination = false,
        supportsRealtime = false,
        supportsDeepLinks = false,
        supportsMediaChildren = false,
        supportsMediaDetails = false,
        serverSideImageScaling = false,
        supportedMediaTypes = setOf(MediaType.LIVE_TV),
    )

private class SyntheticLiveTvAdapter(
    private val httpClient: HttpClient,
) : MediaServerAdapter {
    override val serverType: String = "livetv"
    override val capabilities: MediaServerCapabilities = LIVE_TV_ONLY_CAPABILITIES

    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> =
        executeGet("/api/health") { body ->
            if (!body.contains("livetv-mid")) {
                MiruError.UpstreamUnavailable(serverType, "Malformed health response").left()
            } else {
                ServerIdentity(
                    machineIdentifier = "livetv-mid",
                    friendlyName = "Contract LiveTV",
                    version = "1.0.0",
                    platform = "Linux",
                ).right()
            }
        }

    override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> =
        executeGet("/api/streams") { body ->
            when {
                body.contains("empty") -> emptyList<ActiveStreamSnapshot>().right()
                body.contains("Evening News") ->
                    listOf(
                        ActiveStreamSnapshot(
                            sessionId = "ltv-1",
                            sessionKey = "ltv-1",
                            state = PlaybackState.PLAYING,
                            viewOffsetMs = 30_000L,
                            media = StreamMedia(ratingKey = "ch-4", mediaType = MediaType.LIVE_TV, title = "Evening News"),
                            user = StreamUser(externalId = "guest", username = "guest"),
                            player =
                                StreamPlayer(
                                    machineIdentifier = "p-tv",
                                    product = "TiviMate",
                                    location = StreamLocation.LAN,
                                    isLocal = true,
                                ),
                            technical = StreamTechnicalInfo(decision = StreamDecision.DIRECT_PLAY),
                        ),
                    ).right()
                else -> MiruError.UpstreamUnavailable(serverType, "Malformed stream payload").left()
            }
        }

    override fun mediaArtworkPath(
        ratingKey: String,
        isBackdrop: Boolean,
    ): String? = null

    override suspend fun fetchArtwork(
        path: String,
        width: Int?,
        height: Int?,
    ): Either<MiruError, ArtworkData> = MiruError.NotFound("Artwork", path).left()

    private suspend fun <T> executeGet(
        path: String,
        parse: (String) -> Either<MiruError, T>,
    ): Either<MiruError, T> =
        Either
            .catch {
                val resp =
                    httpClient.get("$LIVETV_CONTRACT_URL$path") {
                        header(HttpHeaders.Authorization, "Bearer $LIVETV_CONTRACT_TOKEN")
                    }
                resp.status to resp.bodyAsText()
            }.fold(
                ifLeft = { ex ->
                    val sanitized = (ex.message ?: ex::class.simpleName.orEmpty()).replace(LIVETV_CONTRACT_TOKEN, "***")
                    MiruError.UpstreamUnavailable(serverType, sanitized).left()
                },
                ifRight = { (status, body) ->
                    when (status) {
                        HttpStatusCode.Unauthorized, HttpStatusCode.Forbidden ->
                            MiruError.UpstreamAuthError(serverType, "Auth failed").left()
                        HttpStatusCode.OK -> parse(body)
                        else -> MiruError.UpstreamUnavailable(serverType, "HTTP ${status.value}").left()
                    }
                },
            )
}

private object CapabilityRestrictedLiveTvHarness : MediaServerAdapterContractSpec.Harness {
    override val expectedServerType = "livetv"
    override val secretToken = LIVETV_CONTRACT_TOKEN
    override val moviesSectionKey = ""
    override val showsSectionKey = ""
    override val movieRatingKey = ""
    override val episodeRatingKey = ""
    override val seasonRatingKey = ""
    override val showRatingKey = ""
    override val terminateSessionId = "ltv-1"
    override val expectedCapabilities: MediaServerCapabilities = LIVE_TV_ONLY_CAPABILITIES

    override fun assertAuthHeader(request: HttpRequestData) {
        request.headers[HttpHeaders.Authorization] shouldBe "Bearer $LIVETV_CONTRACT_TOKEN"
    }

    override fun assertRecentItemsQueryParams(request: HttpRequestData) = Unit

    override fun createHealthyAdapter(): Pair<MediaServerAdapter, () -> List<HttpRequestData>> {
        val recorded = mutableListOf<HttpRequestData>()
        val engine =
            MockEngine { req ->
                recorded += req
                when (req.url.encodedPath) {
                    "/api/health" -> respondJson("""{"id":"livetv-mid"}""")
                    "/api/streams" -> respondJson("""{"streams":[{"title":"Evening News"}]}""")
                    else -> respond("", HttpStatusCode.NotFound)
                }
            }
        return SyntheticLiveTvAdapter(HttpClient(engine)) to { recorded.toList() }
    }

    override fun createEmptySessionsAdapter(): MediaServerAdapter =
        SyntheticLiveTvAdapter(HttpClient(MockEngine { respondJson("""{"empty":true}""") }))

    override fun createMissingParentDetailsAdapter(): MediaServerAdapter = createHealthyAdapter().first

    override fun createStatusErrorAdapter(status: HttpStatusCode): MediaServerAdapter =
        SyntheticLiveTvAdapter(HttpClient(MockEngine { respond("", status) }))

    override fun createMalformedJsonAdapter(): MediaServerAdapter =
        SyntheticLiveTvAdapter(HttpClient(MockEngine { respondJson("{not-valid") }))

    override fun createIoErrorAdapter(messageWithSecret: String): MediaServerAdapter =
        SyntheticLiveTvAdapter(HttpClient(MockEngine { throw IOException(messageWithSecret) }))
}

private const val OPENSUBSONIC_CONTRACT_URL = "http://opensubsonic.contract.local:4533"
private const val OPENSUBSONIC_CONTRACT_USER = "alice"
private const val OPENSUBSONIC_CONTRACT_PASSWORD = "subsonic-contract-secret-pw-4533"

private object OpenSubsonicContractHarness : MediaServerAdapterContractSpec.Harness {
    override val expectedServerType = MediaServerProviderCatalog.OPENSUBSONIC
    override val expectedCapabilities: MediaServerCapabilities = OpenSubsonicMediaServerProvider.CAPABILITIES
    override val secretToken = OPENSUBSONIC_CONTRACT_PASSWORD
    override val moviesSectionKey = "1"
    override val showsSectionKey = "1"
    override val musicSectionKey = "1"
    override val movieRatingKey = "track:trk-1"
    override val episodeRatingKey = "track:trk-1"
    override val seasonRatingKey = "album:alb-1"
    override val showRatingKey = "artist:art-1"
    override val artistRatingKey = "artist:art-1"
    override val albumRatingKey = "album:alb-1"
    override val trackRatingKey = "track:trk-1"
    override val terminateSessionId = "subsonic-sess-1"
    override val supportsPlatformIdentity: Boolean = false
    override val supportsSingleRequestHealthCheck: Boolean = false
    override val mapsHttp403ToForbidden: Boolean = true

    override fun assertAuthHeader(request: HttpRequestData) {
        request.url.parameters["u"] shouldBe OPENSUBSONIC_CONTRACT_USER
        request.url.parameters["t"].shouldNotBeNull().isNotBlank() shouldBe true
        request.url.parameters["s"].shouldNotBeNull().isNotBlank() shouldBe true
        request.url.parameters["p"].shouldBeNull()
        request.url.parameters["f"] shouldBe "json"
    }

    override fun assertRecentItemsQueryParams(request: HttpRequestData) {
        request.url.parameters["type"] shouldBe "newest"
        request.url.parameters["offset"] shouldBe "0"
        request.url.parameters["size"] shouldBe "2"
        request.url.parameters["musicFolderId"] shouldBe "1"
    }

    override fun createHealthyAdapter(): Pair<MediaServerAdapter, () -> List<HttpRequestData>> {
        val recorded = mutableListOf<HttpRequestData>()
        val engine =
            MockEngine { req ->
                recorded += req
                handleOpenSubsonicRequest(req)
            }
        val adapter =
            OpenSubsonicMediaServerAdapter(
                baseUrl = OPENSUBSONIC_CONTRACT_URL,
                credentials = ServerCredentials.UsernamePassword(OPENSUBSONIC_CONTRACT_USER, OPENSUBSONIC_CONTRACT_PASSWORD),
                httpClient = createSubsonicHttpClient(engine = engine),
            )
        return adapter to { recorded.toList() }
    }

    override fun createEmptySessionsAdapter(): MediaServerAdapter =
        buildSimpleAdapter {
            respondJson("""{"subsonic-response":{"status":"ok","version":"1.16.1","nowPlaying":{"entry":[]}}}""")
        }

    override fun createMissingParentDetailsAdapter(): MediaServerAdapter = createHealthyAdapter().first

    override fun createStatusErrorAdapter(status: HttpStatusCode): MediaServerAdapter =
        buildSimpleAdapter { respond("", status = status) }

    override fun createMalformedJsonAdapter(): MediaServerAdapter =
        buildSimpleAdapter { respondJson("{not-valid-json") }

    override fun createIoErrorAdapter(messageWithSecret: String): MediaServerAdapter =
        buildSimpleAdapter { throw IOException(messageWithSecret) }

    private fun buildSimpleAdapter(
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ): MediaServerAdapter =
        OpenSubsonicMediaServerAdapter(
            baseUrl = OPENSUBSONIC_CONTRACT_URL,
            credentials = ServerCredentials.UsernamePassword(OPENSUBSONIC_CONTRACT_USER, OPENSUBSONIC_CONTRACT_PASSWORD),
            httpClient = createSubsonicHttpClient(engine = MockEngine { req -> handler(req) }),
        )

    private fun MockRequestHandleScope.handleOpenSubsonicRequest(req: HttpRequestData): HttpResponseData =
        when (req.url.encodedPath) {
            "/rest/ping" ->
                respondJson(
                    """{"subsonic-response":{"status":"ok","version":"1.16.1",""" +
                        """"type":"gonic","serverVersion":"0.16.4","openSubsonic":true}}""",
                )

            "/rest/getOpenSubsonicExtensions" ->
                respondJson(
                    """{"subsonic-response":{"status":"ok","version":"1.16.1",""" +
                        """"openSubsonicExtensions":[{"name":"apiKeyAuthentication","versions":[1]}]}}""",
                )

            "/rest/getNowPlaying" ->
                respondJson(
                    """{"subsonic-response":{"status":"ok","version":"1.16.1","nowPlaying":{"entry":[""" +
                        """{"id":"trk-1","title":"Time","album":"Inception OST","albumId":"alb-1",""" +
                        """"artist":"Hans Zimmer","artistId":"art-1","duration":275,"suffix":"flac",""" +
                        """"bitRate":980,"username":"alice","minutesAgo":1,"playerId":1,"playerName":"Symfonium"}]}}}""",
                )

            "/rest/getUsers" ->
                respondJson(
                    """{"subsonic-response":{"status":"ok","version":"1.16.1","users":{"user":[""" +
                        """{"username":"alice","email":"alice@example.test","adminRole":true,"folder":[1]},""" +
                        """{"username":"bob","email":"bob@example.test","adminRole":false,"folder":[1]}]}}}""",
                )

            "/rest/getMusicFolders" ->
                respondJson(
                    """{"subsonic-response":{"status":"ok","version":"1.16.1",""" +
                        """"musicFolders":{"musicFolder":[{"id":1,"name":"Music"}]}}}""",
                )

            "/rest/getAlbumList2" ->
                respondJson(
                    """{"subsonic-response":{"status":"ok","version":"1.16.1","albumList2":{"album":[""" +
                        """{"id":"alb-1","name":"Inception OST","artist":"Hans Zimmer","artistId":"art-1",""" +
                        """"year":2010,"songCount":12,"duration":2950,"genre":"Soundtrack"},""" +
                        """{"id":"alb-2","name":"Interstellar OST","artist":"Hans Zimmer","artistId":"art-1",""" +
                        """"year":2014,"songCount":16,"duration":4300,"genre":"Soundtrack"}]}}}""",
                )

            "/rest/getArtist" ->
                respondJson(
                    """{"subsonic-response":{"status":"ok","version":"1.16.1","artist":{"id":"art-1",""" +
                        """"name":"Hans Zimmer","albumCount":2,"album":[{"id":"alb-1","name":"Inception OST",""" +
                        """"artist":"Hans Zimmer","artistId":"art-1"}]}}}""",
                )

            "/rest/getAlbum" ->
                respondJson(
                    """{"subsonic-response":{"status":"ok","version":"1.16.1","album":{"id":"alb-1",""" +
                        """"name":"Inception OST","artist":"Hans Zimmer","artistId":"art-1","year":2010,""" +
                        """"genre":"Soundtrack","songCount":1,"song":[{"id":"trk-1","title":"Time",""" +
                        """"album":"Inception OST","albumId":"alb-1","artist":"Hans Zimmer","artistId":"art-1",""" +
                        """"duration":275,"suffix":"flac","bitRate":980,"size":32000000}]}}}""",
                )

            "/rest/getSong" ->
                respondJson(
                    """{"subsonic-response":{"status":"ok","version":"1.16.1","song":{"id":"trk-1",""" +
                        """"title":"Time","album":"Inception OST","albumId":"alb-1","artist":"Hans Zimmer",""" +
                        """"artistId":"art-1","duration":275,"suffix":"flac","bitRate":980,"size":32000000}}}""",
                )

            "/rest/getCoverArt" ->
                respond(byteArrayOf(1, 2, 3, 4), headers = headersOf(HttpHeaders.ContentType, "image/png"))

            else -> respond("", status = HttpStatusCode.NotFound)
        }
}

private const val NAVIDROME_CONTRACT_URL = "http://navidrome.contract.local:4533"
private const val NAVIDROME_CONTRACT_USER = "alice"
private const val NAVIDROME_CONTRACT_PASSWORD = "navidrome-contract-secret-pw-99"
private const val NAVIDROME_CONTRACT_JWT = "nd-contract-jwt-token-abc"

private object NavidromeContractHarness : MediaServerAdapterContractSpec.Harness {
    override val expectedServerType = MediaServerProviderCatalog.NAVIDROME
    override val expectedCapabilities: MediaServerCapabilities = NavidromeMediaServerProvider.CAPABILITIES
    override val secretToken = NAVIDROME_CONTRACT_PASSWORD
    override val moviesSectionKey = "1"
    override val showsSectionKey = "1"
    override val musicSectionKey = "1"
    override val movieRatingKey = "track:trk-1"
    override val episodeRatingKey = "track:trk-1"
    override val seasonRatingKey = "album:alb-1"
    override val showRatingKey = "artist:art-1"
    override val artistRatingKey = "artist:art-1"
    override val albumRatingKey = "album:alb-1"
    override val trackRatingKey = "track:trk-1"
    override val terminateSessionId = "nd-sess-1"
    override val supportsPlatformIdentity: Boolean = false
    override val supportsSingleRequestHealthCheck: Boolean = false
    override val mapsHttp403ToForbidden: Boolean = true

    override fun assertAuthHeader(request: HttpRequestData) {
        when {
            request.url.encodedPath == "/auth/login" -> Unit
            request.url.encodedPath.startsWith("/api/") ->
                request.headers[NAVIDROME_AUTH_HEADER] shouldBe "Bearer $NAVIDROME_CONTRACT_JWT"

            else -> {
                request.url.parameters["u"] shouldBe NAVIDROME_CONTRACT_USER
                request.url.parameters["t"].shouldNotBeNull().isNotBlank() shouldBe true
                request.url.parameters["s"].shouldNotBeNull().isNotBlank() shouldBe true
                request.url.parameters["p"].shouldBeNull()
            }
        }
    }

    override fun assertRecentItemsQueryParams(request: HttpRequestData) {
        request.url.parameters["_sort"] shouldBe "createdAt"
        request.url.parameters["_order"] shouldBe "DESC"
        request.url.parameters["_start"] shouldBe "0"
        request.url.parameters["_end"] shouldBe "2"
    }

    override fun createHealthyAdapter(): Pair<MediaServerAdapter, () -> List<HttpRequestData>> {
        val recorded = mutableListOf<HttpRequestData>()
        val engine =
            MockEngine { req ->
                recorded += req
                handleNavidromeRequest(req)
            }
        val adapter =
            NavidromeMediaServerAdapter(
                baseUrl = NAVIDROME_CONTRACT_URL,
                credentials = ServerCredentials.UsernamePassword(NAVIDROME_CONTRACT_USER, NAVIDROME_CONTRACT_PASSWORD),
                httpClient = createNavidromeHttpClient(engine = engine),
            )
        return adapter to { recorded.toList() }
    }

    override fun createEmptySessionsAdapter(): MediaServerAdapter =
        buildSimpleAdapter { req ->
            if (req.url.encodedPath == "/auth/login") {
                respondLogin()
            } else {
                respondJson("""{"subsonic-response":{"status":"ok","version":"1.16.1","nowPlaying":{"entry":[]}}}""")
            }
        }

    override fun createMissingParentDetailsAdapter(): MediaServerAdapter = createHealthyAdapter().first

    override fun createStatusErrorAdapter(status: HttpStatusCode): MediaServerAdapter =
        buildSimpleAdapter { req ->
            if (req.url.encodedPath == "/auth/login" && status != HttpStatusCode.Unauthorized && status != HttpStatusCode.Forbidden) {
                respondLogin()
            } else {
                respond("", status = status)
            }
        }

    override fun createMalformedJsonAdapter(): MediaServerAdapter =
        buildSimpleAdapter { req ->
            if (req.url.encodedPath == "/auth/login") {
                respondLogin()
            } else {
                respondJson("{not-valid-json")
            }
        }

    override fun createIoErrorAdapter(messageWithSecret: String): MediaServerAdapter =
        buildSimpleAdapter { throw IOException(messageWithSecret) }

    private fun buildSimpleAdapter(
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ): MediaServerAdapter =
        NavidromeMediaServerAdapter(
            baseUrl = NAVIDROME_CONTRACT_URL,
            credentials = ServerCredentials.UsernamePassword(NAVIDROME_CONTRACT_USER, NAVIDROME_CONTRACT_PASSWORD),
            httpClient = createNavidromeHttpClient(engine = MockEngine { req -> handler(req) }),
        )

    private fun MockRequestHandleScope.respondLogin(): HttpResponseData =
        respondJson(
            """{"id":"u1","username":"$NAVIDROME_CONTRACT_USER","name":"Alice","isAdmin":true,""" +
                """"token":"$NAVIDROME_CONTRACT_JWT","subsonicSalt":"ndsalt","subsonicToken":"ndtok"}""",
        )

    private fun MockRequestHandleScope.handleNavidromeRequest(req: HttpRequestData): HttpResponseData =
        when (req.url.encodedPath) {
            "/auth/login" -> respondLogin()

            "/api/keepalive/keepalive" -> respondJson("""{"response":"ok","id":"keepalive"}""")

            "/api/user" ->
                respondJson(
                    """[{"id":"u1","userName":"alice","name":"Alice","email":"alice@example.test","isAdmin":true},""" +
                        """{"id":"u2","userName":"bob","name":"Bob","email":"bob@example.test",""" +
                        """"isAdmin":false,"libraries":[{"id":1,"name":"Music"}]}]""",
                )

            "/api/album" ->
                respond(
                    content =
                        """[{"id":"alb-1","name":"Inception OST","albumArtist":"Hans Zimmer","albumArtistId":"art-1",""" +
                            """"maxYear":2010,"songCount":12,"duration":2950.0,"size":420000000,"genre":"Soundtrack"},""" +
                            """{"id":"alb-2","name":"Interstellar OST","albumArtist":"Hans Zimmer","albumArtistId":"art-1",""" +
                            """"maxYear":2014,"songCount":16,"duration":4300.0,"size":510000000,"genre":"Soundtrack"}]""",
                    status = HttpStatusCode.OK,
                    headers =
                        headersOf(
                            HttpHeaders.ContentType to listOf(ContentType.Application.Json.toString()),
                            NAVIDROME_TOTAL_COUNT_HEADER to listOf("2"),
                        ),
                )

            "/api/artist/art-1" ->
                respondJson("""{"id":"art-1","name":"Hans Zimmer","albumCount":2,"songCount":28,"size":930000000}""")

            "/api/album/alb-1" ->
                respondJson(
                    """{"id":"alb-1","name":"Inception OST","albumArtist":"Hans Zimmer","albumArtistId":"art-1",""" +
                        """"maxYear":2010,"songCount":12,"duration":2950.0,"size":420000000,"genre":"Soundtrack"}""",
                )

            "/api/song/trk-1" ->
                respondJson(
                    """{"id":"trk-1","title":"Time","album":"Inception OST","albumId":"alb-1",""" +
                        """"artist":"Hans Zimmer","artistId":"art-1","year":2010,"duration":275.0,""" +
                        """"size":32000000,"suffix":"flac","bitRate":980,"channels":2,"libraryId":1}""",
                )

            "/rest/ping" ->
                respondJson(
                    """{"subsonic-response":{"status":"ok","version":"1.16.1",""" +
                        """"type":"navidrome","serverVersion":"0.55.2","openSubsonic":true}}""",
                )

            "/rest/getOpenSubsonicExtensions" ->
                respondJson(
                    """{"subsonic-response":{"status":"ok","version":"1.16.1",""" +
                        """"openSubsonicExtensions":[{"name":"apiKeyAuthentication","versions":[1]}]}}""",
                )

            "/rest/getNowPlaying" ->
                respondJson(
                    """{"subsonic-response":{"status":"ok","version":"1.16.1","nowPlaying":{"entry":[""" +
                        """{"id":"trk-1","title":"Time","album":"Inception OST","albumId":"alb-1",""" +
                        """"artist":"Hans Zimmer","artistId":"art-1","duration":275,"suffix":"flac",""" +
                        """"bitRate":980,"username":"alice","minutesAgo":1,"playerId":1,"playerName":"Feishin"}]}}}""",
                )

            "/rest/getMusicFolders" ->
                respondJson(
                    """{"subsonic-response":{"status":"ok","version":"1.16.1",""" +
                        """"musicFolders":{"musicFolder":[{"id":1,"name":"Music"}]}}}""",
                )

            "/rest/getCoverArt" ->
                respond(byteArrayOf(1, 2, 3, 4), headers = headersOf(HttpHeaders.ContentType, "image/png"))

            else -> respond("", status = HttpStatusCode.NotFound)
        }
}

private const val DISPATCHARR_CONTRACT_URL = "http://dispatcharr.contract.local:9191"
private val DISPATCHARR_CONTRACT_KEY = TestCredentials.apiKey(seed = "dispatcharr-contract")

private object DispatcharrContractHarness : MediaServerAdapterContractSpec.Harness {
    override val expectedServerType = MediaServerProviderCatalog.DISPATCHARR
    override val expectedCapabilities: MediaServerCapabilities =
        DispatcharrMediaServerProvider.CAPABILITIES.copy(supportsRealtime = false)
    override val secretToken = DISPATCHARR_CONTRACT_KEY
    override val moviesSectionKey = ""
    override val showsSectionKey = ""
    override val movieRatingKey = "channel:ch-1"
    override val episodeRatingKey = "channel:ch-1"
    override val seasonRatingKey = "channel:ch-1"
    override val showRatingKey = "channel:ch-1"
    override val terminateSessionId = "ch-1:c-1"
    override val supportsPlatformIdentity: Boolean = false
    override val supportsSingleRequestHealthCheck: Boolean = false
    override val supportsVodTranscodeTelemetry: Boolean = false

    override fun assertAuthHeader(request: HttpRequestData) {
        if (request.url.encodedPath != "/api/core/version/") {
            request.headers["X-API-Key"] shouldBe DISPATCHARR_CONTRACT_KEY
        }
    }

    override fun assertRecentItemsQueryParams(request: HttpRequestData) = Unit

    override fun createHealthyAdapter(): Pair<MediaServerAdapter, () -> List<HttpRequestData>> {
        val recorded = mutableListOf<HttpRequestData>()
        val engine =
            MockEngine { req ->
                recorded += req
                when (req.url.encodedPath) {
                    "/proxy/stats/" ->
                        respondJson(
                            """{"live":{"count":1,"channels":[{"channel_id":"ch-1","stream_name":"Channel 4",""" +
                                """"video_codec":"h264","audio_codec":"aac","resolution":"1920x1080",""" +
                                """"clients":[{"client_id":"c-1","ip_address":"192.168.1.50","user_agent":"TiviMate/4.7"}]}]},""" +
                                """"vod":{"vod_connections":[""" +
                                """{"content_type":"movie","content_uuid":"mov-1","content_name":"Dune",""" +
                                """"content_metadata":{"duration_secs":9300,"year":2021},"connection_count":1,""" +
                                """"connections":[{"content_type":"movie","content_uuid":"mov-1","content_name":"Dune",""" +
                                """"client_id":"vod-m1","client_ip":"192.168.1.51","user_agent":"Infuse/7.7",""" +
                                """"position_seconds":120,"content_metadata":{"duration_secs":9300,"year":2021}}]},""" +
                                """{"content_type":"episode","content_uuid":"ep-1","content_name":"Severance - Pilot",""" +
                                """"content_metadata":{"series_name":"Severance","episode_name":"Pilot",""" +
                                """"season_number":1,"episode_number":1,"duration_secs":3000},"connection_count":1,""" +
                                """"connections":[{"content_type":"episode","content_uuid":"ep-1",""" +
                                """"content_name":"Severance - Pilot","client_id":"vod-e1","client_ip":"203.0.113.10",""" +
                                """"user_agent":"VLC/3.0","position_seconds":60,"content_metadata":{"series_name":"Severance",""" +
                                """"episode_name":"Pilot","season_number":1,"episode_number":1,"duration_secs":3000}}]}""" +
                                """]},"catchup":{"timeshift_sessions":[]}}""",
                        )

                    "/proxy/ts/status" ->
                        respondJson(
                            """{"count":1,"channels":[{"channel_id":"ch-1","stream_name":"Channel 4",""" +
                                """"video_codec":"h264","audio_codec":"aac","resolution":"1920x1080",""" +
                                """"clients":[{"client_id":"c-1","ip_address":"192.168.1.50","user_agent":"TiviMate/4.7"}]}]}""",
                        )

                    "/api/core/version/" -> respondJson("""{"version":"0.14.0"}""")

                    "/api/channels/channels/" ->
                        respondJson("""[{"id":1,"uuid":"ch-1","name":"Channel 4","channel_number":4,"logo_id":12}]""")

                    "/api/epg/current-programs/" ->
                        respondJson("""[{"channel_uuid":"ch-1","title":"Evening News"}]""")

                    "/api/accounts/users/" ->
                        respondJson(
                            """[{"id":1,"username":"alice","email":"alice@example.test",""" +
                                """"user_level":10,"is_staff":true,"is_superuser":true},""" +
                                """{"id":2,"username":"bob","email":"bob@example.test",""" +
                                """"user_level":0,"is_staff":false,"is_superuser":false}]""",
                        )

                    "/proxy/ts/stop_client/ch-1" ->
                        respondJson(
                            """{"message":"Client stop request processed","channel_id":"ch-1","client_id":"c-1"}""",
                        )

                    else -> respond("", status = HttpStatusCode.NotFound)
                }
            }
        val adapter =
            DispatcharrMediaServerAdapter(
                baseUrl = DISPATCHARR_CONTRACT_URL,
                credentials = ServerCredentials.Token(DISPATCHARR_CONTRACT_KEY),
                httpClient = createDispatcharrHttpClient(engine = engine),
            )
        return adapter to { recorded.toList() }
    }

    override fun createEmptySessionsAdapter(): MediaServerAdapter =
        buildSimpleAdapter {
            respondJson("""{"live":{"count":0,"channels":[]},"vod":{"vod_connections":[]},"catchup":{"timeshift_sessions":[]}}""")
        }

    override fun createMissingParentDetailsAdapter(): MediaServerAdapter = createHealthyAdapter().first

    override fun createStatusErrorAdapter(status: HttpStatusCode): MediaServerAdapter =
        buildSimpleAdapter { respond("", status = status) }

    override fun createMalformedJsonAdapter(): MediaServerAdapter =
        buildSimpleAdapter { respondJson("{not-valid-json") }

    override fun createIoErrorAdapter(messageWithSecret: String): MediaServerAdapter =
        buildSimpleAdapter { throw IOException(messageWithSecret) }

    private fun buildSimpleAdapter(
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ): MediaServerAdapter =
        DispatcharrMediaServerAdapter(
            baseUrl = DISPATCHARR_CONTRACT_URL,
            credentials = ServerCredentials.Token(DISPATCHARR_CONTRACT_KEY),
            httpClient = createDispatcharrHttpClient(engine = MockEngine { req -> handler(req) }),
        )
}
