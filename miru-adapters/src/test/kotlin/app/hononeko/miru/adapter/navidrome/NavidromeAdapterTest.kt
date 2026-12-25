package app.hononeko.miru.adapter.navidrome

import app.hononeko.miru.adapter.LibraryItemType
import app.hononeko.miru.adapter.MediaServerCategory
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.ServerAuthMethod
import app.hononeko.miru.adapter.ServerCredentials
import app.hononeko.miru.adapter.ServerInstanceConnectionConfig
import app.hononeko.miru.auth.TestCredentials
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
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.IOException

private const val ND_BASE_URL = "http://navidrome.local:4533"

private fun ndJsonHeaders(totalCount: Int? = null, rotatedJwt: String? = null) =
    headersOf(
        *buildList {
            add(HttpHeaders.ContentType to listOf(ContentType.Application.Json.toString()))
            if (totalCount != null) {
                add(NAVIDROME_TOTAL_COUNT_HEADER to listOf(totalCount.toString()))
            }
            if (rotatedJwt != null) {
                add(NAVIDROME_AUTH_HEADER to listOf(rotatedJwt))
            }
        }.toTypedArray(),
    )

class NavidromeAdapterTest :
    FunSpec({
        test("NavidromeAuthSession rotates JWT from X-ND-Authorization header and re-authenticates once on 401") {
            var loginCalls = 0
            val seenAuthHeaders = mutableListOf<String?>()
            val engine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/auth/login" -> {
                            loginCalls++
                            val token = if (loginCalls == 1) "jwt-initial-111" else "jwt-reauth-333"
                            respond(
                                """{"id":"u1","username":"alice","isAdmin":true,"token":"$token",""" +
                                    """"subsonicSalt":"salt1","subsonicToken":"stok1"}""",
                                HttpStatusCode.OK,
                                ndJsonHeaders(),
                            )
                        }

                        NavidromeMediaServerAdapter.KEEPALIVE_PATH -> {
                            val auth = req.headers[NAVIDROME_AUTH_HEADER]
                            seenAuthHeaders += auth
                            when (auth) {
                                "Bearer jwt-initial-111" ->
                                    respond(
                                        """{"response":"ok","id":"keepalive"}""",
                                        HttpStatusCode.OK,
                                        ndJsonHeaders(rotatedJwt = "Bearer jwt-rotated-222"),
                                    )

                                "Bearer jwt-rotated-222" ->
                                    respond("", HttpStatusCode.Unauthorized)

                                "Bearer jwt-reauth-333" ->
                                    respond("""{"response":"ok","id":"keepalive"}""", HttpStatusCode.OK, ndJsonHeaders())

                                else -> respond("", HttpStatusCode.Unauthorized)
                            }
                        }

                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }

            val session =
                NavidromeAuthSession(
                    baseUrl = ND_BASE_URL,
                    credentials = ServerCredentials.UsernamePassword("alice", "pw-secret-99"),
                    httpClient = createNavidromeHttpClient(engine = engine),
                )

            session.getNativeJson(NavidromeMediaServerAdapter.KEEPALIVE_PATH).shouldBeRight()
            session.getNativeJson(NavidromeMediaServerAdapter.KEEPALIVE_PATH).shouldBeRight()

            loginCalls shouldBe 2
            seenAuthHeaders shouldContainExactly
                listOf("Bearer jwt-initial-111", "Bearer jwt-rotated-222", "Bearer jwt-reauth-333")

            val subsonicParams = session.subsonicAuthParams().shouldBeRight().toMap()
            subsonicParams["u"] shouldBe "alice"
            subsonicParams["s"] shouldBe "salt1"
            subsonicParams["t"] shouldBe "stok1"

            val sanitized =
                session.sanitize(
                    "Error on /api/events?jwt=jwt-reauth-333 with pw-secret-99 and stok1",
                )
            sanitized shouldNotContain "jwt-reauth-333"
            sanitized shouldNotContain "pw-secret-99"
            sanitized shouldNotContain "stok1"
        }

        test("native mode maps X-Total-Count, file sizes, genres, mbid GUIDs, children, and non-admin user fallback") {
            val engine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/auth/login" ->
                            respond(
                                """{"id":"u2","username":"bob","isAdmin":false,"token":"jwt-bob",""" +
                                    """"subsonicSalt":"bsalt","subsonicToken":"btok"}""",
                                HttpStatusCode.OK,
                                ndJsonHeaders(),
                            )

                        "/api/user" -> respond("", HttpStatusCode.Forbidden)

                        "/rest/getUsers" ->
                            respond(
                                """{"subsonic-response":{"status":"failed","error":{"code":50,"message":"Forbidden"}}}""",
                                HttpStatusCode.OK,
                                ndJsonHeaders(),
                            )

                        "/rest/getUser" ->
                            respond(
                                """{"subsonic-response":{"status":"ok","version":"1.16.1","user":{""" +
                                    """"username":"bob","email":"bob@example.test","adminRole":false}}}""",
                                HttpStatusCode.OK,
                                ndJsonHeaders(),
                            )

                        "/api/artist" ->
                            respond(
                                """[{"id":"ar-1","name":"Radiohead","albumCount":9,"songCount":110,""" +
                                    """"size":4500000000,"genres":[{"name":"Alternative"}],""" +
                                    """"mbzArtistId":"a74b1b7f-71a5-4011-9441-d0b5e4122711"}]""",
                                HttpStatusCode.OK,
                                ndJsonHeaders(totalCount = 42),
                            )

                        "/api/album" -> {
                            val total = if (req.url.parameters["artist_id"] != null) 1 else 128
                            respond(
                                """[{"id":"al-1","name":"OK Computer","albumArtist":"Radiohead",""" +
                                    """"albumArtistId":"ar-1","maxYear":1997,"songCount":12,"duration":3201.4,""" +
                                    """"size":380000000,"genre":"Alternative","genres":[{"name":"Rock"}],""" +
                                    """"createdAt":"2025-01-01T00:00:00Z",""" +
                                    """"mbzReleaseId":"b1392450-e666-3926-a536-22c65f834433","libraryId":1}]""",
                                HttpStatusCode.OK,
                                ndJsonHeaders(totalCount = total),
                            )
                        }

                        "/api/song" -> {
                            val isChildQuery =
                                req.url.parameters["artists_id"] != null || req.url.parameters["album_id"] != null
                            respond(
                                """[{"id":"tr-1","title":"Paranoid Android","album":"OK Computer","albumId":"al-1",""" +
                                    """"artist":"Radiohead","artistId":"ar-1","trackNumber":2,"discNumber":1,""" +
                                    """"year":1997,"duration":383.2,"size":42000000,"suffix":"FLAC","bitRate":1024,""" +
                                    """"channels":2,"genre":"Alternative","genres":[{"name":"Art Rock"}],""" +
                                    """"createdAt":"2025-01-01T00:00:00Z",""" +
                                    """"mbzRecordingId":"9f9cf187-d6f9-437f-9d98-d59cdbd52757","libraryId":1}]""",
                                HttpStatusCode.OK,
                                ndJsonHeaders(totalCount = if (isChildQuery) 1 else 1520),
                            )
                        }

                        "/api/song/tr-1" ->
                            respond(
                                """{"id":"tr-1","title":"Paranoid Android","album":"OK Computer","albumId":"al-1",""" +
                                    """"artist":"Radiohead","artistId":"ar-1","duration":383.2,"size":42000000,""" +
                                    """"suffix":"flac","bitRate":1024,"channels":2,"libraryId":1}""",
                                HttpStatusCode.OK,
                                ndJsonHeaders(),
                            )

                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }

            val adapter =
                NavidromeMediaServerAdapter(
                    baseUrl = ND_BASE_URL,
                    credentials = ServerCredentials.UsernamePassword("bob", "bob-pw"),
                    httpClient = createNavidromeHttpClient(engine = engine),
                )

            val roster = adapter.fetchUserRoster().shouldBeRight()
            roster.complete shouldBe false
            roster.users.map { it.username } shouldContainExactly listOf("bob")

            adapter.fetchLibraryCount("1", LibraryItemType.ARTIST).shouldBeRight() shouldBe 42
            adapter.fetchLibraryCount("1", LibraryItemType.ALBUM).shouldBeRight() shouldBe 128
            adapter.fetchLibraryCount("1", LibraryItemType.TRACK).shouldBeRight() shouldBe 1520
            adapter.fetchLibraryCount("1", LibraryItemType.MOVIE).shouldBeRight() shouldBe 0

            val artists = adapter.fetchLibraryItems("1", 0, 10, LibraryItemType.ARTIST).shouldBeRight()
            artists.totalSize shouldBe 42
            artists.items.first().fileSizeBytes shouldBe 4_500_000_000L
            artists.items.first().providerGuid shouldBe "mbid://a74b1b7f-71a5-4011-9441-d0b5e4122711"

            val albums = adapter.fetchLibraryItems("1", 0, 10, LibraryItemType.ALBUM).shouldBeRight()
            albums.totalSize shouldBe 128
            albums.items.first().fileSizeBytes shouldBe 380_000_000L
            albums.items.first().genres shouldContainExactly listOf("Alternative", "Rock")
            albums.items.first().providerGuid shouldBe "mbid://b1392450-e666-3926-a536-22c65f834433"

            val tracks = adapter.fetchRecentLibraryItems("1", 0, 10, LibraryItemType.TRACK).shouldBeRight()
            tracks.totalSize shouldBe 1520
            tracks.items.first().fileSizeBytes shouldBe 42_000_000L
            tracks.items.first().audioCodec shouldBe "flac"
            tracks.items.first().providerGuid shouldBe "mbid://9f9cf187-d6f9-437f-9d98-d59cdbd52757"

            adapter.fetchLibraryItems("1", 0, 10, LibraryItemType.EPISODE).shouldBeRight().items.shouldBeEmpty()

            adapter.fetchMediaChildren("artist:ar-1", allLeaves = false).shouldBeRight() shouldHaveSize 1
            adapter.fetchMediaChildren("artist:ar-1", allLeaves = true).shouldBeRight() shouldHaveSize 1
            adapter.fetchMediaChildren("album:al-1").shouldBeRight() shouldHaveSize 1
            adapter.fetchMediaChildren("track:tr-1").shouldBeRight().shouldBeEmpty()
            adapter.fetchMediaDetails("tr-1").shouldBeRight().mediaType shouldBe MediaType.TRACK
        }

        test("TOKEN-only mode runs via OpenSubsonic apiKeyAuthentication without /auth/login or SSE listener") {
            var sawLogin = false
            val engine =
                MockEngine { req ->
                    if (req.url.encodedPath == "/auth/login") sawLogin = true
                    req.url.parameters["apiKey"] shouldBe "nd-api-key-777"
                    req.url.parameters["u"].shouldBeNull()
                    when (req.url.encodedPath) {
                        "/rest/ping" ->
                            respond(
                                """{"subsonic-response":{"status":"ok","version":"1.16.1",""" +
                                    """"type":"navidrome","serverVersion":"0.55.2"}}""",
                                HttpStatusCode.OK,
                                ndJsonHeaders(),
                            )

                        "/rest/getAlbumList2" ->
                            respond(
                                """{"subsonic-response":{"status":"ok","version":"1.16.1","albumList2":{"album":[""" +
                                    """{"id":"al-1","name":"In Rainbows","artist":"Radiohead","songCount":10}]}}}""",
                                HttpStatusCode.OK,
                                ndJsonHeaders(),
                            )

                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }

            val provider = NavidromeMediaServerProvider(httpClientEngineFactory = { engine })
            provider.category shouldBe MediaServerCategory.MUSIC
            provider.requiredFeature shouldBe MiruFeature.MUSIC
            provider.supportedAuthMethods shouldBe setOf(ServerAuthMethod.USERNAME_PASSWORD, ServerAuthMethod.TOKEN)

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val opened =
                provider.openConnection(
                    config =
                        ServerInstanceConnectionConfig(
                            baseUrl = ND_BASE_URL,
                            credentials = ServerCredentials.Token("nd-api-key-777"),
                            pollIntervalSeconds = 15,
                            websocketEnabled = true,
                        ),
                    pipelineScope = scope,
                )
            opened.notificationSource.shouldBeNull()
            opened.adapter.capabilities.supportsRealtime shouldBe false
            opened.adapter.realtimeEvents.shouldBeNull()
            opened.adapter.checkHealth().shouldBeRight().friendlyName shouldBe "Navidrome"
            val catalog = opened.adapter.libraryCatalog.shouldNotBeNull()
            catalog.fetchLibraryCount("1", LibraryItemType.ALBUM).shouldBeRight() shouldBe 1
            catalog.fetchRecentLibraryItems("1", 0, 5, LibraryItemType.ALBUM).shouldBeRight().items shouldHaveSize 1
            sawLogin shouldBe false
            opened.onClose()

            val revocation =
                provider.revokeCredentials(
                    record =
                        MediaServerRecord(
                            id = "srv-nd",
                            name = "Navidrome",
                            serverType = "navidrome",
                            machineId = "navidrome:1",
                            baseUrl = ND_BASE_URL,
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    plainSecret = "nd-api-key-777",
                )
            revocation.revoked shouldBe false
            revocation.notice.shouldNotBeNull() shouldContain "Navidrome"
        }

        test("NavidromeAuthSession reports IOException and invalid login errors cleanly without leaking secrets") {
            val ioSession =
                NavidromeAuthSession(
                    baseUrl = ND_BASE_URL,
                    credentials = ServerCredentials.UsernamePassword("alice", "pw-top-secret"),
                    httpClient =
                        createNavidromeHttpClient(
                            engine = MockEngine { throw IOException("Refused for pw-top-secret") },
                        ),
                )
            val err = ioSession.currentJwt().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            err.message shouldNotContain "pw-top-secret"

            val emptyJwtSession =
                NavidromeAuthSession(
                    baseUrl = ND_BASE_URL,
                    credentials = ServerCredentials.UsernamePassword("alice", "pw-top-secret"),
                    httpClient =
                        createNavidromeHttpClient(
                            engine =
                                MockEngine {
                                    respond("""{"id":"u1","username":"alice","token":""}""", HttpStatusCode.OK, ndJsonHeaders())
                                },
                        ),
                )
            emptyJwtSession.currentJwt().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamAuthError>()
        }

        test("password-mode checkHealth calls /api/keepalive/<segment> matching Navidrome's chi /keepalive/* route") {
            val seenPaths = mutableListOf<String>()
            val engine =
                MockEngine { req ->
                    val path = req.url.encodedPath
                    seenPaths += path
                    when {
                        path == "/auth/login" ->
                            respond(
                                """{"id":"u1","username":"alice","isAdmin":true,"token":"jwt-check",""" +
                                    """"subsonicSalt":"salt1","subsonicToken":"stok1"}""",
                                HttpStatusCode.OK,
                                ndJsonHeaders(),
                            )

                        // Navidrome registers r.Get("/keepalive/*", ...), so bare /api/keepalive returns 404.
                        path.startsWith("/api/keepalive/") ->
                            respond("""{"response":"ok","id":"keepalive"}""", HttpStatusCode.OK, ndJsonHeaders())

                        path == "/rest/ping" ->
                            respond(
                                """{"subsonic-response":{"status":"ok","version":"1.16.1",""" +
                                    """"type":"navidrome","serverVersion":"0.66.0","openSubsonic":true}}""",
                                HttpStatusCode.OK,
                                ndJsonHeaders(),
                            )

                        path == "/rest/getOpenSubsonicExtensions" ->
                            respond(
                                """{"subsonic-response":{"status":"ok","version":"1.16.1","openSubsonicExtensions":[]}}""",
                                HttpStatusCode.OK,
                                ndJsonHeaders(),
                            )

                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }

            val adapter =
                NavidromeMediaServerAdapter(
                    baseUrl = ND_BASE_URL,
                    credentials = ServerCredentials.UsernamePassword("alice", "pw-secret"),
                    httpClient = createNavidromeHttpClient(engine = engine),
                )

            val identity = adapter.checkHealth().shouldBeRight()
            identity.friendlyName shouldBe "Navidrome"
            identity.version shouldBe "0.66.0"
            seenPaths shouldContainExactly
                listOf(
                    "/auth/login",
                    "/api/keepalive/keepalive",
                    "/rest/ping",
                    "/rest/getOpenSubsonicExtensions",
                )
        }

        test("Navidrome adapter passes library_id, maps mbzRecordingID/mbzArtistId, prefixes coverArt IDs, and handles Go zero values") {
            val seenLibraryIds = mutableListOf<String?>()
            val engine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/auth/login" ->
                            respond(
                                """{"id":"u1","username":"alice","isAdmin":true,"token":"jwt-nd-1"}""",
                                HttpStatusCode.OK,
                                ndJsonHeaders(),
                            )

                        "/api/song" -> {
                            seenLibraryIds += req.url.parameters["library_id"]
                            respond(
                                """[{"id":"abc123","title":"Time","album":"Inception","albumId":"","artist":"Hans Zimmer",""" +
                                    """"artistId":"art1","duration":275.0,"mbzRecordingID":"e6de1f3b-6484-491c-88dd-6d619f142abc",""" +
                                    """"mbzArtistId":"f1111111-1111-1111-1111-111111111111","libraryId":0}]""",
                                HttpStatusCode.OK,
                                ndJsonHeaders(), // No X-Total-Count header -> tests fallback
                            )
                        }

                        "/api/user" ->
                            respond(
                                """[{"id":"u1","userName":"alice","isAdmin":true},""" +
                                    """{"id":"u2","userName":"bob","isAdmin":false,"libraries":[{"id":2,"name":"Classical"}]}]""",
                                HttpStatusCode.OK,
                                ndJsonHeaders(),
                            )

                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }

            val adapter =
                NavidromeMediaServerAdapter(
                    baseUrl = ND_BASE_URL,
                    credentials = ServerCredentials.UsernamePassword("alice", "pw-secret"),
                    httpClient = createNavidromeHttpClient(engine = engine),
                )

            // Prefixes bare opaque Navidrome IDs for /rest/getCoverArt
            adapter.mediaArtworkPath("artist:019378a7", isBackdrop = false) shouldBe "/rest/getCoverArt/ar-019378a7"
            adapter.mediaArtworkPath("album:019378a7", isBackdrop = false) shouldBe "/rest/getCoverArt/al-019378a7"
            adapter.mediaArtworkPath("track:019378a7", isBackdrop = false) shouldBe "/rest/getCoverArt/mf-019378a7"

            val page = adapter.fetchLibraryItems("2", start = 0, size = 1, itemType = LibraryItemType.TRACK).shouldBeRight()
            seenLibraryIds shouldContainExactly listOf("2")
            // Missing X-Total-Count with full page (1 >= 1) reports totalSize = start + items + 1 so sync doesn't truncate
            page.totalSize shouldBe 2
            val track = page.items.single()
            track.sectionKey shouldBe "2" // Go zero libraryId=0 falls back to sectionKey
            track.thumbPath shouldBe "/rest/getCoverArt/mf-abc123" // empty albumId="" falls back to mf-<id>
            track.providerGuid shouldBe "mbid://e6de1f3b-6484-491c-88dd-6d619f142abc"
            track.grandparentProviderGuid shouldBe "mbid://f1111111-1111-1111-1111-111111111111"

            val access = adapter.fetchUserLibraryAccess().shouldBeRight()
            access.first { it.externalUserId == "alice" }.allLibraries shouldBe true
            val bobAccess = access.first { it.externalUserId == "bob" }
            bobAccess.allLibraries shouldBe false
            bobAccess.sectionKeys shouldBe setOf("2")
        }

        test("native pagination continues across capped short pages using X-Total-Count and flags truncated empty pages") {
            val password = TestCredentials.password(seed = "nd-paging-pw")
            val jwt = TestCredentials.jwt(subject = "admin", seed = "nd-paging-jwt")
            val requestedStarts = mutableListOf<String?>()
            val cappedUsersEngine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/auth/login" ->
                            respond(
                                """{"id":"u1","username":"admin","isAdmin":true,"token":"$jwt"}""",
                                HttpStatusCode.OK,
                                ndJsonHeaders(),
                            )

                        "/api/user" -> {
                            val startParam = req.url.parameters["_start"]
                            requestedStarts += startParam
                            val startIdx = startParam?.toIntOrNull() ?: 0
                            val count = (450 - startIdx).coerceIn(0, 200)
                            val body =
                                (startIdx until startIdx + count).joinToString(prefix = "[", postfix = "]") { idx ->
                                    """{"id":"u$idx","userName":"user$idx","isAdmin":false}"""
                                }
                            respond(body, HttpStatusCode.OK, ndJsonHeaders(totalCount = 450))
                        }

                        "/api/song" -> {
                            val startIdx = req.url.parameters["_start"]?.toIntOrNull() ?: 0
                            val count = (5 - startIdx).coerceIn(0, 2)
                            val body =
                                (startIdx until startIdx + count).joinToString(prefix = "[", postfix = "]") { idx ->
                                    """{"id":"tr-$idx","title":"Track $idx","albumId":"al-1"}"""
                                }
                            respond(body, HttpStatusCode.OK, ndJsonHeaders(totalCount = 5))
                        }

                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }
            val cappedAdapter =
                NavidromeMediaServerAdapter(
                    baseUrl = ND_BASE_URL,
                    credentials = ServerCredentials.UsernamePassword("admin", password),
                    httpClient = createNavidromeHttpClient(engine = cappedUsersEngine),
                )
            val fullRoster = cappedAdapter.fetchUserRoster().shouldBeRight()
            fullRoster.complete shouldBe true
            fullRoster.users shouldHaveSize 450
            requestedStarts shouldContainExactly listOf("0", "200", "400")

            val albumSongs = cappedAdapter.fetchMediaChildren("album:al-1").shouldBeRight()
            albumSongs shouldHaveSize 5

            // Unexpected empty page mid-pagination must mark complete = false instead of deactivating unfetched users.
            val truncatedEngine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/auth/login" ->
                            respond(
                                """{"id":"u1","username":"admin","isAdmin":true,"token":"$jwt"}""",
                                HttpStatusCode.OK,
                                ndJsonHeaders(),
                            )

                        "/api/user" -> {
                            val startIdx = req.url.parameters["_start"]?.toIntOrNull() ?: 0
                            val body =
                                if (startIdx == 0) {
                                    (0 until 200).joinToString(prefix = "[", postfix = "]") { idx ->
                                        """{"id":"u$idx","userName":"user$idx","isAdmin":false}"""
                                    }
                                } else {
                                    "[]"
                                }
                            respond(body, HttpStatusCode.OK, ndJsonHeaders(totalCount = 450))
                        }

                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }
            val truncatedAdapter =
                NavidromeMediaServerAdapter(
                    baseUrl = ND_BASE_URL,
                    credentials = ServerCredentials.UsernamePassword("admin", password),
                    httpClient = createNavidromeHttpClient(engine = truncatedEngine),
                )
            val truncatedRoster = truncatedAdapter.fetchUserRoster().shouldBeRight()
            truncatedRoster.complete shouldBe false
            truncatedRoster.users shouldHaveSize 200
        }

        test("NavidromeAuthSession rejects negative X-Total-Count and falls back cleanly on library counts") {
            val password = TestCredentials.password(seed = "nd-neg-total-pw")
            val jwt = TestCredentials.jwt(subject = "admin", seed = "nd-neg-total-jwt")
            val negativeTotalEngine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/auth/login" ->
                            respond(
                                """{"id":"u1","username":"admin","isAdmin":true,"token":"$jwt"}""",
                                HttpStatusCode.OK,
                                ndJsonHeaders(),
                            )

                        "/api/album" -> respond("[]", HttpStatusCode.OK, ndJsonHeaders(totalCount = -5))

                        "/rest/getAlbumList2" ->
                            respond(
                                """{"subsonic-response":{"status":"ok","version":"1.16.1","albumList2":{"album":[""" +
                                    """{"id":"al-1","name":"Kid A"},{"id":"al-2","name":"Amnesiac"}]}}}""",
                                HttpStatusCode.OK,
                                ndJsonHeaders(),
                            )

                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }
            val negativeSession =
                NavidromeAuthSession(
                    baseUrl = ND_BASE_URL,
                    credentials = ServerCredentials.UsernamePassword("admin", password),
                    httpClient = createNavidromeHttpClient(engine = negativeTotalEngine),
                )
            negativeSession.getNativeJson("/api/album").shouldBeRight().totalCount.shouldBeNull()

            val negativeAdapter =
                NavidromeMediaServerAdapter(
                    baseUrl = ND_BASE_URL,
                    credentials = ServerCredentials.UsernamePassword("admin", password),
                    httpClient = createNavidromeHttpClient(engine = negativeTotalEngine),
                )
            negativeAdapter.fetchLibraryCount("1", LibraryItemType.ALBUM).shouldBeRight() shouldBe 2
        }

        test("NavidromeAuthSession maps HTTP 403 to Forbidden and 401 to UpstreamAuthError, and adapter only falls back on Forbidden") {
            val password = TestCredentials.password(seed = "nd-403-pw")
            val jwt = TestCredentials.jwt(subject = "bob", seed = "nd-403-jwt")
            var subsonicUsersCalls = 0
            val engine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/auth/login" ->
                            respond(
                                """{"id":"u2","username":"bob","isAdmin":false,"token":"$jwt"}""",
                                HttpStatusCode.OK,
                                ndJsonHeaders(),
                            )

                        "/api/forbidden" -> respond("", HttpStatusCode.Forbidden)
                        "/api/user" -> respond("", HttpStatusCode.Unauthorized)
                        "/rest/getUsers" -> {
                            subsonicUsersCalls++
                            respond(
                                """{"subsonic-response":{"status":"ok","version":"1.16.1","users":{"user":[]}}}""",
                                HttpStatusCode.OK,
                                ndJsonHeaders(),
                            )
                        }

                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }
            val session =
                NavidromeAuthSession(
                    baseUrl = ND_BASE_URL,
                    credentials = ServerCredentials.UsernamePassword("bob", password),
                    httpClient = createNavidromeHttpClient(engine = engine),
                )
            session.getNativeJson("/api/forbidden").shouldBeLeft().shouldBeInstanceOf<MiruError.Forbidden>()
            session.getNativeJson("/api/user").shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamAuthError>()

            val adapter =
                NavidromeMediaServerAdapter(
                    baseUrl = ND_BASE_URL,
                    credentials = ServerCredentials.UsernamePassword("bob", password),
                    httpClient = createNavidromeHttpClient(engine = engine),
                )
            adapter.fetchUserRoster().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamAuthError>()
            adapter.fetchUserLibraryAccess().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamAuthError>()
            subsonicUsersCalls shouldBe 0
        }

        test("NavidromeMediaServerAdapter capabilities.supportsPlaybackProgress reflects probed playbackReport extension") {
            val password = TestCredentials.password(seed = "nd-caps-pw")
            val jwt = TestCredentials.jwt(subject = "alice", seed = "nd-caps-jwt")

            fun adapterWithExtensions(extensionsJson: String): NavidromeMediaServerAdapter {
                val engine =
                    MockEngine { req ->
                        when (req.url.encodedPath) {
                            "/auth/login" ->
                                respond(
                                    """{"id":"u1","username":"alice","isAdmin":true,"token":"$jwt"}""",
                                    HttpStatusCode.OK,
                                    ndJsonHeaders(),
                                )

                            NavidromeMediaServerAdapter.KEEPALIVE_PATH ->
                                respond("""{"response":"ok","id":"keepalive"}""", HttpStatusCode.OK, ndJsonHeaders())

                            "/rest/ping" ->
                                respond(
                                    """{"subsonic-response":{"status":"ok","version":"1.16.1",""" +
                                        """"type":"navidrome","serverVersion":"0.55.2","openSubsonic":true}}""",
                                    HttpStatusCode.OK,
                                    ndJsonHeaders(),
                                )

                            "/rest/getOpenSubsonicExtensions" ->
                                respond(
                                    """{"subsonic-response":{"status":"ok","version":"1.16.1",""" +
                                        """"openSubsonicExtensions":$extensionsJson}}""",
                                    HttpStatusCode.OK,
                                    ndJsonHeaders(),
                                )

                            else -> respond("", HttpStatusCode.NotFound)
                        }
                    }
                return NavidromeMediaServerAdapter(
                    baseUrl = ND_BASE_URL,
                    credentials = ServerCredentials.UsernamePassword("alice", password),
                    httpClient = createNavidromeHttpClient(engine = engine),
                )
            }

            val withProgress = adapterWithExtensions("""[{"name":"playbackReport","versions":[1]}]""")
            withProgress.capabilities.supportsPlaybackProgress shouldBe false
            withProgress.capabilities.supportsRealtime shouldBe true
            withProgress.checkHealth().shouldBeRight()
            withProgress.capabilities.supportsPlaybackProgress shouldBe true

            val withoutProgress = adapterWithExtensions("""[{"name":"apiKeyAuthentication","versions":[1]}]""")
            withoutProgress.checkHealth().shouldBeRight()
            withoutProgress.capabilities.supportsPlaybackProgress shouldBe false
        }
    })
