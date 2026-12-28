package app.hononeko.miru.adapter.plex

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.ArtworkFetchOptions
import app.hononeko.miru.adapter.LibraryItemType
import app.hononeko.miru.adapter.MediaDetailsCapability
import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.MediaUserLibraryAccess
import app.hononeko.miru.adapter.PlaybackState
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.StreamDecision
import app.hononeko.miru.adapter.StreamLocation
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamFailureReason
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import java.util.concurrent.atomic.AtomicInteger

private const val TEST_PLEX_URL = "http://plex.local:32400"
private const val TEST_PLEX_TV_URL = "https://plex.tv"
private const val TEST_TOKEN = "super-secret-plex-token-xyz"

private fun jsonHeaders() = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())

private fun MockRequestHandleScope.respondJson(
    json: String,
    status: HttpStatusCode = HttpStatusCode.OK,
): HttpResponseData = respond(content = json, status = status, headers = jsonHeaders())

private fun MockRequestHandleScope.respondXml(xml: String): HttpResponseData =
    respond(
        content = xml,
        status = HttpStatusCode.OK,
        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Xml.toString()),
    )

private fun assertTokenHeaderAndSafeUrl(request: HttpRequestData) {
    request.headers["X-Plex-Token"] shouldBe TEST_TOKEN
    request.url.toString() shouldNotContain TEST_TOKEN
    request.url.parameters["X-Plex-Token"] shouldBe null
}

private fun adapterWithMock(
    plexTvBaseUrl: String? = null,
    clock: () -> Long = { System.currentTimeMillis() },
    handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
): Pair<PlexMediaServerAdapter, MutableList<HttpRequestData>> {
    val recorded = mutableListOf<HttpRequestData>()
    val engine =
        MockEngine { request ->
            recorded += request
            assertTokenHeaderAndSafeUrl(request)
            handler(request)
        }
    val client = createPlexHttpClient(engine = engine)
    val adapter =
        PlexMediaServerAdapter(
            config = PlexConfig(baseUrl = TEST_PLEX_URL, token = TEST_TOKEN),
            httpClient = client,
            plexTvBaseUrl = plexTvBaseUrl,
            clock = clock,
        )
    return adapter to recorded
}

class PlexMediaServerAdapterTest :
    FunSpec({
        test("checkHealth returns ServerIdentity and sends token exclusively via header") {
            val (adapter, requests) =
                adapterWithMock { request ->
                    request.url.encodedPath shouldBe "/"
                    request.headers[HttpHeaders.Accept] shouldBe ContentType.Application.Json.toString()
                    respondJson(PlexFixtures.serverRootJson)
                }

            adapter.serverType shouldBe "plex"
            val identity = adapter.checkHealth().shouldBeRight()
            identity.machineIdentifier shouldBe "abc123machine"
            identity.friendlyName shouldBe "KerrLab Plex"
            identity.version shouldBe "1.41.3.9314-a0bfb8370"
            identity.platform shouldBe "Linux"
            requests shouldHaveSize 1
        }

        test("fetchActiveSessions handles empty, movie, episode HW transcode, music, and Live TV") {
            val payloads =
                listOf(
                    PlexFixtures.emptySessionsJson,
                    PlexFixtures.movieDirectPlayLanJson,
                    PlexFixtures.episodeHwTranscodeWanJson,
                    PlexFixtures.musicTrackJson,
                    PlexFixtures.liveTvMissingFieldsJson,
                )
            var index = 0
            val (adapter, _) =
                adapterWithMock { request ->
                    when (request.url.encodedPath) {
                        "/status/sessions" -> respondJson(payloads[index++])
                        "/library/metadata/54321" -> respondJson(PlexFixtures.episodeMetadataDetailsJson)
                        else -> error("Unexpected request ${request.url.encodedPath}")
                    }
                }

            adapter.fetchActiveSessions().shouldBeRight().shouldBeEmpty()

            val movie = adapter.fetchActiveSessions().shouldBeRight().single()
            movie.media.mediaType shouldBe MediaType.MOVIE
            movie.technical.decision shouldBe StreamDecision.DIRECT_PLAY
            movie.player.location shouldBe StreamLocation.LAN

            val episode = adapter.fetchActiveSessions().shouldBeRight().single()
            episode.media.mediaType shouldBe MediaType.EPISODE
            episode.technical.decision shouldBe StreamDecision.TRANSCODE
            episode.technical.isHwTranscode shouldBe true
            episode.player.location shouldBe StreamLocation.WAN
            // Filled in from the library item, since the session describes the transcoded output.
            episode.technical.container shouldBe "mkv"
            episode.technical.videoCodec shouldBe "hevc"
            episode.technical.transcodeVideoCodec shouldBe "h264"

            val track = adapter.fetchActiveSessions().shouldBeRight().single()
            track.media.mediaType shouldBe MediaType.TRACK
            track.technical.audioCodec shouldBe "flac"

            val live = adapter.fetchActiveSessions().shouldBeRight().single()
            live.media.mediaType shouldBe MediaType.LIVE_TV
            live.media.durationMs shouldBe null
            live.player.location shouldBe StreamLocation.LAN
        }

        test("looks up a converting session's source file once per item and retries a failed lookup later") {
            var nowMs = 1_000_000L
            var metadataFails = true
            val (adapter, requests) =
                adapterWithMock(clock = { nowMs }) { request ->
                    when (request.url.encodedPath) {
                        "/status/sessions" -> respondJson(PlexFixtures.episodeHwTranscodeWanJson)
                        "/library/metadata/54321" ->
                            if (metadataFails) {
                                respondJson("{}", HttpStatusCode.InternalServerError)
                            } else {
                                respondJson(PlexFixtures.episodeMetadataDetailsJson)
                            }
                        else -> error("Unexpected request ${request.url.encodedPath}")
                    }
                }
            fun metadataRequests() = requests.count { it.url.encodedPath == "/library/metadata/54321" }

            // A failed lookup leaves the source unknown and is not retried right away.
            adapter.fetchActiveSessions().shouldBeRight().single().technical.container shouldBe null
            adapter.fetchActiveSessions().shouldBeRight()
            metadataRequests() shouldBe 1

            // After the retry delay it is looked up again; a successful result is then reused until TTL expires.
            metadataFails = false
            nowMs += 5L * 60L * 1000L
            adapter.fetchActiveSessions().shouldBeRight().single().technical.container shouldBe "mkv"
            adapter.fetchActiveSessions().shouldBeRight().single().technical.audioCodec shouldBe "eac3"
            metadataRequests() shouldBe 2

            // After the 1-hour cache TTL elapses, metadata is refreshed so replaced files are picked up.
            nowMs += 60L * 60L * 1000L
            adapter.fetchActiveSessions().shouldBeRight().single().technical.container shouldBe "mkv"
            metadataRequests() shouldBe 3
        }

        test("matches the playing Media version for multi-version items and skips lookup when source specs are already known") {
            val multiVersionSessionJson =
                """
                {
                  "MediaContainer": {
                    "size": 2,
                    "Metadata": [
                      {
                        "sessionKey": "20",
                        "ratingKey": "9001",
                        "type": "movie",
                        "title": "Dune",
                        "Media": [
                          {
                            "id": "200",
                            "selected": true,
                            "container": "mpegts",
                            "videoCodec": "h264",
                            "audioCodec": "aac",
                            "Part": [{ "decision": "transcode" }]
                          }
                        ],
                        "User": { "id": "2002", "title": "yuki" },
                        "Player": { "machineIdentifier": "p1", "product": "Plex Web", "state": "playing" },
                        "TranscodeSession": {
                          "videoDecision": "transcode",
                          "audioDecision": "transcode",
                          "videoCodec": "h264",
                          "audioCodec": "aac",
                          "container": "mpegts"
                        }
                      },
                      {
                        "sessionKey": "21",
                        "ratingKey": "9002",
                        "type": "movie",
                        "title": "Already Known",
                        "Media": [
                          {
                            "id": "300",
                            "selected": true,
                            "container": "mkv",
                            "videoCodec": "hevc",
                            "audioCodec": "eac3",
                            "Part": [{ "decision": "copy", "container": "mkv" }]
                          }
                        ],
                        "User": { "id": "2002", "title": "yuki" },
                        "Player": { "machineIdentifier": "p2", "product": "Plex Web", "state": "playing" }
                      }
                    ]
                  }
                }
                """.trimIndent()
            val multiVersionMetadataJson =
                """
                {
                  "MediaContainer": {
                    "size": 1,
                    "Metadata": [
                      {
                        "ratingKey": "9001",
                        "type": "movie",
                        "title": "Dune",
                        "Media": [
                          { "id": "100", "container": "mkv", "videoCodec": "hevc", "audioCodec": "truehd" },
                          { "id": "200", "container": "mp4", "videoCodec": "av1", "audioCodec": "dts" }
                        ]
                      }
                    ]
                  }
                }
                """.trimIndent()

            val (adapter, requests) =
                adapterWithMock { request ->
                    when (request.url.encodedPath) {
                        "/status/sessions" -> respondJson(multiVersionSessionJson)
                        "/library/metadata/9001" -> respondJson(multiVersionMetadataJson)
                        else -> error("Unexpected request ${request.url.encodedPath}")
                    }
                }

            val sessions = adapter.fetchActiveSessions().shouldBeRight()
            sessions shouldHaveSize 2
            val multi = sessions.first { it.media.ratingKey == "9001" }
            multi.technical.container shouldBe "mp4"
            multi.technical.videoCodec shouldBe "av1"
            multi.technical.audioCodec shouldBe "dts"

            // Session 9002 was DIRECT_STREAM without a TranscodeSession and already had all source fields.
            requests.count { it.url.encodedPath == "/library/metadata/9002" } shouldBe 0
        }

        test("withSourceSpecs fills source videoResolution, audioChannels, hdrToneMapped, and subtitleCodec for Plex transcodes") {
            val transcodeSessionJson =
                """
                {
                  "MediaContainer": {
                    "size": 1,
                    "Metadata": [
                      {
                        "ratingKey": "9100",
                        "sessionKey": "sess-hdr",
                        "type": "movie",
                        "title": "Dune",
                        "Media": [
                          {
                            "id": "500",
                            "selected": "1",
                            "videoResolution": "1080",
                            "container": "mpegts",
                            "videoCodec": "h264",
                            "audioCodec": "aac",
                            "audioChannels": 2,
                            "Part": [
                              {
                                "id": "501",
                                "selected": "1",
                                "Stream": [
                                  { "streamType": 1, "selected": "1", "codec": "h264", "decision": "transcode", "height": 1080 },
                                  { "streamType": 2, "selected": "1", "codec": "aac", "decision": "transcode", "channels": 2 },
                                  { "streamType": 3, "selected": "1", "codec": "pgs", "decision": "burn" }
                                ]
                              }
                            ]
                          }
                        ],
                        "TranscodeSession": {
                          "videoDecision": "transcode",
                          "audioDecision": "transcode",
                          "subtitleDecision": "burn",
                          "videoCodec": "h264",
                          "audioCodec": "aac",
                          "audioChannels": 2,
                          "container": "mpegts"
                        },
                        "User": { "id": "10", "title": "alice" },
                        "Player": { "machineIdentifier": "roku-1", "product": "Plex for Roku", "platform": "Roku", "state": "playing" }
                      }
                    ]
                  }
                }
                """.trimIndent()
            val sourceMetadataJson =
                """
                {
                  "MediaContainer": {
                    "size": 1,
                    "Metadata": [
                      {
                        "ratingKey": "9100",
                        "type": "movie",
                        "title": "Dune",
                        "Media": [
                          {
                            "id": "500",
                            "container": "mkv",
                            "videoResolution": "4k",
                            "videoCodec": "hevc",
                            "audioCodec": "truehd",
                            "audioChannels": 8,
                            "Part": [
                              {
                                "id": "501",
                                "Stream": [
                                  { "streamType": 1, "codec": "hevc", "colorTrc": "smpte2084", "DOVIPresent": true },
                                  { "streamType": 2, "codec": "truehd", "channels": 8 }
                                ]
                              }
                            ]
                          }
                        ]
                      }
                    ]
                  }
                }
                """.trimIndent()

            val (adapter, _) =
                adapterWithMock { request ->
                    when (request.url.encodedPath) {
                        "/status/sessions" -> respondJson(transcodeSessionJson)
                        "/library/metadata/9100" -> respondJson(sourceMetadataJson)
                        else -> error("Unexpected request ${request.url.encodedPath}")
                    }
                }

            val stream = adapter.fetchActiveSessions().shouldBeRight().single()
            stream.technical.videoResolution shouldBe "4k"
            stream.technical.transcodeVideoResolution shouldBe "1080"
            stream.technical.audioChannels shouldBe 8
            stream.technical.transcodeAudioChannels shouldBe 2
            stream.technical.subtitleCodec shouldBe "pgs"
            stream.technical.subtitleDecision shouldBe "burn"
            stream.technical.hdrToneMapped shouldBe true
        }

        test("normalizes local admin User.id == 1 consistently via /accounts and optional plex.tv") {
            val (onlineAdapter, onlineRequests) =
                adapterWithMock(plexTvBaseUrl = TEST_PLEX_TV_URL) { request ->
                    when (request.url.host) {
                        "plex.tv" -> {
                            request.headers["X-Plex-Client-Identifier"] shouldBe "miru"
                            when (request.url.encodedPath) {
                                "/api/v2/user" -> respondJson(PlexFixtures.plexTvUserJson)
                                "/api/users" ->
                                    respond(
                                        content = PlexFixtures.plexTvUsersXml,
                                        status = HttpStatusCode.OK,
                                        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Xml.toString()),
                                    )
                                else -> error("Unexpected plex.tv path: ${request.url}")
                            }
                        }

                        else ->
                            when (request.url.encodedPath) {
                                "/accounts" -> respondJson(PlexFixtures.accountsJson)
                                "/status/sessions" -> respondJson(PlexFixtures.localOwnerSessionJson)
                                else -> error("Unexpected PMS path: ${request.url}")
                            }
                    }
                }

            val users = onlineAdapter.fetchUsers().shouldBeRight()
            users shouldHaveSize 3
            val owner = users.first { it.isAdmin }
            owner.externalId shouldBe "99887766"
            owner.username shouldBe "kerrlab"
            owner.email shouldBe "alex@kerrlab.app"
            val shared = users.first { it.externalId == "2002" }
            shared.username shouldBe "yuki"
            shared.email shouldBe "yuki@example.com"
            shared.thumbUrl shouldBe "https://plex.tv/users/yuki/avatar"

            val session = onlineAdapter.fetchActiveSessions().shouldBeRight().single()
            session.user.externalId shouldBe "99887766"
            session.user.username shouldBe "kerrlab"
            session.user.thumbUrl shouldBe "https://plex.tv/users/owner/avatar"

            // Offline setup (plexTvBaseUrl = null) never calls plex.tv and stays consistent on id "1"
            val (offlineAdapter, offlineRequests) =
                adapterWithMock(plexTvBaseUrl = null) { request ->
                    when (request.url.encodedPath) {
                        "/accounts" -> respondJson(PlexFixtures.accountsJson)
                        "/status/sessions" -> respondJson(PlexFixtures.localOwnerSessionJson)
                        else -> error("Unexpected path: ${request.url}")
                    }
                }

            val offlineUsers = offlineAdapter.fetchUsers().shouldBeRight()
            offlineUsers.first { it.isAdmin }.externalId shouldBe "1"
            val offlineSession = offlineAdapter.fetchActiveSessions().shouldBeRight().single()
            offlineSession.user.externalId shouldBe "1"
            offlineSession.user.username shouldBe "kerrlab"
            offlineRequests.none { it.url.host == "plex.tv" } shouldBe true
            onlineRequests.any { it.url.host == "plex.tv" } shouldBe true
        }

        test("cold fetchActiveSessions resolves local admin id == 1 and fetchUsers degrades gracefully if plex.tv fails") {
            val (adapter, _) =
                adapterWithMock(plexTvBaseUrl = TEST_PLEX_TV_URL) { request ->
                    when {
                        request.url.host == "plex.tv" && request.url.encodedPath == "/api/v2/user" ->
                            respondJson(PlexFixtures.plexTvUserJson)
                        request.url.host == "plex.tv" && request.url.encodedPath == "/api/users" ->
                            respond("upstream down", HttpStatusCode.ServiceUnavailable)
                        request.url.encodedPath == "/status/sessions" ->
                            respondJson(PlexFixtures.localOwnerSessionJson)
                        request.url.encodedPath == "/accounts" ->
                            respondJson(PlexFixtures.accountsJson)
                        else -> error("Unexpected path: ${request.url}")
                    }
                }

            val coldSession = adapter.fetchActiveSessions().shouldBeRight().single()
            coldSession.user.externalId shouldBe "99887766"
            coldSession.user.username shouldBe "kerrlab"

            val users = adapter.fetchUsers().shouldBeRight()
            users shouldHaveSize 3
            users.first { it.isAdmin }.externalId shouldBe "99887766"
            users.first { it.externalId == "2002" }.email shouldBe null
        }

        test("excludes numeric ghost accounts and degrades gracefully on invalid /api/users XML without leaking token") {
            val (adapter, _) =
                adapterWithMock(plexTvBaseUrl = TEST_PLEX_TV_URL) { request ->
                    when {
                        request.url.host == "plex.tv" && request.url.encodedPath == "/api/v2/user" ->
                            respondJson(PlexFixtures.plexTvUserJson)
                        request.url.host == "plex.tv" && request.url.encodedPath == "/api/users" ->
                            respond("<not-valid-xml-$TEST_TOKEN", HttpStatusCode.OK)
                        request.url.encodedPath == "/accounts" ->
                            respondJson(PlexFixtures.accountsWithNumericGhostsJson)
                        else -> error("Unexpected path: ${request.url}")
                    }
                }

            val users = adapter.fetchUsers().shouldBeRight()
            users.map { it.externalId } shouldBe listOf("99887766", "3003")
        }

        test("fetchUsers keeps only users who have access to this server now") {
            val (adapter, requests) =
                adapterWithMock(plexTvBaseUrl = TEST_PLEX_TV_URL) { request ->
                    when {
                        request.url.host == "plex.tv" && request.url.encodedPath == "/api/v2/user" ->
                            respondJson(PlexFixtures.plexTvUserJson)
                        // 4004 is still a friend here, but its share on this server is gone (shared="0").
                        request.url.host == "plex.tv" && request.url.encodedPath == "/api/users" ->
                            respondXml(PlexFixtures.plexTvUsersWithUnsharedFriendXml)
                        request.url.host == "plex.tv" && request.url.encodedPath == "/api/servers/abc123machine/shared_servers" ->
                            respondXml(PlexFixtures.sharedServersXml)
                        request.url.encodedPath == "/" -> respondJson(PlexFixtures.serverRootJson)
                        request.url.encodedPath == "/accounts" ->
                            respondJson(PlexFixtures.accountsWithFormerUsersJson)
                        else -> error("Unexpected path: ${request.url}")
                    }
                }

            val users = adapter.fetchUsers().shouldBeRight()

            users.map { it.externalId } shouldBe listOf("99887766", "2002", "3003")
            requests.any { it.url.encodedPath == "/api/servers/abc123machine/shared_servers" } shouldBe true
        }

        test("fetchUsers falls back to the plex.tv friends list when the share list is unavailable") {
            var sharesResponse: MockRequestHandleScope.() -> HttpResponseData = {
                respond("upstream down", HttpStatusCode.ServiceUnavailable)
            }
            var rosterResponse: MockRequestHandleScope.() -> HttpResponseData = {
                respondXml(PlexFixtures.plexTvUsersWithUnsharedFriendXml)
            }
            val (adapter, _) =
                adapterWithMock(plexTvBaseUrl = TEST_PLEX_TV_URL) { request ->
                    when {
                        request.url.host == "plex.tv" && request.url.encodedPath == "/api/v2/user" ->
                            respondJson(PlexFixtures.plexTvUserJson)
                        request.url.host == "plex.tv" && request.url.encodedPath == "/api/users" -> rosterResponse()
                        request.url.host == "plex.tv" && request.url.encodedPath == "/api/servers/abc123machine/shared_servers" ->
                            sharesResponse()
                        request.url.encodedPath == "/" -> respondJson(PlexFixtures.serverRootJson)
                        request.url.encodedPath == "/accounts" ->
                            respondJson(PlexFixtures.accountsWithFormerUsersJson)
                        else -> error("Unexpected path: ${request.url}")
                    }
                }
            val friendsOnly = listOf("99887766", "2002", "3003", "4004")

            // Without the share list, friends are the best answer: 5005 (not a friend) is left out, 4004 is not.
            adapter.fetchUsers().shouldBeRight().map { it.externalId } shouldBe friendsOnly

            sharesResponse = { respondXml("""<errors><error code="1001" message="User could not be authenticated"/></errors>""") }
            adapter.fetchUsers().shouldBeRight().map { it.externalId } shouldBe friendsOnly

            // Neither list available: keep every named account rather than hide users during an outage.
            rosterResponse = { respond("upstream down", HttpStatusCode.ServiceUnavailable) }
            adapter.fetchUsers().shouldBeRight().map { it.externalId } shouldBe listOf("99887766", "2002", "3003", "4004", "5005")

            // A server shared with nobody keeps only the owner and Plex Home members.
            rosterResponse = { respondXml(PlexFixtures.plexTvUsersWithUnsharedFriendXml) }
            sharesResponse = { respondXml(PlexFixtures.emptySharedServersXml) }
            adapter.fetchUsers().shouldBeRight().map { it.externalId } shouldBe listOf("99887766", "3003")

            // Once the share list is back, 4004 drops out.
            sharesResponse = { respondXml(PlexFixtures.sharedServersXml) }
            adapter.fetchUsers().shouldBeRight().map { it.externalId } shouldBe listOf("99887766", "2002", "3003")
        }

        test("fetchUserRoster is complete only when plex.tv /api/users answered") {
            var sharesUp = true
            var rosterUp = true
            val (adapter, _) =
                adapterWithMock(plexTvBaseUrl = TEST_PLEX_TV_URL) { request ->
                    when {
                        request.url.host == "plex.tv" && request.url.encodedPath == "/api/v2/user" ->
                            respondJson(PlexFixtures.plexTvUserJson)
                        request.url.host == "plex.tv" && request.url.encodedPath == "/api/users" ->
                            if (rosterUp) {
                                respondXml(PlexFixtures.plexTvUsersWithUnsharedFriendXml)
                            } else {
                                respond("down", HttpStatusCode.ServiceUnavailable)
                            }
                        request.url.host == "plex.tv" && request.url.encodedPath.endsWith("/shared_servers") ->
                            if (sharesUp) respondXml(PlexFixtures.sharedServersXml) else respond("down", HttpStatusCode.ServiceUnavailable)
                        request.url.encodedPath == "/" -> respondJson(PlexFixtures.serverRootJson)
                        request.url.encodedPath == "/accounts" -> respondJson(PlexFixtures.accountsWithFormerUsersJson)
                        else -> error("Unexpected path: ${request.url}")
                    }
                }

            adapter.fetchUserRoster().shouldBeRight().complete shouldBe true
            sharesUp = false
            adapter.fetchUserRoster().shouldBeRight().complete shouldBe true
            rosterUp = false
            val unknown = adapter.fetchUserRoster().shouldBeRight()
            unknown.complete shouldBe false
            unknown.users.map { it.externalId } shouldBe listOf("99887766", "2002", "3003", "4004", "5005")
            // Even if shared_servers answers, a failed /api/users lookup misses Plex Home members and unvisited friends.
            sharesUp = true
            val partialOutage = adapter.fetchUserRoster().shouldBeRight()
            partialOutage.complete shouldBe false
            partialOutage.users.map { it.externalId } shouldBe listOf("99887766", "2002", "3003", "4004", "5005")

            // When both plex.tv lookups recover, fetchUsers returns only users with access.
            rosterUp = true
            adapter.fetchUsers().shouldBeRight().map { it.externalId } shouldBe listOf("99887766", "2002", "3003")

            val (offlineAdapter, offlineRequests) =
                adapterWithMock(plexTvBaseUrl = null) { request ->
                    when (request.url.encodedPath) {
                        "/accounts" -> respondJson(PlexFixtures.accountsWithFormerUsersJson)
                        else -> error("Unexpected path: ${request.url}")
                    }
                }
            offlineAdapter.fetchUserRoster().shouldBeRight().complete shouldBe false
            offlineRequests.none { it.url.host == "plex.tv" } shouldBe true
        }

        test("without a share list, fetchUsers trusts an empty plex.tv roster but keeps every named account when it fails") {
            var rosterResponse: MockRequestHandleScope.() -> HttpResponseData = { respondXml(PlexFixtures.plexTvEmptyUsersXml) }
            val (adapter, _) =
                adapterWithMock(plexTvBaseUrl = TEST_PLEX_TV_URL) { request ->
                    when {
                        request.url.host == "plex.tv" && request.url.encodedPath == "/api/v2/user" ->
                            respondJson(PlexFixtures.plexTvUserJson)
                        request.url.host == "plex.tv" && request.url.encodedPath == "/api/users" ->
                            rosterResponse()
                        request.url.host == "plex.tv" && request.url.encodedPath.endsWith("/shared_servers") ->
                            respond("upstream down", HttpStatusCode.ServiceUnavailable)
                        request.url.encodedPath == "/" -> respondJson(PlexFixtures.serverRootJson)
                        request.url.encodedPath == "/accounts" ->
                            respondJson(PlexFixtures.accountsWithFormerUsersJson)
                        else -> error("Unexpected path: ${request.url}")
                    }
                }
            val everyNamedAccount = listOf("99887766", "2002", "3003", "4004", "5005")

            // A valid empty roster means the owner has no friends: only the owner is synced.
            adapter.fetchUsers().shouldBeRight().map { it.externalId } shouldBe listOf("99887766")

            // A failed lookup must not look like an empty roster, or a plex.tv outage would hide every friend.
            rosterResponse = { respond("upstream down", HttpStatusCode.ServiceUnavailable) }
            adapter.fetchUsers().shouldBeRight().map { it.externalId } shouldBe everyNamedAccount

            rosterResponse = { respond("unauthorized", HttpStatusCode.Unauthorized) }
            adapter.fetchUsers().shouldBeRight().map { it.externalId } shouldBe everyNamedAccount

            rosterResponse = { respondXml("""<errors><error code="1001" message="User could not be authenticated"/></errors>""") }
            adapter.fetchUsers().shouldBeRight().map { it.externalId } shouldBe everyNamedAccount

            rosterResponse = { respondXml("<MediaContainer><User id=\"2002\"") }
            adapter.fetchUsers().shouldBeRight().map { it.externalId } shouldBe everyNamedAccount

            // Once plex.tv answers again the former users drop out on the next sync.
            rosterResponse = { respondXml(PlexFixtures.plexTvUsersXml) }
            adapter.fetchUsers().shouldBeRight().map { it.externalId } shouldBe listOf("99887766", "2002", "3003")
        }

        test("does not poison owner cache when plex.tv fails transiently and recovers on subsequent poll") {
            var plexTvUp = false
            val (adapter, _) =
                adapterWithMock(plexTvBaseUrl = TEST_PLEX_TV_URL) { request ->
                    when {
                        request.url.host == "plex.tv" && request.url.encodedPath == "/api/v2/user" ->
                            if (plexTvUp) {
                                respondJson(PlexFixtures.plexTvUserJson)
                            } else {
                                respond("plex.tv unavailable", HttpStatusCode.ServiceUnavailable)
                            }
                        request.url.encodedPath == "/status/sessions" ->
                            respondJson(PlexFixtures.localOwnerSessionJson)
                        request.url.encodedPath == "/accounts" ->
                            respondJson(PlexFixtures.accountsJson)
                        else -> error("Unexpected path: ${request.url}")
                    }
                }

            val firstSession = adapter.fetchActiveSessions().shouldBeRight().single()
            firstSession.user.externalId shouldBe "1"

            plexTvUp = true
            val recoveredSession = adapter.fetchActiveSessions().shouldBeRight().single()
            recoveredSession.user.externalId shouldBe "99887766"
            recoveredSession.user.username shouldBe "kerrlab"
        }

        test("fetchUsers reuses cached owner and never falls back to local id 1 or poisons cache when plex.tv /api/v2/user fails") {
            var plexTvUserUp = true
            val (warmAdapter, _) =
                adapterWithMock(plexTvBaseUrl = TEST_PLEX_TV_URL) { request ->
                    when {
                        request.url.host == "plex.tv" && request.url.encodedPath == "/api/v2/user" ->
                            if (plexTvUserUp) {
                                respondJson(PlexFixtures.plexTvUserJson)
                            } else {
                                respond("plex.tv timeout", HttpStatusCode.GatewayTimeout)
                            }
                        request.url.host == "plex.tv" && request.url.encodedPath == "/api/users" ->
                            respondXml(PlexFixtures.plexTvUsersXml)
                        request.url.host == "plex.tv" && request.url.encodedPath == "/api/servers/abc123machine/shared_servers" ->
                            respondXml(PlexFixtures.sharedServersXml)
                        request.url.encodedPath == "/" -> respondJson(PlexFixtures.serverRootJson)
                        request.url.encodedPath == "/accounts" -> respondJson(PlexFixtures.accountsJson)
                        request.url.encodedPath == "/status/sessions" -> respondJson(PlexFixtures.localOwnerSessionJson)
                        else -> error("Unexpected path: ${request.url}")
                    }
                }

            // Warm the owner cache with a healthy sync.
            warmAdapter.fetchUsers().shouldBeRight().map { it.externalId } shouldBe listOf("99887766", "2002", "3003")

            // Transient /api/v2/user failure must reuse the cached owner (never emit "1" or poison the cache).
            plexTvUserUp = false
            val degradedUsers = warmAdapter.fetchUsers().shouldBeRight()
            degradedUsers.map { it.externalId } shouldBe listOf("99887766", "2002", "3003")
            degradedUsers.first { it.isAdmin }.email shouldBe "alex@kerrlab.app"

            val liveSession = warmAdapter.fetchActiveSessions().shouldBeRight().single()
            liveSession.user.externalId shouldBe "99887766"

            // Cold start with /api/v2/user failing must omit local id "1" from both user sync and library access, then recover.
            var coldPlexTvUserUp = false
            val (coldAdapter, _) =
                adapterWithMock(plexTvBaseUrl = TEST_PLEX_TV_URL) { request ->
                    when {
                        request.url.host == "plex.tv" && request.url.encodedPath == "/api/v2/user" ->
                            if (coldPlexTvUserUp) {
                                respondJson(PlexFixtures.plexTvUserJson)
                            } else {
                                respond("plex.tv unavailable", HttpStatusCode.ServiceUnavailable)
                            }
                        request.url.host == "plex.tv" && request.url.encodedPath == "/api/users" ->
                            respondXml(PlexFixtures.plexTvUsersXml)
                        request.url.host == "plex.tv" && request.url.encodedPath == "/api/servers/abc123machine/shared_servers" ->
                            respondXml(PlexFixtures.sharedServersXml)
                        request.url.encodedPath == "/" -> respondJson(PlexFixtures.serverRootJson)
                        request.url.encodedPath == "/accounts" -> respondJson(PlexFixtures.accountsJson)
                        else -> error("Unexpected path: ${request.url}")
                    }
                }

            coldAdapter.fetchUsers().shouldBeRight().map { it.externalId } shouldBe listOf("2002", "3003")
            coldAdapter.fetchUserLibraryAccess().shouldBeRight().map { it.externalUserId } shouldBe listOf("2002", "3003")

            coldPlexTvUserUp = true
            coldAdapter.fetchUsers().shouldBeRight().map { it.externalId } shouldBe listOf("99887766", "2002", "3003")
            coldAdapter.fetchUserLibraryAccess().shouldBeRight().map { it.externalUserId } shouldBe listOf("99887766", "2002", "3003")
        }

        test("fetches library sections, Size=0 counts with optional type, and paginated items") {
            val (adapter, requests) =
                adapterWithMock { request ->
                    when {
                        request.url.encodedPath == "/library/sections" ->
                            respondJson(PlexFixtures.librarySectionsJson)
                        request.url.encodedPath == "/library/sections/1/all" &&
                            request.url.parameters["X-Plex-Container-Size"] == "0" ->
                            respondJson(PlexFixtures.libraryCountTotalSizeJson)
                        request.url.encodedPath == "/library/sections/2/all" &&
                            request.url.parameters["X-Plex-Container-Size"] == "0" &&
                            request.url.parameters["type"] == "4" ->
                            respondJson(PlexFixtures.libraryCountFallbackSizeJson)
                        request.url.encodedPath == "/library/sections/1/all" &&
                            request.url.parameters["X-Plex-Container-Start"] == "20" &&
                            request.url.parameters["X-Plex-Container-Size"] == "50" &&
                            request.url.parameters["type"] == null ->
                            respondJson(PlexFixtures.libraryItemsPageJson)
                        request.url.encodedPath == "/library/sections/2/all" &&
                            request.url.parameters["X-Plex-Container-Start"] == "0" &&
                            request.url.parameters["X-Plex-Container-Size"] == "25" &&
                            request.url.parameters["type"] == "4" ->
                            respondJson(PlexFixtures.libraryItemsPageJson)
                        else -> error("Unexpected request: ${request.url}")
                    }
                }

            val sections = adapter.fetchLibrarySections().shouldBeRight()
            sections shouldHaveSize 5

            adapter.fetchLibraryCount("1").shouldBeRight() shouldBe 412
            adapter.fetchLibraryCount("2", itemType = LibraryItemType.EPISODE).shouldBeRight() shouldBe 87

            val page = adapter.fetchLibraryItems("1", start = 20, size = 50).shouldBeRight()
            page.totalSize shouldBe 412
            page.offset shouldBe 20
            page.items shouldHaveSize 2

            val episodePage = adapter.fetchLibraryItems("2", start = 0, size = 25, itemType = LibraryItemType.EPISODE).shouldBeRight()
            episodePage.items shouldHaveSize 2
            requests shouldHaveSize 5

            adapter.fetchLibraryCount("../bad").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            adapter.fetchLibraryItems("1", start = -1, size = 10).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            adapter.fetchLibraryItems("1", start = 0, size = 0).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
        }

        test("fetchScaledImage has Plex's documented photo transcoder fetch and scale a server path or HTTPS image as PNG") {
            val scaledPng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D)
            val avatarUrl = "https://plex.tv/users/abc123/avatar?c=1700000000"
            val serverPath = "/library/metadata/123/thumb/1700000000"
            val (adapter, requests) =
                adapterWithMock { request ->
                    request.url.encodedPath shouldBe "/photo/:/transcode"
                    request.url.parameters["width"] shouldBe "256"
                    request.url.parameters["height"] shouldBe "256"
                    request.url.parameters["format"] shouldBe "png"
                    // Fit within the box, never fill or upscale it
                    request.url.parameters["minSize"] shouldBe null
                    request.url.parameters["upscale"] shouldBe null
                    respond(scaledPng, HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/png"))
                }

            adapter.fetchScaledImage(avatarUrl, maxDimension = 256).shouldBeRight() shouldBe ArtworkData(scaledPng, "image/png")
            adapter.fetchScaledImage(serverPath, maxDimension = 256).shouldBeRight() shouldBe ArtworkData(scaledPng, "image/png")
            requests.map { it.url.parameters["url"] } shouldBe listOf(avatarUrl, serverPath)

            listOf("http://plex.tv/users/abc/avatar", "file:///etc/passwd", "//evil.example/a.png", "/library/../etc/passwd", "")
                .forEach { badSource ->
                    adapter.fetchScaledImage(badSource, maxDimension = 256).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                }
            adapter.fetchScaledImage(avatarUrl, maxDimension = 0).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            requests shouldHaveSize 2
        }

        test("fetchArtwork supports direct and transcoded requests and blocks SSRF or path traversal") {
            val directBytes = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0xFF.toByte())
            val thumbBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)

            val (adapter, requests) =
                adapterWithMock { request ->
                    when (request.url.encodedPath) {
                        "/library/metadata/123/thumb/1700000000" ->
                            respond(
                                content = directBytes,
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, "image/jpeg"),
                            )

                        "/photo/:/transcode" -> {
                            request.url.parameters["width"] shouldBe "300"
                            request.url.parameters["height"] shouldBe "450"
                            request.url.parameters["minSize"] shouldBe "1"
                            request.url.parameters["upscale"] shouldBe "0"
                            request.url.parameters["url"] shouldBe "/library/metadata/123/thumb/1700000000"
                            respond(
                                content = thumbBytes,
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, "image/png"),
                            )
                        }

                        else -> error("Unexpected artwork path: ${request.url}")
                    }
                }

            val direct = adapter.fetchArtwork("/library/metadata/123/thumb/1700000000").shouldBeRight()
            direct shouldBe ArtworkData(directBytes, "image/jpeg")

            val resized = adapter.fetchArtwork("/library/metadata/123/thumb/1700000000", width = 300, height = 450).shouldBeRight()
            resized shouldBe ArtworkData(thumbBytes, "image/png")
            requests shouldHaveSize 2

            val unsafePaths =
                listOf(
                    "",
                    "library/metadata/123/thumb/1",
                    "//evil.example.com/thumb.jpg",
                    "http://169.254.169.254/latest/meta-data",
                    "/library/metadata/../../etc/passwd",
                    "/library/%2e%2e/secrets",
                    "/library/metadata/123?token=leak",
                    "/library/metadata/123#fragment",
                    "/library/metadata/123\r\nX-Injected: 1",
                    "/library/metadata/123\u0000",
                    "/library\\metadata\\123",
                    "/:/prefs",
                    "/accounts",
                    "/status/sessions",
                    "/library/all",
                    "/photo/:/transcodeEvil",
                    "/users/1%2f..%2faccounts",
                )
            unsafePaths.forEach { badPath ->
                adapter.fetchArtwork(badPath).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                adapter.fetchScaledImage(badPath, maxDimension = 128).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            }
            adapter
                .fetchArtwork("/library/metadata/123/thumb/1", width = 0)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
            adapter
                .fetchArtwork("/library/metadata/123/thumb/1", height = -5)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
            // None of the invalid validation calls should hit the network
            requests shouldHaveSize 2
        }

        test("fetchArtwork enforces allowlisted Plex image path prefixes and 8 MiB payload byte cap") {
            val tinyPng = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
            val oversized = ByteArray(8 * 1024 * 1024 + 1) { 0x42 }
            val (adapter, _) =
                adapterWithMock { request ->
                    when (request.url.encodedPath) {
                        "/library/sections/1/thumb",
                        "/:/resources/avatar.png",
                        "/users/42/avatar",
                        "/photo/:/transcode",
                        ->
                            respond(
                                content = tinyPng,
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, "image/png"),
                            )

                        "/library/metadata/oversized-header/thumb" ->
                            respond(
                                content = tinyPng,
                                status = HttpStatusCode.OK,
                                headers =
                                    headersOf(
                                        HttpHeaders.ContentType to listOf("image/png"),
                                        HttpHeaders.ContentLength to listOf((8 * 1024 * 1024 + 1024).toString()),
                                    ),
                            )

                        "/library/metadata/oversized-body/thumb" ->
                            respond(
                                content = oversized,
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, "image/png"),
                            )

                        else -> respond(ByteArray(0), HttpStatusCode.NotFound)
                    }
                }

            listOf(
                "/library/sections/1/thumb",
                "/:/resources/avatar.png",
                "/users/42/avatar",
                "/photo/:/transcode",
            ).forEach { allowedPath ->
                adapter.fetchArtwork(allowedPath).shouldBeRight() shouldBe ArtworkData(tinyPng, "image/png")
            }

            adapter
                .fetchArtwork("/library/metadata/oversized-header/thumb")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                .message shouldContain "exceeds maximum size"

            adapter
                .fetchArtwork("/library/metadata/oversized-body/thumb")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                .message shouldContain "exceeds maximum size"
        }

        test("fetchArtwork sends both width and height to Plex photo transcoder when only one dimension is requested") {
            val thumbBytes = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47)
            val (adapter, requests) =
                adapterWithMock { request ->
                    request.url.encodedPath shouldBe "/photo/:/transcode"
                    request.url.parameters["width"].shouldNotBeNull()
                    request.url.parameters["height"].shouldNotBeNull()
                    request.url.parameters["url"] shouldBe "/library/metadata/10345/thumb"
                    respond(
                        content = thumbBytes,
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "image/jpeg"),
                    )
                }

            adapter.fetchArtwork("/library/metadata/10345/thumb", width = 160).shouldBeRight()
            adapter.fetchArtwork("/library/metadata/10345/thumb", height = 240).shouldBeRight()

            requests shouldHaveSize 2
            requests[0].url.parameters["width"] shouldBe "160"
            requests[0].url.parameters["height"] shouldBe "2000"
            requests[0].url.parameters["minSize"] shouldBe "0"
            requests[0].url.parameters["upscale"] shouldBe "0"

            requests[1].url.parameters["width"] shouldBe "2000"
            requests[1].url.parameters["height"] shouldBe "240"
            requests[1].url.parameters["minSize"] shouldBe "0"
            requests[1].url.parameters["upscale"] shouldBe "0"
        }

        test("fetchArtwork forwards WebP-first Accept header when preferWebp is enabled without format query param") {
            val webpBytes = byteArrayOf(0x52, 0x49, 0x46, 0x46)
            val (adapter, requests) =
                adapterWithMock { request ->
                    respond(
                        content = webpBytes,
                        status = HttpStatusCode.OK,
                        headers = headersOf(HttpHeaders.ContentType, "image/webp"),
                    )
                }

            adapter
                .fetchArtwork(
                    path = "/library/metadata/10345/thumb",
                    width = 320,
                    height = null,
                    options = ArtworkFetchOptions(preferWebp = true, quality = 78),
                ).shouldBeRight()
                .contentType shouldBe "image/webp"

            requests shouldHaveSize 1
            requests[0].headers[HttpHeaders.Accept] shouldBe "image/webp, image/jpeg, image/*;q=0.8"
            requests[0].url.parameters["format"] shouldBe null
        }

        test("maps 401, 403, 404, 500, timeouts, and malformed JSON without leaking X-Plex-Token") {
            val (auth401, _) = adapterWithMock { respond("unauthorized", HttpStatusCode.Unauthorized) }
            val err401 = auth401.checkHealth().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamAuthError>()
            err401.provider shouldBe "plex"
            err401.message shouldNotContain TEST_TOKEN

            val (auth403, _) = adapterWithMock { respond("forbidden", HttpStatusCode.Forbidden) }
            val err403 = auth403.fetchUsers().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamAuthError>()
            err403.provider shouldBe "plex"
            err403.message shouldNotContain TEST_TOKEN

            val (notFoundAdapter, _) = adapterWithMock { respond("missing", HttpStatusCode.NotFound) }
            val err404 = notFoundAdapter.fetchLibraryCount("999").shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
            err404.resource shouldBe "Library section"
            err404.id shouldBe "999"

            val (server500, _) = adapterWithMock { respond("boom", HttpStatusCode.InternalServerError) }
            val err500 = server500.fetchActiveSessions().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            err500.provider shouldBe "plex"
            err500.message shouldNotContain TEST_TOKEN

            val (malformedAdapter, _) = adapterWithMock { respondJson("{not-valid-json") }
            val errJson = malformedAdapter.fetchLibrarySections().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            errJson.provider shouldBe "plex"
            errJson.message shouldNotContain TEST_TOKEN

            val timeoutEngine =
                MockEngine { request ->
                    assertTokenHeaderAndSafeUrl(request)
                    throw HttpRequestTimeoutException(
                        url = "$TEST_PLEX_URL/status/sessions?leaked=$TEST_TOKEN",
                        timeoutMillis = 15_000L,
                    )
                }
            val timeoutAdapter =
                PlexMediaServerAdapter(
                    config = PlexConfig(baseUrl = TEST_PLEX_URL, token = TEST_TOKEN),
                    httpClient = createPlexHttpClient(engine = timeoutEngine),
                )
            val errTimeout = timeoutAdapter.fetchActiveSessions().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            errTimeout.provider shouldBe "plex"
            errTimeout.message shouldNotContain TEST_TOKEN
        }

        test("events delegates to injectable eventSource and checkHealth reports health") {
            val sampleEvent =
                MediaServerEvent.PlayingEvent(
                    sessionKey = "11",
                    ratingKey = "12345",
                    state = PlaybackState.PLAYING,
                    viewOffsetMs = 1_000L,
                )
            val healthyClient =
                HttpClient(MockEngine { respondJson(PlexFixtures.serverRootJson) })
            val healthyAdapter =
                PlexMediaServerAdapter(
                    config = PlexConfig(baseUrl = TEST_PLEX_URL, token = TEST_TOKEN),
                    httpClient = healthyClient,
                    eventSource = flowOf(sampleEvent),
                )

            healthyAdapter.events().toList() shouldBe listOf(sampleEvent)
            healthyAdapter.checkHealth().shouldBeRight()

            val (unhealthyAdapter, _) = adapterWithMock { respond("bad token", HttpStatusCode.Unauthorized) }
            unhealthyAdapter.events().toList().shouldBeEmpty()
            unhealthyAdapter.checkHealth().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamAuthError>()

            val strictClient =
                HttpClient(MockEngine { respond("forbidden", HttpStatusCode.Forbidden) }) {
                    expectSuccess = true
                }
            val strictAdapter =
                PlexMediaServerAdapter(
                    config = PlexConfig(baseUrl = TEST_PLEX_URL, token = TEST_TOKEN),
                    httpClient = strictClient,
                )
            strictAdapter.checkHealth().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamAuthError>()
        }

        test("fetchMediaDetails parses movie, show, season, and episode with concurrent parent lookups") {
            val (adapter, requests) =
                adapterWithMock { request ->
                    when (request.url.encodedPath) {
                        "/library/metadata/12345" -> respondJson(PlexFixtures.movieMetadataDetailsJson)
                        "/library/metadata/54321" -> respondJson(PlexFixtures.episodeMetadataDetailsJson)
                        "/library/metadata/54300" -> respondJson(PlexFixtures.seasonMetadataDetailsJson)
                        "/library/metadata/54000" -> respondJson(PlexFixtures.showMetadataDetailsJson)
                        else -> respond("not found", HttpStatusCode.NotFound)
                    }
                }

            val movie = adapter.fetchMediaDetails("12345").shouldBeRight()
            movie.mediaType shouldBe MediaType.MOVIE
            movie.title shouldBe "Spirited Away"
            movie.studio shouldBe "Studio Ghibli"
            movie.technical.shouldNotBeNull().subtitleLanguages shouldBe listOf("English", "Japanese")
            movie.series.shouldBeNull()

            val episode = adapter.fetchMediaDetails("54321").shouldBeRight()
            episode.mediaType shouldBe MediaType.EPISODE
            val epSeries = episode.series.shouldNotBeNull()
            epSeries.title shouldBe "Breaking Bad"
            epSeries.seasonCount shouldBe 5
            epSeries.episodeCount shouldBe 62
            val epSeason = episode.season.shouldNotBeNull()
            epSeason.title shouldBe "Season 5"
            epSeason.episodeCount shouldBe 16
            epSeason.currentEpisodeIndex shouldBe 14

            val season = adapter.fetchMediaDetails("54300").shouldBeRight()
            season.mediaType shouldBe MediaType.SEASON
            season.series.shouldNotBeNull().title shouldBe "Breaking Bad"
            season.season.shouldNotBeNull().seasonIndex shouldBe 5

            val show = adapter.fetchMediaDetails("54000").shouldBeRight()
            show.mediaType shouldBe MediaType.SHOW
            show.series.shouldNotBeNull().seasonCount shouldBe 5
            show.season.shouldBeNull()

            val paths = requests.map { it.url.encodedPath }
            paths shouldHaveSize 7
        }

        test("fetchMediaDetails gracefully falls back when parent season or series lookup fails or 404s") {
            val (partialAdapter, _) =
                adapterWithMock { request ->
                    when (request.url.encodedPath) {
                        "/library/metadata/54321" -> respondJson(PlexFixtures.episodeMetadataDetailsJson)
                        "/library/metadata/54300" -> respond("missing season", HttpStatusCode.NotFound)
                        "/library/metadata/54000" -> respond("server error", HttpStatusCode.InternalServerError)
                        else -> respond("missing", HttpStatusCode.NotFound)
                    }
                }

            val episode = partialAdapter.fetchMediaDetails("54321").shouldBeRight()
            episode.title shouldBe "Ozymandias"
            val fallbackSeries = episode.series.shouldNotBeNull()
            fallbackSeries.ratingKey shouldBe "54000"
            fallbackSeries.title shouldBe "Breaking Bad"
            fallbackSeries.summary.shouldBeNull()
            val fallbackSeason = episode.season.shouldNotBeNull()
            fallbackSeason.ratingKey shouldBe "54300"
            fallbackSeason.title shouldBe "Season 5"
            fallbackSeason.currentEpisodeIndex shouldBe 14
            fallbackSeason.episodeCount.shouldBeNull()
        }

        test("fetchMediaDetails maps 404, empty metadata, and invalid ratingKey without leaking token") {
            val (missingAdapter, _) =
                adapterWithMock { request ->
                    when (request.url.encodedPath) {
                        "/library/metadata/empty" -> respondJson(PlexFixtures.emptyMetadataDetailsJson)
                        else -> respond("not found", HttpStatusCode.NotFound)
                    }
                }

            val notFound = missingAdapter.fetchMediaDetails("missing-999").shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
            notFound.resource shouldBe "Media"
            notFound.id shouldBe "missing-999"

            val emptyErr = missingAdapter.fetchMediaDetails("empty").shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
            emptyErr.resource shouldBe "Media"
            emptyErr.id shouldBe "empty"

            val invalidErr = missingAdapter.fetchMediaDetails("../bad").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            invalidErr.message shouldNotContain TEST_TOKEN
        }

        test("fetchUserLibraryAccess parses Plex.tv shared_servers XML, merges owner access, and rejects XXE/HTTP errors") {
            val (adapter, requests) =
                adapterWithMock(plexTvBaseUrl = TEST_PLEX_TV_URL) { request ->
                    when (request.url.encodedPath) {
                        "/api/v2/user" -> respondJson(PlexFixtures.plexTvUserJson)
                        "/" -> respondJson(PlexFixtures.serverRootJson)
                        "/api/servers/abc123machine/shared_servers" ->
                            respond(
                                content = PlexFixtures.sharedServersXml,
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Xml.toString()),
                            )
                        else -> respond("not found", HttpStatusCode.NotFound)
                    }
                }

            val access = adapter.fetchUserLibraryAccess().shouldBeRight()
            access shouldBe
                listOf(
                    MediaUserLibraryAccess(
                        externalUserId = "99887766",
                        allLibraries = true,
                    ),
                    MediaUserLibraryAccess(
                        externalUserId = "2002",
                        allLibraries = false,
                        sectionKeys = setOf("1", "3"),
                    ),
                    MediaUserLibraryAccess(
                        externalUserId = "3003",
                        allLibraries = true,
                        sectionKeys = emptySet(),
                    ),
                )
            requests.map { it.url.encodedPath } shouldBe
                listOf("/api/v2/user", "/", "/api/servers/abc123machine/shared_servers")

            val (xxeAdapter, _) =
                adapterWithMock(plexTvBaseUrl = TEST_PLEX_TV_URL) { request ->
                    when (request.url.encodedPath) {
                        "/api/v2/user" -> respondJson(PlexFixtures.plexTvUserJson)
                        "/" -> respondJson(PlexFixtures.serverRootJson)
                        "/api/servers/abc123machine/shared_servers" ->
                            respond(
                                content = PlexFixtures.xxeSharedServersXml,
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Xml.toString()),
                            )
                        else -> respond("not found", HttpStatusCode.NotFound)
                    }
                }
            val xxeError = xxeAdapter.fetchUserLibraryAccess().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            xxeError.message shouldNotContain TEST_TOKEN

            val (disabledTvAdapter, _) =
                adapterWithMock(plexTvBaseUrl = null) { _ ->
                    respondJson(PlexFixtures.serverRootJson)
                }
            disabledTvAdapter.fetchUserLibraryAccess().shouldBeRight().shouldBeEmpty()
        }

        test("terminateSession sends POST /status/sessions/terminate with query params and token header") {
            val (adapter, requests) =
                adapterWithMock { request ->
                    request.method shouldBe HttpMethod.Post
                    request.url.encodedPath shouldBe "/status/sessions/terminate"
                    request.url.parameters["sessionId"] shouldBe "sess-42"
                    request.url.parameters["reason"] shouldBe "4K transcode limit"
                    respond("", HttpStatusCode.OK)
                }

            adapter.terminateSession(" sess-42 ", " 4K transcode limit ").shouldBeRight()
            requests shouldHaveSize 1
            assertTokenHeaderAndSafeUrl(requests.single())
        }

        test("terminateSession validates inputs and maps 404, 401/403, and 500 without leaking token") {
            val (adapter, _) =
                adapterWithMock { request ->
                    when (request.url.parameters["sessionId"]) {
                        "missing" -> respond("not found", HttpStatusCode.NotFound)
                        "unauthorized" -> respond("denied", HttpStatusCode.Unauthorized)
                        "forbidden" -> respond("denied", HttpStatusCode.Forbidden)
                        else -> respond("boom $TEST_TOKEN", HttpStatusCode.InternalServerError)
                    }
                }

            adapter.terminateSession("   ", "reason").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            adapter.terminateSession("s1\n", "reason").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            adapter
                .terminateSession("s1", "a".repeat(501))
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
            adapter.terminateSession("s1", "bad\u0000msg").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()

            val notFound = adapter.terminateSession("missing", "bye").shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
            notFound.resource shouldBe "Stream session"
            notFound.id shouldBe "missing"

            // Plex documents 401 as "Server does not have the feature enabled" and 403 as "sessionId is empty"
            adapter
                .terminateSession("unauthorized", "bye")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamAuthError>()
                .detail
                .shouldNotBeNull() shouldContain "does not have this feature enabled"
            adapter
                .terminateSession("forbidden", "bye")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamAuthError>()
                .detail
                .shouldNotBeNull() shouldContain "did not accept its session ID"

            val unavailable =
                adapter
                    .terminateSession("err", "bye")
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            unavailable.message shouldNotContain TEST_TOKEN
        }

        test("fetchMediaSectionKey resolves section ID, handles null/empty metadata/validation, and covers default interface method") {
            val (adapter, requests) =
                adapterWithMock { request ->
                    when (request.url.encodedPath) {
                        "/library/metadata/123" ->
                            respondJson("""{"MediaContainer":{"Metadata":[{"ratingKey":"123","type":"movie","librarySectionID":"2"}]}}""")
                        "/library/metadata/124" ->
                            respondJson("""{"MediaContainer":{"Metadata":[{"ratingKey":"124","type":"movie","librarySectionID":"   "}]}}""")
                        "/library/metadata/125" ->
                            respondJson("""{"MediaContainer":{"Metadata":[{"ratingKey":"125","type":"movie"}]}}""")
                        "/library/metadata/126" ->
                            respondJson("""{"MediaContainer":{"Metadata":[]}}""")
                        else -> respond("missing", HttpStatusCode.NotFound)
                    }
                }

            adapter.fetchMediaSectionKey("123").shouldBeRight() shouldBe "2"
            adapter.fetchMediaSectionKey("124").shouldBeRight().shouldBeNull()
            adapter.fetchMediaSectionKey("125").shouldBeRight().shouldBeNull()
            adapter.fetchMediaSectionKey("126").shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
            adapter.fetchMediaSectionKey("bad!key").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            requests shouldHaveSize 4

            val defaultAdapter =
                object : MediaServerAdapter, MediaDetailsCapability {
                    override val serverType: String = "STUB"

                    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> = error("unused")

                    override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> = error("unused")

                    override suspend fun fetchMediaDetails(ratingKey: String): Either<MiruError, MediaItemDetails> =
                        Either.Right(
                            MediaItemDetails(
                                ratingKey = ratingKey,
                                mediaType = MediaType.MOVIE,
                                title = "Stub Movie",
                                librarySectionId = "77",
                            ),
                        )

                    override fun mediaArtworkPath(
                        ratingKey: String,
                        isBackdrop: Boolean,
                    ): String = "/library/metadata/$ratingKey/${if (isBackdrop) "art" else "thumb"}"

                    override suspend fun fetchArtwork(
                        path: String,
                        width: Int?,
                        height: Int?,
                    ): Either<MiruError, ArtworkData> = error("unused")
                }

            defaultAdapter.fetchMediaSectionKey("99").shouldBeRight() shouldBe "77"
        }

        test("fetchActiveSessions skips /library/metadata enrichment for tracks when container and audioCodec are already present") {
            val trackSessionsJson =
                """
                {
                  "MediaContainer": {
                    "size": 1,
                    "Metadata": [
                      {
                        "ratingKey": "trk-99",
                        "sessionKey": "88",
                        "type": "track",
                        "title": "Feather",
                        "parentTitle": "Modal Soul",
                        "grandparentTitle": "Nujabes",
                        "duration": 175000,
                        "viewOffset": 45000,
                        "User": {"id": "2002", "title": "yuki"},
                        "Player": {"machineIdentifier": "plexamp-1", "title": "Plexamp", "product": "Plexamp", "platform": "iOS", "state": "playing"},
                        "Session": {"id": "sess-trk-99", "location": "lan"},
                        "Media": [{"container": "flac", "audioCodec": "flac", "bitrate": 980}]
                      }
                    ]
                  }
                }
                """.trimIndent()
            val (adapter, requests) =
                adapterWithMock { request ->
                    when (request.url.encodedPath) {
                        "/status/sessions" -> respondJson(trackSessionsJson)
                        else -> error("Should not fetch extra metadata for complete track session: ${request.url}")
                    }
                }

            val sessions = adapter.fetchActiveSessions().shouldBeRight()
            sessions shouldHaveSize 1
            sessions.single().media.mediaType shouldBe MediaType.TRACK
            sessions.single().technical.audioCodec shouldBe "flac"
            sessions.single().technical.container shouldBe "flac"
            requests.map { it.url.encodedPath } shouldBe listOf("/status/sessions")
        }

        test("fetchMediaChildren fails fast when Plex totalSize exceeds safety cap") {
            var requestCount = 0
            val (adapter, _) =
                adapterWithMock { _ ->
                    requestCount++
                    val tooMany = PlexMediaServerAdapter.MAX_MEDIA_CHILDREN + 1
                    respondJson(
                        """{"MediaContainer": {"size": 0, "totalSize": $tooMany, "Metadata": []}}""",
                    )
                }

            adapter.fetchMediaChildren("lib-huge", allLeaves = true).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            requestCount shouldBe 1
        }

        test("Plex.tv shared_servers and users XML endpoints enforce bounded streaming body limits") {
            val token = TestCredentials.plexToken(seed = "plex-xml-bound")
            val oversizedXml = "<MediaContainer>${"a".repeat(256)}</MediaContainer>"
            val engine =
                MockEngine { request ->
                    when (request.url.encodedPath) {
                        "/" ->
                            respondJson(
                                """{"MediaContainer":{"machineIdentifier":"mach-bound","friendlyName":"Plex","version":"1.41"}}""",
                            )
                        "/accounts" ->
                            respondJson(
                                """{"MediaContainer":{"Account":[{"id":1,"name":"owner"},{"id":2,"name":"guest"}]}}""",
                            )
                        "/api/v2/user" ->
                            respondJson("""{"id":100,"username":"owner","email":"owner@example.com"}""")
                        "/api/users" ->
                            respond(
                                content = oversizedXml,
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Xml.toString()),
                            )
                        "/api/servers/mach-bound/shared_servers" ->
                            respond(
                                content = oversizedXml,
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Xml.toString()),
                            )
                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }
            val adapter =
                PlexMediaServerAdapter(
                    config = PlexConfig(baseUrl = "http://plex.local:32400", token = token),
                    httpClient = createPlexHttpClient(engine = engine),
                    plexTvBaseUrl = "https://plex.tv",
                    maxPlexTvXmlBytes = 64,
                )

            // fetchUserLibraryAccess propagates PAYLOAD_TOO_LARGE when shared_servers XML exceeds limit
            val accessErr =
                adapter
                    .fetchUserLibraryAccess()
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            accessErr.reason shouldBe UpstreamFailureReason.PAYLOAD_TOO_LARGE
            accessErr.message shouldContain "exceeds maximum size"

            // fetchUsers degrades safely when optional plex.tv /api/users XML exceeds limit (keeps /accounts entries)
            val roster = adapter.fetchUserRoster().shouldBeRight()
            roster.complete shouldBe false
            roster.users.map { it.username }.shouldContain("guest")
        }

        test("fetchActiveSessions bounds concurrent withSourceSpecs metadata lookups via semaphore") {
            val sessionCount = 20
            val inFlight = AtomicInteger(0)
            val maxInFlight = AtomicInteger(0)
            val sessionsJson =
                """{"MediaContainer":{"size":$sessionCount,"Metadata":[""" +
                    (1..sessionCount).joinToString(",") { idx ->
                        val rk = 9000 + idx
                        """{"sessionKey":"s-$idx","ratingKey":"$rk","type":"movie","title":"Movie $idx",""" +
                            """"Media":[{"id":"m-$idx","selected":true,"container":"mpegts","videoCodec":"h264","audioCodec":"aac",""" +
                            """"Part":[{"decision":"transcode"}]}],""" +
                            """"User":{"id":"2002","title":"yuki"},""" +
                            """"Player":{"machineIdentifier":"p-$idx","product":"Plex Web","state":"playing"},""" +
                            """"TranscodeSession":{"videoDecision":"transcode","audioDecision":"transcode",""" +
                            """"videoCodec":"h264","audioCodec":"aac","container":"mpegts"}}"""
                    } +
                    """]}}"""
            val (adapter, _) =
                adapterWithMock { request ->
                    when {
                        request.url.encodedPath == "/status/sessions" -> respondJson(sessionsJson)
                        request.url.encodedPath.startsWith("/library/metadata/") -> {
                            val rk = request.url.encodedPath.removePrefix("/library/metadata/")
                            val current = inFlight.incrementAndGet()
                            maxInFlight.updateAndGet { prev -> maxOf(prev, current) }
                            try {
                                delay(25)
                                respondJson(
                                    """{"MediaContainer":{"size":1,"Metadata":[{"ratingKey":"$rk","type":"movie",""" +
                                        """"title":"Movie $rk","Media":[{"id":"m-${rk.toInt() - 9000}",""" +
                                        """"container":"mkv","videoCodec":"hevc","audioCodec":"truehd"}]}]}}""",
                                )
                            } finally {
                                inFlight.decrementAndGet()
                            }
                        }
                        else -> error("Unexpected request: ${request.url.encodedPath}")
                    }
                }

            val sessions = adapter.fetchActiveSessions().shouldBeRight()
            sessions shouldHaveSize sessionCount
            sessions.map { it.sessionKey } shouldBe (1..sessionCount).map { "s-$it" }
            sessions.forEach { session ->
                session.technical.container shouldBe "mkv"
                session.technical.videoCodec shouldBe "hevc"
                session.technical.audioCodec shouldBe "truehd"
            }
            maxInFlight.get() shouldBeGreaterThan 1
            maxInFlight.get() shouldBeLessThanOrEqual MAX_CONCURRENT_SOURCE_SPEC_LOOKUPS
        }
    })
