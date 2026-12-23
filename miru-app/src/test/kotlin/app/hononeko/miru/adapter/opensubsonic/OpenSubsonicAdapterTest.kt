package app.hononeko.miru.adapter.opensubsonic

import app.hononeko.miru.adapter.LibraryItemType
import app.hononeko.miru.adapter.MediaServerCategory
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.PlaybackState
import app.hononeko.miru.adapter.ServerAuthMethod
import app.hononeko.miru.adapter.ServerCredentials
import app.hononeko.miru.adapter.ServerInstanceConnectionConfig
import app.hononeko.miru.adapter.subsonic.createSubsonicHttpClient
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.MediaServerRecord
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.HttpRequestData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

private const val OS_BASE_URL = "http://gonic.local:4747"

private fun osJsonHeaders() = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())

class OpenSubsonicAdapterTest :
    FunSpec({
        test("Token apiKeyAuthentication sends apiKey without u and activates playbackReport extension from health probe") {
            val recorded = mutableListOf<HttpRequestData>()
            val engine =
                MockEngine { req ->
                    recorded += req
                    when (req.url.encodedPath) {
                        "/rest/ping" ->
                            respond(
                                """{"subsonic-response":{"status":"ok","version":"1.16.1",""" +
                                    """"type":"gonic","serverVersion":"0.17.0","openSubsonic":true}}""",
                                HttpStatusCode.OK,
                                osJsonHeaders(),
                            )

                        "/rest/getOpenSubsonicExtensions" ->
                            respond(
                                """{"subsonic-response":{"status":"ok","version":"1.16.1",""" +
                                    """"openSubsonicExtensions":[{"name":"apiKeyAuthentication","versions":[1]},""" +
                                    """{"name":"playbackReport","versions":[1]}]}}""",
                                HttpStatusCode.OK,
                                osJsonHeaders(),
                            )

                        "/rest/getNowPlaying" ->
                            respond(
                                """{"subsonic-response":{"status":"ok","version":"1.16.1","nowPlaying":{"entry":[""" +
                                    """{"id":"t1","title":"Nude","album":"In Rainbows","artist":"Radiohead",""" +
                                    """"duration":255,"minutesAgo":1,"username":"alice","position":42000,"state":"paused"}]}}}""",
                                HttpStatusCode.OK,
                                osJsonHeaders(),
                            )

                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }

            val adapter =
                OpenSubsonicMediaServerAdapter(
                    baseUrl = OS_BASE_URL,
                    credentials = ServerCredentials.Token("os-api-key-123"),
                    httpClient = createSubsonicHttpClient(engine = engine),
                )

            val identity = adapter.checkHealth().shouldBeRight()
            identity.friendlyName shouldBe "Gonic"
            identity.version shouldBe "0.17.0"

            val sessions = adapter.fetchActiveSessions().shouldBeRight()
            sessions shouldHaveSize 1
            sessions.first().state shouldBe PlaybackState.PAUSED
            sessions.first().viewOffsetMs shouldBe 42_000L

            recorded.forEach { req ->
                req.url.parameters["apiKey"] shouldBe "os-api-key-123"
                req.url.parameters["u"].shouldBeNull()
            }
        }

        test("non-admin Subsonic error 50 on getUsers gracefully falls back to getUser with incomplete roster") {
            val engine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/rest/getUsers" ->
                            respond(
                                """{"subsonic-response":{"status":"failed","error":{"code":50,""" +
                                    """"message":"User is not authorized for the given operation"}}}""",
                                HttpStatusCode.OK,
                                osJsonHeaders(),
                            )

                        "/rest/getUser" -> {
                            req.url.parameters["username"] shouldBe "listener"
                            respond(
                                """{"subsonic-response":{"status":"ok","version":"1.16.1","user":{""" +
                                    """"username":"listener","email":"listener@example.test",""" +
                                    """"adminRole":false,"folder":[1,3]}}}""",
                                HttpStatusCode.OK,
                                osJsonHeaders(),
                            )
                        }

                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }

            val adapter =
                OpenSubsonicMediaServerAdapter(
                    baseUrl = OS_BASE_URL,
                    credentials = ServerCredentials.UsernamePassword("listener", "pw123"),
                    httpClient = createSubsonicHttpClient(engine = engine),
                )

            val roster = adapter.fetchUserRoster().shouldBeRight()
            roster.complete shouldBe false
            roster.users shouldHaveSize 1
            roster.users.first().username shouldBe "listener"
            roster.users.first().isAdmin shouldBe false

            val access = adapter.fetchUserLibraryAccess().shouldBeRight()
            access shouldHaveSize 1
            access.first().allLibraries shouldBe false
            access.first().sectionKeys shouldBe setOf("1", "3")
        }

        test("supports artist, album, and track library counts, paging, newest sort, details, and media children including allLeaves") {
            val engine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/rest/getArtists" ->
                            respond(
                                """{"subsonic-response":{"status":"ok","version":"1.16.1","artists":{"index":[""" +
                                    """{"name":"H","artist":[{"id":"ar-1","name":"Hans Zimmer","albumCount":2,""" +
                                    """"musicBrainzId":"e6de1f3b-6484-491c-88dd-6d619f142abc"}]},""" +
                                    """{"name":"R","artist":[{"id":"ar-2","name":"Radiohead","albumCount":1}]}]}}}""",
                                HttpStatusCode.OK,
                                osJsonHeaders(),
                            )

                        "/rest/getAlbumList2" ->
                            respond(
                                """{"subsonic-response":{"status":"ok","version":"1.16.1","albumList2":{"album":[""" +
                                    """{"id":"al-1","name":"Inception","artist":"Hans Zimmer",""" +
                                    """"artistId":"ar-1","songCount":2,"year":2010},""" +
                                    """{"id":"al-2","name":"Interstellar","artist":"Hans Zimmer",""" +
                                    """"artistId":"ar-1","year":2014}]}}}""",
                                HttpStatusCode.OK,
                                osJsonHeaders(),
                            )

                        "/rest/getArtist" ->
                            respond(
                                """{"subsonic-response":{"status":"ok","version":"1.16.1","artist":{""" +
                                    """"id":"ar-1","name":"Hans Zimmer","albumCount":2,"album":[""" +
                                    """{"id":"al-1","name":"Inception","artist":"Hans Zimmer",""" +
                                    """"artistId":"ar-1","songCount":2},""" +
                                    """{"id":"al-2","name":"Interstellar","artist":"Hans Zimmer",""" +
                                    """"artistId":"ar-1","songCount":1}]}}}""",
                                HttpStatusCode.OK,
                                osJsonHeaders(),
                            )

                        "/rest/getAlbum" ->
                            when (req.url.parameters["id"]) {
                                "al-1" ->
                                    respond(
                                        """{"subsonic-response":{"status":"ok","version":"1.16.1","album":{""" +
                                            """"id":"al-1","name":"Inception","artist":"Hans Zimmer",""" +
                                            """"artistId":"ar-1","song":[""" +
                                            """{"id":"tr-1","title":"Dream Is Collapsing","album":"Inception",""" +
                                            """"albumId":"al-1","artist":"Hans Zimmer","artistId":"ar-1",""" +
                                            """"duration":143,"suffix":"flac"},""" +
                                            """{"id":"tr-2","title":"Time","album":"Inception","albumId":"al-1",""" +
                                            """"artist":"Hans Zimmer","artistId":"ar-1","duration":275,"suffix":"flac"}]}}}""",
                                        HttpStatusCode.OK,
                                        osJsonHeaders(),
                                    )

                                "al-2" ->
                                    respond(
                                        """{"subsonic-response":{"status":"ok","version":"1.16.1","album":{""" +
                                            """"id":"al-2","name":"Interstellar","artist":"Hans Zimmer",""" +
                                            """"artistId":"ar-1","song":[""" +
                                            """{"id":"tr-3","title":"Cornfield Chase","album":"Interstellar",""" +
                                            """"albumId":"al-2","artist":"Hans Zimmer","artistId":"ar-1",""" +
                                            """"duration":126,"suffix":"flac"}]}}}""",
                                        HttpStatusCode.OK,
                                        osJsonHeaders(),
                                    )

                                else ->
                                    respond(
                                        """{"subsonic-response":{"status":"failed","error":{"code":70,"message":"Not found"}}}""",
                                        HttpStatusCode.OK,
                                        osJsonHeaders(),
                                    )
                            }

                        "/rest/getSong" ->
                            if (req.url.parameters["id"] == "tr-2") {
                                respond(
                                    """{"subsonic-response":{"status":"ok","version":"1.16.1","song":{""" +
                                        """"id":"tr-2","title":"Time","album":"Inception","albumId":"al-1",""" +
                                        """"artist":"Hans Zimmer","artistId":"ar-1","duration":275,""" +
                                        """"suffix":"flac","size":30000000}}}""",
                                    HttpStatusCode.OK,
                                    osJsonHeaders(),
                                )
                            } else {
                                respond(
                                    """{"subsonic-response":{"status":"failed","error":{"code":70,"message":"Not found"}}}""",
                                    HttpStatusCode.OK,
                                    osJsonHeaders(),
                                )
                            }

                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }

            val adapter =
                OpenSubsonicMediaServerAdapter(
                    baseUrl = OS_BASE_URL,
                    credentials = ServerCredentials.Token("os-token"),
                    httpClient = createSubsonicHttpClient(engine = engine),
                )

            adapter.fetchLibraryCount("1", LibraryItemType.MOVIE).shouldBeRight() shouldBe 0
            adapter.fetchLibraryCount("1", LibraryItemType.ARTIST).shouldBeRight() shouldBe 2
            adapter.fetchLibraryCount("1", LibraryItemType.ALBUM).shouldBeRight() shouldBe 2
            adapter.fetchLibraryCount("1", LibraryItemType.TRACK).shouldBeRight() shouldBe 3

            val artistPage = adapter.fetchLibraryItems("1", start = 0, size = 1, itemType = LibraryItemType.ARTIST).shouldBeRight()
            artistPage.totalSize shouldBe 2
            artistPage.items.map { it.ratingKey } shouldContainExactly listOf("artist:ar-1")
            artistPage.items.first().providerGuid shouldBe "mbid://e6de1f3b-6484-491c-88dd-6d619f142abc"

            val trackPage = adapter.fetchLibraryItems("1", start = 1, size = 2, itemType = LibraryItemType.TRACK).shouldBeRight()
            trackPage.items.map { it.ratingKey } shouldContainExactly listOf("track:tr-2", "track:tr-3")

            adapter.fetchLibraryItems("1", start = 0, size = 5, itemType = LibraryItemType.EPISODE).shouldBeRight().items.shouldBeEmpty()

            val artistAlbums = adapter.fetchMediaChildren("artist:ar-1", allLeaves = false).shouldBeRight()
            artistAlbums.map { it.ratingKey } shouldContainExactly listOf("album:al-1", "album:al-2")

            val artistLeaves = adapter.fetchMediaChildren("artist:ar-1", allLeaves = true).shouldBeRight()
            artistLeaves.map { it.ratingKey } shouldContainExactly listOf("track:tr-1", "track:tr-2", "track:tr-3")

            val albumTracks = adapter.fetchMediaChildren("album:al-1").shouldBeRight()
            albumTracks.map { it.ratingKey } shouldContainExactly listOf("track:tr-1", "track:tr-2")

            adapter.fetchMediaChildren("track:tr-2").shouldBeRight().shouldBeEmpty()

            // Unprefixed lookup resolves track, then album
            adapter.fetchMediaDetails("tr-2").shouldBeRight().mediaType shouldBe MediaType.TRACK
            adapter.fetchMediaDetails("al-1").shouldBeRight().mediaType shouldBe MediaType.ALBUM
            adapter.fetchMediaChildren("al-1").shouldBeRight() shouldHaveSize 2

            adapter.terminateSession("s1", "reason").shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
        }

        test("OpenSubsonicMediaServerProvider opens polling-only connection and returns manual revocation notice") {
            val engine =
                MockEngine {
                    respond(
                        """{"subsonic-response":{"status":"ok","version":"1.16.1","type":"gonic","serverVersion":"0.17.0"}}""",
                        HttpStatusCode.OK,
                        osJsonHeaders(),
                    )
                }
            val provider = OpenSubsonicMediaServerProvider(httpClientEngineFactory = { engine })
            provider.category shouldBe MediaServerCategory.MUSIC
            provider.requiredFeature shouldBe MiruFeature.MUSIC_SERVERS
            provider.supportedAuthMethods shouldBe setOf(ServerAuthMethod.TOKEN, ServerAuthMethod.USERNAME_PASSWORD)
            provider.capabilities.supportsRealtime shouldBe false
            provider.capabilities.supportsDeepLinks shouldBe false

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val opened =
                provider.openConnection(
                    config =
                        ServerInstanceConnectionConfig(
                            baseUrl = OS_BASE_URL,
                            credentials = ServerCredentials.Token("api-key-1"),
                            pollIntervalSeconds = 15,
                            websocketEnabled = true,
                        ),
                    pipelineScope = scope,
                )
            opened.notificationSource.shouldBeNull()
            opened.adapter.checkHealth().shouldBeRight().friendlyName shouldBe "Gonic"
            opened.onClose()

            val revocation =
                provider.revokeCredentials(
                    record =
                        MediaServerRecord(
                            id = "srv-os",
                            name = "Gonic",
                            serverType = "opensubsonic",
                            machineId = "gonic:abc",
                            baseUrl = OS_BASE_URL,
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    plainSecret = "api-key-1",
                )
            revocation.revoked shouldBe false
            revocation.notice.shouldNotBeNull() shouldContain "OpenSubsonic"
        }

        test(
            "multi-folder OpenSubsonic fails closed on uncached sectionKey, resolves cold-miss coverArt ID, " +
                "and handles non-admin tokenInfo",
        ) {
            val coverArtRequestedIds = mutableListOf<String>()
            val engine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/rest/getMusicFolders" ->
                            respond(
                                """{"subsonic-response":{"status":"ok","version":"1.16.1",""" +
                                    """"musicFolders":{"musicFolder":[{"id":1,"name":"Public"},{"id":2,"name":"Private"}]}}}""",
                                HttpStatusCode.OK,
                                osJsonHeaders(),
                            )

                        "/rest/getAlbum" ->
                            respond(
                                """{"subsonic-response":{"status":"ok","version":"1.16.1",""" +
                                    """"album":{"id":"42","name":"Album","coverArt":"al-42","song":[]}}}""",
                                HttpStatusCode.OK,
                                osJsonHeaders(),
                            )

                        "/rest/getCoverArt" -> {
                            coverArtRequestedIds += req.url.parameters["id"].orEmpty()
                            respond(byteArrayOf(1, 2, 3), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/png"))
                        }

                        "/rest/getUsers" ->
                            respond(
                                """{"subsonic-response":{"status":"failed","error":{"code":50,"message":"Not admin"}}}""",
                                HttpStatusCode.OK,
                                osJsonHeaders(),
                            )

                        "/rest/tokenInfo" ->
                            respond(
                                """{"subsonic-response":{"status":"ok","version":"1.16.1","tokenInfo":{"username":"listener"}}}""",
                                HttpStatusCode.OK,
                                osJsonHeaders(),
                            )

                        "/rest/getUser" -> {
                            req.url.parameters["username"] shouldBe "listener"
                            respond(
                                """{"subsonic-response":{"status":"ok","version":"1.16.1",""" +
                                    """"user":{"username":"listener","adminRole":false,"folder":[1]}}}""",
                                HttpStatusCode.OK,
                                osJsonHeaders(),
                            )
                        }

                        "/rest/getOpenSubsonicExtensions" ->
                            respond(
                                """{"subsonic-response":{"status":"ok","version":"1.16.1",""" +
                                    """"openSubsonicExtensions":[{"name":"playbackReport","versions":[1]}]}}""",
                                HttpStatusCode.OK,
                                osJsonHeaders(),
                            )

                        "/rest/getNowPlaying" ->
                            respond(
                                """{"subsonic-response":{"status":"ok","version":"1.16.1","nowPlaying":{"entry":[""" +
                                    """{"id":"t1","title":"Song","username":"listener","duration":200,""" +
                                    """"positionMs":45000,"state":"paused"}]}}}""",
                                HttpStatusCode.OK,
                                osJsonHeaders(),
                            )

                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }

            val adapter =
                OpenSubsonicMediaServerAdapter(
                    baseUrl = OS_BASE_URL,
                    credentials = ServerCredentials.Token("non-admin-api-key"),
                    httpClient = createSubsonicHttpClient(engine = engine),
                )

            // Multi-folder server must not stamp folder "1" onto uncached items
            adapter.fetchLibrarySections().shouldBeRight() shouldHaveSize 2
            adapter.fetchMediaSectionKey("album:42").shouldBeRight() shouldBe null

            // Cold-miss artwork lookup resolves album:42 -> coverArt "al-42"
            val freshAdapter =
                OpenSubsonicMediaServerAdapter(
                    baseUrl = OS_BASE_URL,
                    credentials = ServerCredentials.Token("non-admin-api-key"),
                    httpClient = createSubsonicHttpClient(engine = engine),
                )
            val path = freshAdapter.mediaArtworkPath("album:42", isBackdrop = false).shouldNotBeNull()
            freshAdapter.fetchArtwork(path).shouldBeRight()
            coverArtRequestedIds shouldContainExactly listOf("al-42")

            // Non-admin Token resolves username via /rest/tokenInfo before calling /rest/getUser
            val roster = adapter.fetchUserRoster().shouldBeRight()
            roster.complete shouldBe false
            roster.users.map { it.username } shouldContainExactly listOf("listener")

            // Lazy extension probe on fetchActiveSessions without prior checkHealth picks up positionMs
            val sessions = adapter.fetchActiveSessions().shouldBeRight()
            sessions shouldHaveSize 1
            sessions.first().viewOffsetMs shouldBe 45_000L
        }
    })
