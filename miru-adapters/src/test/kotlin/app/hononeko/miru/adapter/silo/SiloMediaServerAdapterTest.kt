package app.hononeko.miru.adapter.silo

import app.hononeko.miru.adapter.ArtworkFetchOptions
import app.hononeko.miru.adapter.LibraryItemType
import app.hononeko.miru.adapter.LibrarySectionType
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.PlaybackState
import app.hononeko.miru.adapter.StreamDecision
import app.hononeko.miru.adapter.StreamLocation
import app.hononeko.miru.domain.TranscodeCause
import app.hononeko.miru.domain.TranscodeCauseClassifier
import app.hononeko.miru.domain.TranscodeCauseInput
import app.hononeko.miru.domain.error.MiruError
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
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
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

private const val SILO_BASE_URL = "http://silo.test.local:8080"
private const val SILO_API_KEY = "sa_test_secret_key_999"

private fun jsonHeaders() = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())

private fun MockRequestHandleScope.respondJson(
    body: String,
    status: HttpStatusCode = HttpStatusCode.OK,
): HttpResponseData = respond(content = body, status = status, headers = jsonHeaders())

class SiloMediaServerAdapterTest :
    FunSpec({
        fun buildAdapter(
            handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
        ): Pair<SiloMediaServerAdapter, MutableList<HttpRequestData>> {
            val recorded = mutableListOf<HttpRequestData>()
            val engine =
                MockEngine { req ->
                    recorded += req
                    handler(req)
                }
            val adapter =
                SiloMediaServerAdapter(
                    config = SiloConfig(baseUrl = SILO_BASE_URL, apiKey = SILO_API_KEY),
                    httpClient = createSiloHttpClient(engine = engine),
                )
            return adapter to recorded
        }

        test("SiloConfig redacts apiKey in toString") {
            val config = SiloConfig(baseUrl = SILO_BASE_URL, apiKey = SILO_API_KEY)
            config.isConfigured shouldBe true
            config.toString() shouldNotContain SILO_API_KEY
            config.toString() shouldContain "apiKey=***"
            SiloConfig().isConfigured shouldBe false
        }

        test("checkHealth verifies admin status, identity, version, branding, and sends Bearer auth") {
            val (adapter, recorded) =
                buildAdapter { req ->
                    when (req.url.encodedPath) {
                        "/api/v2/admin/server/status" -> respondJson("""{"started_at":"2026-12-01T00:00:00.000Z"}""")
                        "/api/v2/system/identity" -> respondJson("""{"server_id":"silo-uuid-1234"}""")
                        "/api/v2/system/info" -> respondJson("""{"server_version":"1.0.0","api_major":2}""")
                        "/api/v2/theme/branding" -> respondJson("""{"server_name":"Home Silo"}""")
                        else -> respond("", status = HttpStatusCode.NotFound)
                    }
                }

            adapter.serverType shouldBe "silo"
            val identity = adapter.checkHealth().shouldBeRight()
            identity.machineIdentifier shouldBe "silo-uuid-1234"
            identity.friendlyName shouldBe "Home Silo"
            identity.version shouldBe "1.0.0"
            identity.platform.shouldBeNull()

            recorded shouldHaveSize 4
            recorded.forEach { req ->
                req.headers[HttpHeaders.Authorization] shouldBe "Bearer $SILO_API_KEY"
                req.url.toString() shouldNotContain SILO_API_KEY
            }
        }

        test("checkHealth falls back to default Silo friendlyName when branding fails") {
            val (adapter, _) =
                buildAdapter { req ->
                    when (req.url.encodedPath) {
                        "/api/v2/admin/server/status" -> respondJson("""{"started_at":"2026-12-01T00:00:00.000Z"}""")
                        "/api/v2/system/identity" -> respondJson("""{"server_id":"silo-uuid-9999"}""")
                        "/api/v2/system/info" -> respondJson("""{"server_version":"1.2.3","api_major":2}""")
                        "/api/v2/theme/branding" -> respond("", status = HttpStatusCode.ServiceUnavailable)
                        else -> respond("", status = HttpStatusCode.NotFound)
                    }
                }

            val identity = adapter.checkHealth().shouldBeRight()
            identity.friendlyName shouldBe "Silo"
            identity.machineIdentifier shouldBe "silo-uuid-9999"
            identity.version shouldBe "1.2.3"
        }

        test("fetchActiveSessions paginates cursors and maps direct play, remux, HW transcode, track, and live TV") {
            val (adapter, recorded) =
                buildAdapter { req ->
                    req.url.encodedPath shouldBe "/api/v2/admin/sessions"
                    when (req.url.parameters["cursor"]) {
                        null ->
                            respondJson(
                                """
                                {
                                  "items": [
                                    {
                                      "session_id": "sess-movie",
                                      "user_id": "1",
                                      "username": "alice",
                                      "profile_id": "prof-1",
                                      "profile_name": "Alice",
                                      "media_file_id": "file-1",
                                      "media_item_id": "movie-tmdb-438631",
                                      "media_title": "Dune",
                                      "media_type": "movie",
                                      "poster_url": "/api/v2/artwork/dune.webp",
                                      "play_method": "direct",
                                      "effective_play_method": "direct",
                                      "video_decision": "direct",
                                      "audio_decision": "direct",
                                      "source_video_codec": "hevc",
                                      "source_audio_codec": "truehd",
                                      "source_audio_channels": 8,
                                      "source_container": "mkv",
                                      "source_video_resolution": "2160p",
                                      "stream_bitrate_kbps": 55000,
                                      "file_duration": 9300,
                                      "position_seconds": 120.5,
                                      "is_paused": false,
                                      "stream_location": "lan",
                                      "client_label": "Silo Apple TV",
                                      "device_id": "atv-1",
                                      "device_platform": "tvOS",
                                      "client_ip": "192.168.1.40"
                                    },
                                    {
                                      "session_id": "sess-ep",
                                      "user_id": "2",
                                      "username": "bob",
                                      "profile_id": "prof-2",
                                      "profile_name": "Bob",
                                      "media_file_id": "file-2",
                                      "media_item_id": "ep-tvdb-1001",
                                      "media_title": "Good News About Hell",
                                      "media_type": "episode",
                                      "series_title": "Severance",
                                      "season_number": 1,
                                      "episode_number": 1,
                                      "play_method": "transcode",
                                      "effective_play_method": "transcode",
                                      "video_decision": "transcode",
                                      "audio_decision": "transcode",
                                      "transcode_audio": true,
                                      "transcode_hw_accel": "nvenc",
                                      "tone_map_mode": "bt2390",
                                      "adaptation_reasons": ["video_codec_unsupported", "dynamic_range_unsupported", "resolution_limit"],
                                      "source_video_codec": "hevc",
                                      "target_video_codec": "h264",
                                      "source_audio_codec": "eac3",
                                      "target_audio_codec": "aac",
                                      "source_audio_channels": 6,
                                      "target_audio_channels": 2,
                                      "source_container": "mkv",
                                      "output_container": "hls",
                                      "source_video_height": 2160,
                                      "target_resolution": "1080p",
                                      "target_bitrate_kbps": 8000,
                                      "subtitle": {
                                        "track_id": "file:2:sub:1",
                                        "language": "en",
                                        "codec": "pgssub",
                                        "format": null,
                                        "source": "embedded",
                                        "delivery": "burn_in",
                                        "forced": false,
                                        "hearing_impaired": false
                                      },
                                      "file_duration": 3400,
                                      "position_seconds": 600,
                                      "is_paused": true,
                                      "stream_location": "wan",
                                      "client_name": "Silo Web",
                                      "device_id": "web-2",
                                      "device_platform": "Chrome"
                                    }
                                  ],
                                  "page": {"has_more": true, "next_cursor": "cur-2"}
                                }
                                """.trimIndent(),
                            )

                        "cur-2" ->
                            respondJson(
                                """
                                {
                                  "items": [
                                    {
                                      "session_id": "sess-remux",
                                      "user_id": "1",
                                      "username": "alice",
                                      "profile_id": "prof-1",
                                      "media_file_id": "file-3",
                                      "media_title": "Remux Clip",
                                      "media_type": "clip",
                                      "effective_play_method": "remux",
                                      "play_method": "remux",
                                      "stream_location": "lan",
                                      "position_seconds": 15,
                                      "is_paused": false
                                    },
                                    {
                                      "session_id": "sess-audio",
                                      "user_id": "1",
                                      "username": "alice",
                                      "profile_id": "prof-1",
                                      "media_file_id": "file-4",
                                      "media_title": "Chapter 1",
                                      "media_type": "audiobook",
                                      "play_method": "direct",
                                      "stream_location": "wan",
                                      "position_seconds": 45,
                                      "is_paused": false
                                    }
                                  ],
                                  "page": {"has_more": false}
                                }
                                """.trimIndent(),
                            )

                        else -> respondJson("""{"items":[]}""")
                    }
                }

            val sessions = adapter.fetchActiveSessions().shouldBeRight()
            recorded shouldHaveSize 2
            sessions shouldHaveSize 4

            val movie = sessions.first { it.sessionId == "sess-movie" }
            movie.state shouldBe PlaybackState.PLAYING
            movie.viewOffsetMs shouldBe 120_500L
            movie.media.mediaType shouldBe MediaType.MOVIE
            movie.media.ratingKey shouldBe "movie-tmdb-438631"
            movie.media.durationMs shouldBe 9_300_000L
            movie.media.thumbPath shouldBe "/api/v2/artwork/dune.webp"
            movie.user.externalId shouldBe "prof-1"
            movie.user.username shouldBe "Alice"
            movie.player.location shouldBe StreamLocation.LAN
            movie.player.isLocal shouldBe true
            movie.technical.decision shouldBe StreamDecision.DIRECT_PLAY
            movie.technical.videoResolution shouldBe "4k"
            movie.technical.isHwTranscode shouldBe false

            val ep = sessions.first { it.sessionId == "sess-ep" }
            ep.state shouldBe PlaybackState.PAUSED
            ep.media.mediaType shouldBe MediaType.EPISODE
            ep.media.grandparentTitle shouldBe "Severance"
            ep.media.parentTitle shouldBe "Season 1"
            ep.media.parentIndex shouldBe 1
            ep.media.index shouldBe 1
            ep.player.location shouldBe StreamLocation.WAN
            ep.player.isLocal shouldBe false
            ep.technical.decision shouldBe StreamDecision.TRANSCODE
            ep.technical.isHwTranscode shouldBe true
            ep.technical.hdrToneMapped shouldBe true
            ep.technical.videoResolution shouldBe "4k"
            ep.technical.transcodeVideoResolution shouldBe "1080"
            ep.technical.subtitleDecision shouldBe "burn"
            ep.technical.subtitleCodec shouldBe "pgs"
            ep.technical.serverTranscodeReasons shouldContainExactly
                listOf("VideoCodecNotSupported", "VideoRangeNotSupported", "VideoResolutionNotSupported")

            val causes =
                TranscodeCauseClassifier.classify(
                    TranscodeCauseInput(
                        streamDecision = ep.technical.decision.name.lowercase(),
                        videoDecision = ep.technical.videoDecision?.name?.lowercase(),
                        audioDecision = ep.technical.audioDecision?.name?.lowercase(),
                        subtitleDecision = ep.technical.subtitleDecision,
                        subtitleCodec = ep.technical.subtitleCodec,
                        videoCodec = ep.technical.videoCodec,
                        transcodeVideoCodec = ep.technical.transcodeVideoCodec,
                        videoResolution = ep.technical.videoResolution,
                        transcodeVideoResolution = ep.technical.transcodeVideoResolution,
                        audioCodec = ep.technical.audioCodec,
                        transcodeAudioCodec = ep.technical.transcodeAudioCodec,
                        audioChannels = ep.technical.audioChannels,
                        transcodeAudioChannels = ep.technical.transcodeAudioChannels,
                        hdrToneMapped = ep.technical.hdrToneMapped,
                        serverTranscodeReasons = ep.technical.serverTranscodeReasons,
                        hwTranscode = ep.technical.isHwTranscode,
                    ),
                )
            causes.causes shouldContain TranscodeCause.SUBTITLE_BURN_IN
            causes.causes shouldContain TranscodeCause.HDR_TONE_MAPPING
            causes.causes shouldContain TranscodeCause.RESOLUTION_OR_BITRATE

            val remux = sessions.first { it.sessionId == "sess-remux" }
            remux.media.mediaType shouldBe MediaType.CLIP
            remux.media.ratingKey shouldBe "file-3"
            remux.technical.decision shouldBe StreamDecision.DIRECT_STREAM

            val audio = sessions.first { it.sessionId == "sess-audio" }
            audio.media.mediaType shouldBe MediaType.TRACK
        }

        test("fetchActiveSessions returns empty list when no active sessions exist") {
            val (adapter, _) = buildAdapter { respondJson("""{"items":[]}""") }
            adapter.fetchActiveSessions().shouldBeRight().shouldBeEmpty()
        }

        test("fetchUsers, fetchUserRoster, and fetchUserLibraryAccess expand household profiles and handle fallbacks") {
            val (adapter, _) =
                buildAdapter { req ->
                    when (req.url.encodedPath) {
                        "/api/v2/admin/users" ->
                            respondJson(
                                """
                                {
                                  "items": [
                                    {
                                      "id": "1",
                                      "username": "alice",
                                      "email": "alice@example.com",
                                      "role": "admin",
                                      "enabled": true,
                                      "library_ids": null
                                    },
                                    {
                                      "id": "2",
                                      "username": "bob",
                                      "email": "bob@example.com",
                                      "role": "user",
                                      "enabled": true,
                                      "library_ids": ["lib-movies"]
                                    },
                                    {
                                      "id": "3",
                                      "username": "disabled_user",
                                      "role": "user",
                                      "enabled": false
                                    }
                                  ],
                                  "page": {"has_more": false}
                                }
                                """.trimIndent(),
                            )

                        "/api/v2/admin/users/1/profiles" -> {
                            // Silo's listAdminUserProfiles endpoint rejects unknown query params like `limit` with 422.
                            if (req.url.parameters["limit"] != null) {
                                respond("""{"code":"validation_failed"}""", status = HttpStatusCode.UnprocessableEntity)
                            } else {
                                respondJson(
                                    """
                                    {
                                      "items": [
                                        {"id": "p-1", "name": "Alice", "is_primary": true, "avatar_url": "/api/v2/profile-avatars/farm-cow.5d41402abc4b2a76b9719d911017c592.png?exp=1767225600&sig=abc"},
                                        {"id": "p-2", "name": "Kids", "is_primary": false, "avatar_url": "https://evil.example/a.png"}
                                      ]
                                    }
                                    """.trimIndent(),
                                )
                            }
                        }

                        "/api/v2/admin/users/2/profiles" -> {
                            req.url.parameters.isEmpty() shouldBe true
                            respond("", status = HttpStatusCode.NotFound)
                        }
                        else -> respond("", status = HttpStatusCode.NotFound)
                    }
                }

            val roster = adapter.fetchUserRoster().shouldBeRight()
            roster.complete shouldBe true
            roster.users shouldHaveSize 3

            val alice = roster.users.first { it.externalId == "p-1" }
            alice.username shouldBe "alice"
            alice.displayName shouldBe "Alice"
            alice.email shouldBe "alice@example.com"
            alice.thumbUrl shouldBe "/api/v2/profile-avatars/farm-cow.5d41402abc4b2a76b9719d911017c592.png?exp=1767225600&sig=abc"
            alice.isAdmin shouldBe true

            val kids = roster.users.first { it.externalId == "p-2" }
            kids.username shouldBe "alice:Kids"
            kids.displayName shouldBe "Kids"
            kids.email.shouldBeNull()
            kids.thumbUrl.shouldBeNull()
            kids.isAdmin shouldBe false

            val bob = roster.users.first { it.externalId == "2" }
            bob.username shouldBe "bob"
            bob.email shouldBe "bob@example.com"
            bob.isAdmin shouldBe false

            val access = adapter.fetchUserLibraryAccess().shouldBeRight()
            access.first { it.externalUserId == "p-1" }.allLibraries shouldBe true
            access.first { it.externalUserId == "p-2" }.allLibraries shouldBe true
            val bobAccess = access.first { it.externalUserId == "2" }
            bobAccess.allLibraries shouldBe false
            bobAccess.sectionKeys shouldBe setOf("lib-movies")
        }

        test("fetchLibrarySections lists enabled libraries and falls back to insights on 403 for scoped monitoring keys") {
            val (primaryAdapter, _) =
                buildAdapter { req ->
                    req.url.encodedPath shouldBe "/api/v2/libraries"
                    respondJson(
                        """
                        {
                          "items": [
                            {"id": "1", "name": "Movies", "type": "movies", "enabled": true},
                            {"id": "2", "name": "TV Shows", "type": "series", "enabled": true},
                            {"id": "3", "name": "Audiobooks", "type": "audiobooks", "enabled": true},
                            {"id": "4", "name": "Disabled Lib", "type": "movies", "enabled": false}
                          ]
                        }
                        """.trimIndent(),
                    )
                }

            val sections = primaryAdapter.fetchLibrarySections().shouldBeRight()
            sections shouldHaveSize 3
            sections.map { it.type } shouldContainExactly
                listOf(LibrarySectionType.MOVIE, LibrarySectionType.SHOW, LibrarySectionType.ARTIST)

            val (scopedAdapter, _) =
                buildAdapter { req ->
                    when (req.url.encodedPath) {
                        "/api/v2/libraries" -> respond("", status = HttpStatusCode.Forbidden)
                        "/api/v2/admin/insights/library" ->
                            respondJson(
                                """
                                {
                                  "libraries": [
                                    {"library_id": "10", "name": "4K Movies", "titles": 42},
                                    {"library_id": "11", "name": "Anime Series", "titles": 18}
                                  ]
                                }
                                """.trimIndent(),
                            )
                        else -> respond("", status = HttpStatusCode.NotFound)
                    }
                }

            val fallbackSections = scopedAdapter.fetchLibrarySections().shouldBeRight()
            fallbackSections shouldHaveSize 2
            fallbackSections[0].sectionKey shouldBe "10"
            fallbackSections[0].type shouldBe LibrarySectionType.MOVIE
            fallbackSections[0].count shouldBe 42
            fallbackSections[1].sectionKey shouldBe "11"
            fallbackSections[1].type shouldBe LibrarySectionType.SHOW
            fallbackSections[1].count shouldBe 18
        }

        test("fetchLibraryCount and fetchLibraryItems paginate cursors, enrich metadata, and validate inputs") {
            val (adapter, recorded) =
                buildAdapter { req ->
                    req.url.encodedPath shouldBe "/api/v2/admin/catalog/items"
                    val typeParam = req.url.parameters["type"]
                    val cursor = req.url.parameters["cursor"]
                    when {
                        typeParam == "episode" && cursor == null ->
                            respondJson(
                                """
                                {
                                  "items": [
                                    {"content_id": "ep-1", "type": "episode", "title": "Pilot", "series_id": "show-1", "series_title": "Severance", "season_number": 1, "episode_number": 1, "versions": [{"file_id": "f1", "library_id": "2", "file_size": 500000000, "resolution": "2160p", "codec_video": "hevc", "codec_audio": "eac3"}]},
                                    {"content_id": "ep-2", "type": "episode", "title": "Half Loop", "series_id": "show-1", "series_title": "Severance", "season_number": 1, "episode_number": 2}
                                  ],
                                  "page": {"has_more": true, "next_cursor": "ep-page-2"}
                                }
                                """.trimIndent(),
                            )

                        typeParam == "episode" && cursor == "ep-page-2" ->
                            respondJson(
                                """
                                {
                                  "items": [
                                    {"content_id": "ep-3", "type": "episode", "title": "Hello Ms. Cobel", "series_id": "show-1", "series_title": "Severance", "season_number": 2, "episode_number": 1}
                                  ],
                                  "page": {"has_more": false}
                                }
                                """.trimIndent(),
                            )

                        typeParam == "movie" ->
                            respondJson(
                                """
                                {
                                  "items": [
                                    {
                                      "content_id": "movie-tmdb-438631",
                                      "type": "movie",
                                      "title": "Dune",
                                      "year": 2021,
                                      "added_at": "2026-01-15T12:00:00.000Z",
                                      "genres": ["Sci-Fi", "Adventure"],
                                      "studios": ["Legendary Pictures"],
                                      "cast": [{"name": "Timothee Chalamet", "order": 0}],
                                      "crew": [{"name": "Denis Villeneuve", "job": "Director"}],
                                      "tmdb_id": "438631",
                                      "imdb_id": "tt1160419",
                                      "poster_url": "/api/v2/artwork/dune.webp",
                                      "versions": [{"file_id": "f-dune", "library_id": "1", "resolution": "2160p", "codec_video": "hevc", "codec_audio": "truehd", "file_size": 45000000000}]
                                    }
                                  ],
                                  "page": {"has_more": false}
                                }
                                """.trimIndent(),
                            )

                        else -> respondJson("""{"items":[]}""")
                    }
                }

            adapter.fetchLibraryCount("2", LibraryItemType.EPISODE).shouldBeRight() shouldBe 3
            adapter.fetchLibraryCount("2", LibraryItemType.SEASON).shouldBeRight() shouldBe 2
            adapter.fetchLibraryCount("2", LibraryItemType.TRACK).shouldBeRight() shouldBe 0

            val page1 = adapter.fetchLibraryItems("2", start = 0, size = 2, itemType = LibraryItemType.EPISODE).shouldBeRight()
            page1.offset shouldBe 0
            page1.items shouldHaveSize 2
            page1.totalSize shouldBe 3
            page1.items.first().fileSizeBytes shouldBe 500_000_000L
            page1.items.first().videoResolution shouldBe "4k"
            page1.items.first().parentIndex shouldBe 1
            page1.items.first().index shouldBe 1
            page1.items[1].parentIndex shouldBe 1
            page1.items[1].index shouldBe 2

            val page2 = adapter.fetchLibraryItems("2", start = 2, size = 2, itemType = LibraryItemType.EPISODE).shouldBeRight()
            page2.offset shouldBe 2
            page2.items shouldHaveSize 1
            page2.totalSize shouldBe 3
            page2.items.single().parentIndex shouldBe 2
            page2.items.single().index shouldBe 1

            // Random offset slice without cursor checkpoint
            val randomSlice = adapter.fetchLibraryItems("2", start = 1, size = 1, itemType = LibraryItemType.EPISODE).shouldBeRight()
            randomSlice.offset shouldBe 1
            randomSlice.items.single().ratingKey shouldBe "ep-2"

            val moviePage = adapter.fetchLibraryItems("1", start = 0, size = 10, itemType = LibraryItemType.MOVIE).shouldBeRight()
            val movie = moviePage.items.single()
            movie.directors shouldContainExactly listOf("Denis Villeneuve")
            movie.cast shouldContainExactly listOf("Timothee Chalamet")
            movie.studio shouldBe "Legendary Pictures"
            movie.providerGuid shouldBe "tmdb://438631"
            movie.externalGuids shouldContain "imdb://tt1160419"

            val countBeforeValidation = recorded.size
            adapter.fetchLibraryCount("", null).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            adapter.fetchLibraryCount("../escape", null).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            adapter.fetchLibraryItems("1", start = -1, size = 10).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            adapter.fetchLibraryItems("1", start = 0, size = 0).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            recorded.size shouldBe countBeforeValidation
        }

        test("fetchMediaDetails and fetchMediaSectionKey resolve movies, episodes with parent series, and 404s") {
            val (adapter, _) =
                buildAdapter { req ->
                    when (req.url.parameters["content_ids"]) {
                        "movie-tmdb-438631" ->
                            respondJson(
                                """
                                {
                                  "items": [
                                    {
                                      "content_id": "movie-tmdb-438631",
                                      "type": "movie",
                                      "title": "Dune",
                                      "year": 2021,
                                      "release_date": "2021-10-22",
                                      "content_rating": "PG-13",
                                      "genres": ["Sci-Fi"],
                                      "studios": ["Legendary"],
                                      "crew": [{"name": "Denis Villeneuve", "job": "Director"}],
                                      "library_ids": ["lib-1"],
                                      "poster_url": "/api/v2/artwork/dune.webp",
                                      "versions": [{"file_id": "f1", "library_id": "lib-1", "resolution": "2160p", "codec_video": "hevc", "dynamic_range": "dolby_vision", "codec_audio": "truehd", "audio_channels": 8, "container": "mkv", "bitrate_kbps": 65000, "file_size": 50000000000}]
                                    }
                                  ]
                                }
                                """.trimIndent(),
                            )

                        "ep-1" ->
                            respondJson(
                                """
                                {
                                  "items": [
                                    {
                                      "content_id": "ep-1",
                                      "type": "episode",
                                      "title": "Good News About Hell",
                                      "air_date": "2022-02-18",
                                      "library_ids": ["lib-2"],
                                      "series_id": "series-1",
                                      "series_title": "Severance",
                                      "season_number": 1,
                                      "episode_number": 1
                                    }
                                  ]
                                }
                                """.trimIndent(),
                            )

                        "series-1" ->
                            respondJson(
                                """
                                {
                                  "items": [
                                    {
                                      "content_id": "series-1",
                                      "type": "series",
                                      "title": "Severance",
                                      "year": 2022,
                                      "content_rating": "TV-MA",
                                      "genres": ["Drama", "Sci-Fi"],
                                      "networks": ["Apple TV+"],
                                      "library_ids": ["lib-2"],
                                      "poster_url": "/api/v2/artwork/severance.webp"
                                    }
                                  ]
                                }
                                """.trimIndent(),
                            )

                        else -> respondJson("""{"items":[]}""")
                    }
                }

            val movie = adapter.fetchMediaDetails("movie-tmdb-438631").shouldBeRight()
            movie.mediaType shouldBe MediaType.MOVIE
            movie.title shouldBe "Dune"
            movie.librarySectionId shouldBe "lib-1"
            movie.directors shouldContain "Denis Villeneuve"
            val tech = movie.technical.shouldNotBeNull()
            tech.videoResolution shouldBe "4k"
            tech.videoCodec shouldBe "hevc"
            tech.isHdr shouldBe true
            tech.audioChannels shouldBe 8

            val episode = adapter.fetchMediaDetails("ep-1").shouldBeRight()
            episode.mediaType shouldBe MediaType.EPISODE
            episode.series.shouldNotBeNull().title shouldBe "Severance"
            episode.series?.studio shouldBe "Apple TV+"
            episode.parentRatingKey.shouldBeNull()
            val episodeSeason = episode.season.shouldNotBeNull()
            episodeSeason.seasonIndex shouldBe 1
            episodeSeason.currentEpisodeIndex shouldBe 1
            episodeSeason.ratingKey shouldBe ""
            episodeSeason.hasThumb shouldBe false
            episode.thumbPath shouldBe "/api/v2/artwork/severance.webp"

            adapter.fetchMediaSectionKey("ep-1").shouldBeRight() shouldBe "lib-2"
            adapter.fetchMediaDetails("missing-id").shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
            adapter.fetchMediaDetails("../escape").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
        }

        test("fetchArtwork resolves synthetic paths, refreshes expired signed poster links, follows safe 302, and validates SSRF") {
            var signedExpiredHits = 0
            val (adapter, recorded) =
                buildAdapter { req ->
                    when (req.url.encodedPath) {
                        "/api/v2/admin/catalog/items" ->
                            respondJson(
                                """{"items":[{"content_id":"movie-1","type":"movie","title":"Dune",""" +
                                    """"poster_url":"/api/v2/artwork/fresh-poster.webp"}]}""",
                            )

                        "/api/v2/item-posters/movie-1" -> {
                            signedExpiredHits++
                            respond("", status = HttpStatusCode.NotFound)
                        }

                        "/api/v2/artwork/fresh-poster.webp" ->
                            respond(
                                content = byteArrayOf(1, 2, 3, 4),
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, "image/webp"),
                            )

                        "/api/v2/artwork/redirect-me" ->
                            respond(
                                content = "",
                                status = HttpStatusCode.Found,
                                headers = headersOf(HttpHeaders.Location, "/api/v2/artwork/fresh-poster.webp"),
                            )

                        "/api/v2/artwork/bad-redirect" ->
                            respond(
                                content = "",
                                status = HttpStatusCode.Found,
                                headers = headersOf(HttpHeaders.Location, "https://evil.example/steal.png"),
                            )

                        else -> respond("", status = HttpStatusCode.NotFound)
                    }
                }

            val thumbPath = adapter.mediaArtworkPath("movie-1", isBackdrop = false)
            val artPath = adapter.mediaArtworkPath("movie-1", isBackdrop = true)
            thumbPath shouldBe "/api/v2/item-posters/movie-1"
            artPath shouldBe "/api/v2/item-posters/movie-1?kind=backdrop"

            val resolved =
                adapter
                    .fetchArtwork(thumbPath, width = 320, height = 480, options = ArtworkFetchOptions(preferWebp = true))
                    .shouldBeRight()
            resolved.bytes shouldBe byteArrayOf(1, 2, 3, 4)
            resolved.contentType shouldBe "image/webp"

            // Expired signed link refreshes automatically once
            val refreshed = adapter.fetchArtwork("/api/v2/item-posters/movie-1?exp=1&sig=old").shouldBeRight()
            signedExpiredHits shouldBe 1
            refreshed.bytes shouldBe byteArrayOf(1, 2, 3, 4)

            // Safe same-server 302 redirect succeeds
            adapter.fetchArtwork("/api/v2/artwork/redirect-me").shouldBeRight().bytes shouldBe byteArrayOf(1, 2, 3, 4)

            // Cross-origin 302 redirect is rejected fail-closed
            adapter.fetchArtwork("/api/v2/artwork/bad-redirect").shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()

            val callsBeforeBad = recorded.size
            listOf(
                "",
                "   ",
                "http://evil.example/img.png",
                "//evil.example/img.png",
                "/api/v2/../etc/passwd",
                "/api/v2/%2e%2e/secret",
                "/api/v2\\evil",
                "/api/v2/a\nb",
            ).forEach { bad ->
                adapter.fetchArtwork(bad).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            }
            adapter.fetchArtwork(thumbPath, width = 0).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            adapter.fetchArtwork(thumbPath, height = -5).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            recorded.size shouldBe callsBeforeBad
        }

        test("terminateSession sends POST /api/v2/admin/sessions/{id}/terminate and validates inputs") {
            val (adapter, recorded) =
                buildAdapter { req ->
                    req.method shouldBe HttpMethod.Post
                    req.url.encodedPath shouldBe "/api/v2/admin/sessions/sess-42/terminate"
                    respond("", status = HttpStatusCode.NoContent)
                }

            val callsBeforeBad = recorded.size
            adapter.terminateSession("  ", "reason").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            adapter.terminateSession("x".repeat(257), "reason").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            adapter.terminateSession("bad\nid", "reason").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            adapter.terminateSession("bad/id", "reason").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            adapter.terminateSession("sess-42", "bad\rreason").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            adapter.terminateSession("sess-42", "r".repeat(501)).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            recorded.size shouldBe callsBeforeBad

            adapter.terminateSession(" sess-42 ", "  Too many streams  ").shouldBeRight()
            recorded shouldHaveSize 1
        }

        test("maps HTTP auth/not-found/5xx, malformed JSON, and IO errors without leaking secrets") {
            val (unauth, _) = buildAdapter { respond("", status = HttpStatusCode.Unauthorized) }
            unauth.checkHealth().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamAuthError>().provider shouldBe "silo"

            val (forbidden, _) = buildAdapter { respond("", status = HttpStatusCode.Forbidden) }
            forbidden.fetchActiveSessions().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamAuthError>().provider shouldBe "silo"

            val (notFound, _) = buildAdapter { respond("", status = HttpStatusCode.NotFound) }
            notFound.terminateSession("sess-missing", "stop").shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()

            val (unavailable, _) = buildAdapter { respond("", status = HttpStatusCode.ServiceUnavailable) }
            unavailable.fetchLibrarySections().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>().provider shouldBe "silo"

            val (malformed, _) = buildAdapter { respondJson("{not-valid-json") }
            malformed.fetchUsers().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()

            val (ioErr, _) = buildAdapter { throw IOException("Connection refused Authorization: Bearer $SILO_API_KEY") }
            val err = ioErr.checkHealth().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            err.provider shouldBe "silo"
            err.message shouldNotContain SILO_API_KEY
        }

        test("retries HTTP 429 honoring Retry-After and fallback backoff, and fails cleanly when exhausted") {
            val sleeps = mutableListOf<Long>()
            var nowMs = 10_000L
            var calls = 0
            val engine =
                MockEngine { _ ->
                    calls++
                    when (calls) {
                        1 ->
                            respond(
                                content = """{"status":429,"detail":"rate limited"}""",
                                status = HttpStatusCode.TooManyRequests,
                                headers =
                                    headersOf(
                                        HttpHeaders.ContentType to listOf("application/problem+json"),
                                        HttpHeaders.RetryAfter to listOf("2"),
                                    ),
                            )

                        2 ->
                            respond(
                                content = """{"status":429,"detail":"rate limited"}""",
                                status = HttpStatusCode.TooManyRequests,
                                headers = jsonHeaders(),
                            )

                        else -> respondJson("""{"items":[],"page":{"has_more":false}}""")
                    }
                }
            val adapter =
                SiloMediaServerAdapter(
                    config = SiloConfig(baseUrl = SILO_BASE_URL, apiKey = SILO_API_KEY),
                    httpClient = createSiloHttpClient(engine = engine),
                    clockMs = { nowMs },
                    sleepMs = { ms ->
                        sleeps += ms
                        nowMs += ms
                    },
                )

            adapter.fetchActiveSessions().shouldBeRight().shouldBeEmpty()
            calls shouldBe 3
            sleeps shouldContainExactly listOf(2_000L, 1_000L)

            // Exhausted 429 retries return UpstreamUnavailable
            val exhaustedSleeps = mutableListOf<Long>()
            var exhaustedNowMs = 1_000L
            val always429 =
                SiloMediaServerAdapter(
                    config = SiloConfig(baseUrl = SILO_BASE_URL, apiKey = SILO_API_KEY),
                    httpClient =
                        createSiloHttpClient(
                            engine =
                                MockEngine {
                                    respond(
                                        content = """{"status":429}""",
                                        status = HttpStatusCode.TooManyRequests,
                                        headers = jsonHeaders(),
                                    )
                                },
                        ),
                    clockMs = { exhaustedNowMs },
                    sleepMs = { ms ->
                        exhaustedSleeps += ms
                        exhaustedNowMs += ms
                    },
                )
            val err =
                always429
                    .fetchActiveSessions()
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            err.message shouldContain "HTTP 429"
            exhaustedSleeps shouldContainExactly listOf(500L, 1_000L, 2_000L, 4_000L, 8_000L, 8_000L)

            // Shared cooldown gate waits remaining time when clock has not yet passed cooldown
            val cooldownSleeps = mutableListOf<Long>()
            var cooldownNowMs = 20_000L
            var cooldownCalls = 0
            val cooldownAdapter =
                SiloMediaServerAdapter(
                    config = SiloConfig(baseUrl = SILO_BASE_URL, apiKey = SILO_API_KEY),
                    httpClient =
                        createSiloHttpClient(
                            engine =
                                MockEngine {
                                    cooldownCalls++
                                    if (cooldownCalls == 1) {
                                        respond(
                                            content = """{"status":429}""",
                                            status = HttpStatusCode.TooManyRequests,
                                            headers =
                                                headersOf(
                                                    HttpHeaders.ContentType to listOf("application/json"),
                                                    HttpHeaders.RetryAfter to listOf("2"),
                                                ),
                                        )
                                    } else {
                                        respondJson("""{"items":[],"page":{"has_more":false}}""")
                                    }
                                },
                        ),
                    clockMs = { cooldownNowMs },
                    sleepMs = { ms ->
                        cooldownSleeps += ms
                        // Simulate waking 250ms early on first sleep so awaitRateLimitCooldown() enforces remainder
                        cooldownNowMs += if (cooldownSleeps.size == 1) ms - 250L else ms
                    },
                )
            cooldownAdapter.fetchActiveSessions().shouldBeRight().shouldBeEmpty()
            cooldownSleeps shouldContainExactly listOf(2_000L, 250L)
        }

        test("reuses episode count from SEASON scan for the subsequent EPISODE count without extra HTTP calls") {
            val recorded = mutableListOf<HttpRequestData>()
            var nowMs = 50_000L
            val engine =
                MockEngine { req ->
                    recorded += req
                    respondJson(
                        """{"items":[""" +
                            """{"content_id":"ep-1","type":"episode","title":"E1",""" +
                            """"series_id":"s-1","season_number":1},""" +
                            """{"content_id":"ep-2","type":"episode","title":"E2",""" +
                            """"series_id":"s-1","season_number":1},""" +
                            """{"content_id":"ep-3","type":"episode","title":"E3",""" +
                            """"series_id":"s-1","season_number":2}""" +
                            """],"page":{"has_more":false}}""",
                    )
                }
            val adapter =
                SiloMediaServerAdapter(
                    config = SiloConfig(baseUrl = SILO_BASE_URL, apiKey = SILO_API_KEY),
                    httpClient = createSiloHttpClient(engine = engine),
                    clockMs = { nowMs },
                )

            adapter.fetchLibraryCount("2", LibraryItemType.SEASON).shouldBeRight() shouldBe 2
            recorded shouldHaveSize 1

            // Immediate EPISODE count consumes the cached snapshot with 0 additional HTTP requests
            adapter.fetchLibraryCount("2", LibraryItemType.EPISODE).shouldBeRight() shouldBe 3
            recorded shouldHaveSize 1

            // Next EPISODE count fetches fresh once snapshot is consumed
            nowMs += 1_000L
            adapter.fetchLibraryCount("2", LibraryItemType.EPISODE).shouldBeRight() shouldBe 3
            recorded shouldHaveSize 2

            // Expired SEASON snapshot is ignored after TTL elapses
            adapter.fetchLibraryCount("2", LibraryItemType.SEASON).shouldBeRight() shouldBe 2
            recorded shouldHaveSize 3
            nowMs += 61_000L
            adapter.fetchLibraryCount("2", LibraryItemType.EPISODE).shouldBeRight() shouldBe 3
            recorded shouldHaveSize 4
        }

        test("advances cursor checkpoint by mapped item count when an unmappable DTO is skipped") {
            val cursorsSeen = mutableListOf<String?>()
            val (adapter, _) =
                buildAdapter { req ->
                    val cursor = req.url.parameters["cursor"]
                    cursorsSeen += cursor
                    if (cursor == null) {
                        respondJson(
                            """{"items":[""" +
                                """{"content_id":"","type":"movie","title":"Broken"},""" +
                                """{"content_id":"movie-1","type":"movie","title":"Valid 1"}""" +
                                """],"page":{"has_more":true,"next_cursor":"cur-page-2"}}""",
                        )
                    } else {
                        respondJson(
                            """{"items":[{"content_id":"movie-2","type":"movie","title":"Valid 2"}],""" +
                                """"page":{"has_more":false}}""",
                        )
                    }
                }

            val page1 =
                adapter.fetchLibraryItems("1", start = 0, size = 2, itemType = LibraryItemType.MOVIE).shouldBeRight()
            page1.items shouldHaveSize 1
            page1.totalSize shouldBe 2

            val page2 =
                adapter.fetchLibraryItems("1", start = 1, size = 2, itemType = LibraryItemType.MOVIE).shouldBeRight()
            page2.items shouldHaveSize 1
            page2.items.single().ratingKey shouldBe "movie-2"
            cursorsSeen shouldContainExactly listOf(null, "cur-page-2")
        }

        test("retries artwork 429s, refreshes expired posters on 401/403/410, and follows 301/307 redirects") {
            val sleeps = mutableListOf<Long>()
            var nowMs = 10_000L
            var artwork429Calls = 0
            val engine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/api/v2/artwork/rate-limited.webp" -> {
                            artwork429Calls++
                            if (artwork429Calls == 1) {
                                respond(
                                    content = """{"status":429}""",
                                    status = HttpStatusCode.TooManyRequests,
                                    headers =
                                        headersOf(
                                            HttpHeaders.ContentType to listOf("application/json"),
                                            HttpHeaders.RetryAfter to listOf("2"),
                                        ),
                                )
                            } else {
                                respond(
                                    content = byteArrayOf(9, 8, 7),
                                    status = HttpStatusCode.OK,
                                    headers = headersOf(HttpHeaders.ContentType, "image/webp"),
                                )
                            }
                        }

                        "/api/v2/item-posters/exp-401" -> respond("", status = HttpStatusCode.Unauthorized)
                        "/api/v2/item-posters/exp-403" -> respond("", status = HttpStatusCode.Forbidden)
                        "/api/v2/item-posters/exp-410" -> respond("", status = HttpStatusCode.Gone)
                        "/api/v2/admin/catalog/items" -> {
                            val id = req.url.parameters["content_ids"]
                            respondJson(
                                """{"items":[{"content_id":"$id","type":"movie","title":"T",""" +
                                    """"poster_url":"/api/v2/artwork/refreshed.webp"}]}""",
                            )
                        }

                        "/api/v2/artwork/redir-307" ->
                            respond(
                                content = "",
                                status = HttpStatusCode.TemporaryRedirect,
                                headers = headersOf(HttpHeaders.Location, "/api/v2/artwork/refreshed.webp"),
                            )

                        "/api/v2/artwork/redir-301" ->
                            respond(
                                content = "",
                                status = HttpStatusCode.MovedPermanently,
                                headers = headersOf(HttpHeaders.Location, "/api/v2/artwork/refreshed.webp"),
                            )

                        "/api/v2/artwork/refreshed.webp" ->
                            respond(
                                content = byteArrayOf(5, 4, 3),
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, "image/webp"),
                            )

                        else -> respond("", status = HttpStatusCode.NotFound)
                    }
                }
            val adapter =
                SiloMediaServerAdapter(
                    config = SiloConfig(baseUrl = SILO_BASE_URL, apiKey = SILO_API_KEY),
                    httpClient = createSiloHttpClient(engine = engine),
                    clockMs = { nowMs },
                    sleepMs = { ms ->
                        sleeps += ms
                        nowMs += ms
                    },
                )

            adapter.fetchArtwork("/api/v2/artwork/rate-limited.webp").shouldBeRight().bytes shouldBe
                byteArrayOf(9, 8, 7)
            sleeps shouldContainExactly listOf(2_000L)

            // Expired signed links refresh cleanly on 401, 403, and 410
            adapter.fetchArtwork("/api/v2/item-posters/exp-401?exp=1&sig=old").shouldBeRight().bytes shouldBe
                byteArrayOf(5, 4, 3)
            adapter.fetchArtwork("/api/v2/item-posters/exp-403?exp=1&sig=old").shouldBeRight().bytes shouldBe
                byteArrayOf(5, 4, 3)
            adapter.fetchArtwork("/api/v2/item-posters/exp-410?exp=1&sig=old").shouldBeRight().bytes shouldBe
                byteArrayOf(5, 4, 3)

            // 301 and 307 redirects are followed safely
            adapter.fetchArtwork("/api/v2/artwork/redir-307").shouldBeRight().bytes shouldBe byteArrayOf(5, 4, 3)
            adapter.fetchArtwork("/api/v2/artwork/redir-301").shouldBeRight().bytes shouldBe byteArrayOf(5, 4, 3)
        }

        test("falls back to parent series poster when episode has no direct poster_url during fetchArtwork") {
            val (adapter, _) =
                buildAdapter { req ->
                    when (req.url.encodedPath) {
                        "/api/v2/admin/catalog/items" ->
                            when (req.url.parameters["content_ids"]) {
                                "ep-no-poster" ->
                                    respondJson(
                                        """{"items":[{"content_id":"ep-no-poster","type":"episode","title":"Ep",""" +
                                            """"series_id":"series-with-poster"}]}""",
                                    )

                                "series-with-poster" ->
                                    respondJson(
                                        """{"items":[{"content_id":"series-with-poster","type":"series",""" +
                                            """"title":"Show","poster_url":"/api/v2/artwork/show-poster.webp"}]}""",
                                    )

                                "ep-orphan" ->
                                    respondJson(
                                        """{"items":[{"content_id":"ep-orphan","type":"episode","title":"Orphan"}]}""",
                                    )

                                else -> respondJson("""{"items":[]}""")
                            }

                        "/api/v2/artwork/show-poster.webp" ->
                            respond(
                                content = byteArrayOf(7, 7, 7),
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, "image/webp"),
                            )

                        else -> respond("", status = HttpStatusCode.NotFound)
                    }
                }

            val art = adapter.fetchArtwork(adapter.mediaArtworkPath("ep-no-poster", isBackdrop = false)).shouldBeRight()
            art.bytes shouldBe byteArrayOf(7, 7, 7)

            adapter
                .fetchArtwork(adapter.mediaArtworkPath("ep-orphan", isBackdrop = false))
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.NotFound>()
        }

        test("marks roster incomplete and skips fallback on transient profile failure, and paginates profiles") {
            val (adapter, _) =
                buildAdapter { req ->
                    when (req.url.encodedPath) {
                        "/api/v2/admin/users" ->
                            respondJson(
                                """{"items":[""" +
                                    """{"id":"1","username":"alice","role":"admin","enabled":true},""" +
                                    """{"id":"2","username":"bob","role":"user","enabled":true},""" +
                                    """{"id":"3","username":"carol","role":"user","enabled":true}""" +
                                    """],"page":{"has_more":false}}""",
                            )

                        "/api/v2/admin/users/1/profiles" ->
                            when (req.url.parameters["cursor"]) {
                                null ->
                                    respondJson(
                                        """{"items":[{"id":"p-1","name":"Alice","is_primary":true}],""" +
                                            """"page":{"has_more":true,"next_cursor":"p-cur-2"}}""",
                                    )

                                "p-cur-2" ->
                                    respondJson(
                                        """{"items":[{"id":"p-2","name":"Kids","is_primary":false}],""" +
                                            """"page":{"has_more":false}}""",
                                    )

                                else -> respondJson("""{"items":[]}""")
                            }

                        // 503 transient failure -> must mark roster incomplete and NOT emit bogus account "2"
                        "/api/v2/admin/users/2/profiles" -> respond("", status = HttpStatusCode.ServiceUnavailable)

                        // 404 -> account genuinely has no profiles, safe to fall back to account "3"
                        "/api/v2/admin/users/3/profiles" -> respond("", status = HttpStatusCode.NotFound)

                        else -> respond("", status = HttpStatusCode.NotFound)
                    }
                }

            val roster = adapter.fetchUserRoster().shouldBeRight()
            roster.complete shouldBe false
            roster.users.map { it.externalId } shouldContainExactly listOf("p-1", "p-2", "3")

            val access = adapter.fetchUserLibraryAccess().shouldBeRight()
            access.map { it.externalUserId } shouldContainExactly listOf("p-1", "p-2", "3")
        }

        test("fails user roster sync instead of returning empty list when all enabled accounts fail profile lookup") {
            val (adapter, _) =
                buildAdapter { req ->
                    when (req.url.encodedPath) {
                        "/api/v2/admin/users" ->
                            respondJson(
                                """{"items":[""" +
                                    """{"id":"1","username":"alice","role":"admin","enabled":true},""" +
                                    """{"id":"2","username":"bob","role":"user","enabled":true}""" +
                                    """],"page":{"has_more":false}}""",
                            )

                        "/api/v2/admin/users/1/profiles",
                        "/api/v2/admin/users/2/profiles",
                        -> respond("""{"code":"validation_failed"}""", status = HttpStatusCode.UnprocessableEntity)

                        else -> respond("", status = HttpStatusCode.NotFound)
                    }
                }

            val err = adapter.fetchUserRoster().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            err.httpStatusCode shouldBe HttpStatusCode.UnprocessableEntity.value
            adapter.fetchUsers().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            adapter.fetchUserLibraryAccess().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
        }

        test("prefers effective_policy.library_ids over raw library_ids for user library access") {
            val (adapter, _) =
                buildAdapter { req ->
                    when (req.url.encodedPath) {
                        "/api/v2/admin/users" ->
                            respondJson(
                                """
                                {
                                  "items": [
                                    {
                                      "id": "1",
                                      "username": "group_member",
                                      "role": "user",
                                      "enabled": true,
                                      "library_ids": null,
                                      "effective_policy": {"library_ids": ["lib-movies"]}
                                    },
                                    {
                                      "id": "2",
                                      "username": "restricted_empty",
                                      "role": "user",
                                      "enabled": true,
                                      "library_ids": null,
                                      "effective_policy": {"library_ids": []}
                                    }
                                  ],
                                  "page": {"has_more": false}
                                }
                                """.trimIndent(),
                            )

                        "/api/v2/admin/users/1/profiles" ->
                            respondJson("""{"items":[{"id":"p-1","name":"Member","is_primary":true}]}""")

                        "/api/v2/admin/users/2/profiles" ->
                            respondJson("""{"items":[{"id":"p-2","name":"Restricted","is_primary":true}]}""")

                        else -> respond("", status = HttpStatusCode.NotFound)
                    }
                }

            val access = adapter.fetchUserLibraryAccess().shouldBeRight()
            val member = access.first { it.externalUserId == "p-1" }
            member.allLibraries shouldBe false
            member.sectionKeys shouldBe setOf("lib-movies")

            val restricted = access.first { it.externalUserId == "p-2" }
            restricted.allLibraries shouldBe false
            restricted.sectionKeys shouldBe emptySet()
        }

        test("infers section type from catalog sample on insights fallback and caches 403 cooldown") {
            var nowMs = 1_000L
            var librariesEndpointCalls = 0
            var catalogPeekCalls = 0
            val engine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/api/v2/libraries" -> {
                            librariesEndpointCalls++
                            respond("", status = HttpStatusCode.Forbidden)
                        }

                        "/api/v2/admin/insights/library" ->
                            respondJson(
                                """{"libraries":[""" +
                                    """{"library_id":"10","name":"4K","titles":12},""" +
                                    """{"library_id":"11","name":"Serien","titles":25},""" +
                                    """{"library_id":"12","name":"Empty Custom","titles":0}""" +
                                    """]}""",
                            )

                        "/api/v2/admin/catalog/items" -> {
                            catalogPeekCalls++
                            when (req.url.parameters["library_id"]) {
                                "10" -> respondJson("""{"items":[{"content_id":"m-1","type":"movie","title":"M"}]}""")
                                "11" -> respondJson("""{"items":[{"content_id":"s-1","type":"series","title":"S"}]}""")
                                else -> respondJson("""{"items":[]}""")
                            }
                        }

                        else -> respond("", status = HttpStatusCode.NotFound)
                    }
                }
            val adapter =
                SiloMediaServerAdapter(
                    config = SiloConfig(baseUrl = SILO_BASE_URL, apiKey = SILO_API_KEY),
                    httpClient = createSiloHttpClient(engine = engine),
                    clockMs = { nowMs },
                )

            val first = adapter.fetchLibrarySections().shouldBeRight()
            first.map { it.sectionKey to it.type } shouldContainExactly
                listOf(
                    "10" to LibrarySectionType.MOVIE,
                    "11" to LibrarySectionType.SHOW,
                    "12" to LibrarySectionType.OTHER,
                )
            librariesEndpointCalls shouldBe 1
            catalogPeekCalls shouldBe 3

            // Within cooldown, /api/v2/libraries is skipped and cached types for 10 & 11 avoid extra peeks
            nowMs += 30_000L
            val second = adapter.fetchLibrarySections().shouldBeRight()
            second.map { it.sectionKey to it.type } shouldContainExactly
                listOf(
                    "10" to LibrarySectionType.MOVIE,
                    "11" to LibrarySectionType.SHOW,
                    "12" to LibrarySectionType.OTHER,
                )
            librariesEndpointCalls shouldBe 1
            catalogPeekCalls shouldBe 4
        }

        test("prioritizes WS catalog.item.changed items in fetchRecentLibraryItems and validates inputs") {
            val eventBus = MutableSharedFlow<MediaServerEvent>(extraBufferCapacity = 8)
            val recorded = mutableListOf<HttpRequestData>()
            val engine =
                MockEngine { req ->
                    recorded += req
                    val contentIds = req.url.parameters["content_ids"]
                    if (contentIds != null) {
                        respondJson(
                            """{"items":[""" +
                                """{"content_id":"ep-new","type":"episode","title":"New Ep","series_id":"s-1"},""" +
                                """{"content_id":"s-1","type":"series","title":"Show"}""" +
                                """]}""",
                        )
                    } else {
                        respondJson(
                            """{"items":[""" +
                                """{"content_id":"ep-old","type":"episode","title":"Old Ep","series_id":"s-1"}""" +
                                """],"page":{"has_more":false}}""",
                        )
                    }
                }
            val adapter =
                SiloMediaServerAdapter(
                    config = SiloConfig(baseUrl = SILO_BASE_URL, apiKey = SILO_API_KEY),
                    httpClient = createSiloHttpClient(engine = engine),
                    eventSource = eventBus,
                )

            val timelineEvent = MediaServerEvent.TimelineEvent(itemId = "ep-new", sectionId = "2", metadataState = "created")
            val collector = launch { adapter.events().first() }
            // Wait until subscription is active and emit timeline events (events() itself must stay side-effect-free)
            while (eventBus.subscriptionCount.value == 0) {
                kotlinx.coroutines.yield()
            }
            eventBus.tryEmit(timelineEvent)
            collector.join()
            // Explicit runtime dispatch records recently changed item IDs
            adapter.onTimelineEvent(timelineEvent)

            val recent =
                adapter
                    .fetchRecentLibraryItems("2", start = 0, size = 10, itemType = LibraryItemType.EPISODE)
                    .shouldBeRight()
            recent.items.map { it.ratingKey } shouldContainExactly listOf("ep-new", "ep-old")

            // Invalid inputs fail without HTTP calls
            val countBeforeBad = recorded.size
            adapter.fetchRecentLibraryItems("", start = 0, size = 10).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
            adapter.fetchRecentLibraryItems("2", start = -1, size = 10).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
            adapter.fetchRecentLibraryItems("2", start = 0, size = 0).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
            recorded.size shouldBe countBeforeBad
        }

        test("parses fractional file_duration in active sessions cleanly") {
            val (adapter, _) =
                buildAdapter { _ ->
                    respondJson(
                        """{"items":[{"session_id":"s-frac","user_id":"1","username":"alice",""" +
                            """"profile_id":"p-1","media_item_id":"m-1","media_title":"Float Dur",""" +
                            """"media_type":"movie","file_duration":3400.75,"position_seconds":12.5,""" +
                            """"play_method":"direct","stream_location":"lan"}],"page":{"has_more":false}}""",
                    )
                }
            val session = adapter.fetchActiveSessions().shouldBeRight().single()
            session.media.durationMs shouldBe 3_400_750L
            session.viewOffsetMs shouldBe 12_500L
        }

        test("derives parent series fallback for missing anchored episodes and seasons in fetchArtwork and fetchMediaSectionKey") {
            val (adapter, _) =
                buildAdapter { req ->
                    when (req.url.encodedPath) {
                        "/api/v2/admin/catalog/items" ->
                            when (req.url.parameters["content_ids"]) {
                                // Episode and season are missing from admin/catalog/items (e.g. removed after watch)
                                "episode-tvdb-81189-1-2",
                                "season-tvdb-81189-1",
                                -> respondJson("""{"items":[]}""")

                                // Episode exists without poster_url or series_id -> derives series-tmdb-1396
                                "episode-tmdb-1396-2-3" ->
                                    respondJson(
                                        """{"items":[{"content_id":"episode-tmdb-1396-2-3",""" +
                                            """"type":"episode","title":"Bit by a Dead Bee"}]}""",
                                    )

                                "series-tvdb-81189" ->
                                    respondJson(
                                        """{"items":[{"content_id":"series-tvdb-81189","type":"series","title":"Breaking Bad",""" +
                                            """"library_ids":["lib-tv"],"poster_url":"/api/v2/artwork/bb-poster.webp"}]}""",
                                    )

                                "series-tmdb-1396" ->
                                    respondJson(
                                        """{"items":[{"content_id":"series-tmdb-1396","type":"series","title":"Breaking Bad",""" +
                                            """"library_ids":["lib-tv-2"],"poster_url":"/api/v2/artwork/bb-poster.webp"}]}""",
                                    )

                                else -> respondJson("""{"items":[]}""")
                            }

                        "/api/v2/artwork/bb-poster.webp" ->
                            respond(
                                content = byteArrayOf(3, 1, 4),
                                status = HttpStatusCode.OK,
                                headers = headersOf(HttpHeaders.ContentType, "image/webp"),
                            )

                        else -> respond("", status = HttpStatusCode.NotFound)
                    }
                }

            adapter
                .fetchArtwork(adapter.mediaArtworkPath("episode-tvdb-81189-1-2", isBackdrop = false))
                .shouldBeRight()
                .bytes shouldBe byteArrayOf(3, 1, 4)

            adapter
                .fetchArtwork(adapter.mediaArtworkPath("season-tvdb-81189-1", isBackdrop = false))
                .shouldBeRight()
                .bytes shouldBe byteArrayOf(3, 1, 4)

            adapter
                .fetchArtwork(adapter.mediaArtworkPath("episode-tmdb-1396-2-3", isBackdrop = false))
                .shouldBeRight()
                .bytes shouldBe byteArrayOf(3, 1, 4)

            adapter.fetchMediaSectionKey("episode-tvdb-81189-1-2").shouldBeRight() shouldBe "lib-tv"
            adapter.fetchMediaSectionKey("season-tvdb-81189-1").shouldBeRight() shouldBe "lib-tv"
            adapter.fetchMediaSectionKey("unanchored-missing").shouldBeRight().shouldBeNull()
        }

        test("retries HTTP 503 with Retry-After on busy artwork fetches and fails fast without Retry-After") {
            val sleeps = mutableListOf<Long>()
            var nowMs = 10_000L
            var busyCalls = 0
            val engine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/api/v2/item-posters/series-busy" -> {
                            busyCalls++
                            if (busyCalls <= 2) {
                                respond(
                                    content = """{"status":503,"detail":"Poster fetches are busy."}""",
                                    status = HttpStatusCode.ServiceUnavailable,
                                    headers =
                                        headersOf(
                                            HttpHeaders.ContentType to listOf("application/problem+json"),
                                            HttpHeaders.RetryAfter to listOf("3"),
                                        ),
                                )
                            } else {
                                respond(
                                    content = byteArrayOf(4, 5, 6),
                                    status = HttpStatusCode.OK,
                                    headers = headersOf(HttpHeaders.ContentType, "image/webp"),
                                )
                            }
                        }

                        "/api/v2/item-posters/series-down" ->
                            respond(
                                content = """{"status":503,"detail":"Storage unavailable"}""",
                                status = HttpStatusCode.ServiceUnavailable,
                                headers = jsonHeaders(),
                            )

                        "/api/v2/item-posters/series-unavailable" ->
                            respond(
                                content = """{"status":503,"detail":"The poster service is not available."}""",
                                status = HttpStatusCode.ServiceUnavailable,
                                headers =
                                    headersOf(
                                        HttpHeaders.ContentType to listOf("application/problem+json"),
                                        HttpHeaders.RetryAfter to listOf("30"),
                                    ),
                            )

                        "/api/v2/artwork/storage-down.webp" ->
                            respond(
                                content = """{"status":503,"detail":"The artwork storage service is not available."}""",
                                status = HttpStatusCode.ServiceUnavailable,
                                headers =
                                    headersOf(
                                        HttpHeaders.ContentType to listOf("application/problem+json"),
                                        HttpHeaders.RetryAfter to listOf("5"),
                                    ),
                            )

                        "/api/v2/admin/sessions" -> respondJson("""{"items":[],"page":{"has_more":false}}""")

                        else -> respond("", status = HttpStatusCode.NotFound)
                    }
                }
            val adapter =
                SiloMediaServerAdapter(
                    config = SiloConfig(baseUrl = SILO_BASE_URL, apiKey = SILO_API_KEY),
                    httpClient = createSiloHttpClient(engine = engine),
                    clockMs = { nowMs },
                    sleepMs = { ms ->
                        sleeps += ms
                        nowMs += ms
                    },
                )

            val art = adapter.fetchArtwork("/api/v2/item-posters/series-busy?exp=9999&sig=ok").shouldBeRight()
            art.bytes shouldBe byteArrayOf(4, 5, 6)
            busyCalls shouldBe 3
            sleeps shouldContainExactly listOf(3_000L, 3_000L)

            // 503 without Retry-After, 503 with long Retry-After (30s unavailable), and 503 on /api/v2/artwork/*
            // all fail immediately with no sleep
            val sleepsBeforeDown = sleeps.size
            adapter
                .fetchArtwork("/api/v2/item-posters/series-down?exp=9999&sig=ok")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            adapter
                .fetchArtwork("/api/v2/item-posters/series-unavailable?exp=9999&sig=ok")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            adapter
                .fetchArtwork("/api/v2/artwork/storage-down.webp?exp=9999&sig=ok")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            sleeps.size shouldBe sleepsBeforeDown

            // Unrelated API calls do not observe a global cooldown from artwork 503s
            adapter.fetchActiveSessions().shouldBeRight().shouldBeEmpty()
            sleeps.size shouldBe sleepsBeforeDown
        }

        test("sends repeated content_ids query parameters when fetching multiple WS-changed items") {
            val eventBus = MutableSharedFlow<MediaServerEvent>(extraBufferCapacity = 8)
            val batchContentIdParams = mutableListOf<List<String>>()
            val engine =
                MockEngine { req ->
                    val ids = req.url.parameters.getAll("content_ids")
                    if (ids != null) {
                        batchContentIdParams += ids
                        respondJson(
                            """{"items":[""" +
                                """{"content_id":"ep-a","type":"episode","title":"Ep A","series_id":"s-1"},""" +
                                """{"content_id":"ep-b","type":"episode","title":"Ep B","series_id":"s-1"}""" +
                                """]}""",
                        )
                    } else {
                        respondJson(
                            """{"items":[{"content_id":"ep-old","type":"episode","title":"Old","series_id":"s-1"}],""" +
                                """"page":{"has_more":false}}""",
                        )
                    }
                }
            val adapter =
                SiloMediaServerAdapter(
                    config = SiloConfig(baseUrl = SILO_BASE_URL, apiKey = SILO_API_KEY),
                    httpClient = createSiloHttpClient(engine = engine),
                    eventSource = eventBus,
                )

            val seenEvents = mutableListOf<MediaServerEvent>()
            val collector =
                launch {
                    adapter.events().collect { ev ->
                        seenEvents += ev
                        if (seenEvents.size == 2) throw kotlinx.coroutines.CancellationException()
                    }
                }
            while (eventBus.subscriptionCount.value == 0) {
                kotlinx.coroutines.yield()
            }
            val evA = MediaServerEvent.TimelineEvent(itemId = "ep-a", sectionId = "2", metadataState = "created")
            val evB = MediaServerEvent.TimelineEvent(itemId = "ep-b", sectionId = "2", metadataState = "created")
            eventBus.tryEmit(evA)
            eventBus.tryEmit(evB)
            collector.join()
            adapter.onTimelineEvent(evA)
            adapter.onTimelineEvent(evB)

            val recent =
                adapter
                    .fetchRecentLibraryItems("2", start = 0, size = 10, itemType = LibraryItemType.EPISODE)
                    .shouldBeRight()
            recent.items.map { it.ratingKey }.toSet() shouldBe setOf("ep-a", "ep-b", "ep-old")
            batchContentIdParams shouldHaveSize 1
            batchContentIdParams.single().toSet() shouldBe setOf("ep-a", "ep-b")
        }

        test("SiloMediaServerProvider omits unsupported ARTIST/ALBUM catalog types and preserves insight counts for audio sections") {
            SiloMediaServerProvider.CAPABILITIES.supportedMediaTypes shouldBe
                (MediaServerCapabilities.VOD_MEDIA_TYPES + MediaType.TRACK + MediaType.LIVE_TV)

            val (scopedAdapter, _) =
                buildAdapter { req ->
                    when (req.url.encodedPath) {
                        "/api/v2/libraries" -> respond("", status = HttpStatusCode.Forbidden)
                        "/api/v2/admin/insights/library" ->
                            respondJson(
                                """{"libraries":[{"library_id":"lib-audio","name":"Audiobooks","titles":27}]}""",
                            )

                        else -> respond("", status = HttpStatusCode.NotFound)
                    }
                }

            val sections = scopedAdapter.fetchLibrarySections().shouldBeRight()
            sections shouldHaveSize 1
            sections.single().type shouldBe LibrarySectionType.ARTIST
            sections.single().count shouldBe 27

            scopedAdapter.fetchLibraryCount("lib-audio", LibraryItemType.TRACK).shouldBeRight() shouldBe 27
            scopedAdapter.fetchLibraryCount("lib-audio", LibraryItemType.ARTIST).shouldBeRight() shouldBe 0
            scopedAdapter.fetchLibraryCount("lib-audio", LibraryItemType.ALBUM).shouldBeRight() shouldBe 0
        }

        test("streams multi-page user rosters and fetches profiles concurrently with bounded semaphore") {
            val inFlight = AtomicInteger(0)
            val maxInFlight = AtomicInteger(0)
            val (adapter, _) =
                buildAdapter { req ->
                    when (req.url.encodedPath) {
                        "/api/v2/admin/users" ->
                            when (req.url.parameters["cursor"]) {
                                null -> {
                                    val items =
                                        (1..10).joinToString(",") { id ->
                                            """{"id":"u-$id","username":"user$id","role":"user","enabled":true}"""
                                        }
                                    respondJson(
                                        """{"items":[$items,{"id":"u-disabled","username":"off","role":"user","enabled":false}],""" +
                                            """"page":{"has_more":true,"next_cursor":"page-2"}}""",
                                    )
                                }

                                "page-2" -> {
                                    val items =
                                        (11..20).joinToString(",") { id ->
                                            """{"id":"u-$id","username":"user$id","role":"user","enabled":true}"""
                                        }
                                    respondJson("""{"items":[$items],"page":{"has_more":false}}""")
                                }

                                else -> error("Unexpected cursor: ${req.url.parameters["cursor"]}")
                            }

                        else -> {
                            val current = inFlight.incrementAndGet()
                            maxInFlight.updateAndGet { prev -> maxOf(prev, current) }
                            try {
                                delay(25)
                                val id = req.url.encodedPath.substringAfter("/api/v2/admin/users/").substringBefore("/profiles")
                                respondJson(
                                    """{"items":[{"id":"p-$id","name":"Profile $id","is_primary":true},""" +
                                        """{"id":"","name":"Blank"}]}""",
                                )
                            } finally {
                                inFlight.decrementAndGet()
                            }
                        }
                    }
                }

            val roster = adapter.fetchUserRoster().shouldBeRight()
            roster.complete shouldBe true
            roster.users.map { it.externalId } shouldContainExactly (1..20).map { "p-u-$it" }
            maxInFlight.get() shouldBeGreaterThan 1
            maxInFlight.get() shouldBeLessThanOrEqual MAX_CONCURRENT_PROFILE_FETCHES

            adapter.fetchUsers().shouldBeRight().map { it.externalId } shouldContainExactly (1..20).map { "p-u-$it" }
            adapter.fetchUserLibraryAccess().shouldBeRight().map { it.externalUserId } shouldContainExactly (1..20).map { "p-u-$it" }
        }

        test("breaks cursor cycles cleanly and streams partial profile failures across user pages") {
            val sessionCursors = mutableListOf<String?>()
            val (adapter, _) =
                buildAdapter { req ->
                    when (req.url.encodedPath) {
                        "/api/v2/admin/sessions" -> {
                            val cursor = req.url.parameters["cursor"]
                            sessionCursors += cursor
                            when (cursor) {
                                null ->
                                    respondJson(
                                        """{"items":[{"session_id":"s-1","media_item_id":"m-1","media_title":"A","media_type":"movie"},""" +
                                            """{"session_id":"","media_item_id":"m-bad","media_title":"Bad","media_type":"movie"}],""" +
                                            """"page":{"has_more":true,"next_cursor":"c-a"}}""",
                                    )
                                "c-a" ->
                                    respondJson(
                                        """{"items":[{"session_id":"s-2","media_item_id":"m-2",""" +
                                            """"media_title":"B","media_type":"movie"}],""" +
                                            """"page":{"has_more":true,"next_cursor":"c-a"}}""",
                                    )
                                else -> respondJson("""{"items":[],"page":{"has_more":false}}""")
                            }
                        }

                        "/api/v2/admin/users" ->
                            when (req.url.parameters["cursor"]) {
                                null ->
                                    respondJson(
                                        """{"items":[{"id":"u-1","username":"ok","role":"user","enabled":true}],""" +
                                            """"page":{"has_more":true,"next_cursor":"u-page-2"}}""",
                                    )
                                else ->
                                    respondJson(
                                        """{"items":[{"id":"u-2","username":"bad","role":"user","enabled":true}],""" +
                                            """"page":{"has_more":false}}""",
                                    )
                            }

                        "/api/v2/admin/users/u-1/profiles" ->
                            respondJson("""{"items":[{"id":"p-1","name":"OK","is_primary":true}]}""")

                        "/api/v2/admin/users/u-2/profiles" ->
                            respond("", status = HttpStatusCode.InternalServerError)

                        else -> respond("", status = HttpStatusCode.NotFound)
                    }
                }

            val sessions = adapter.fetchActiveSessions().shouldBeRight()
            sessions.map { it.sessionId } shouldContainExactly listOf("s-1", "s-2")
            sessionCursors shouldContainExactly listOf(null, "c-a")

            val roster = adapter.fetchUserRoster().shouldBeRight()
            roster.complete shouldBe false
            roster.users.map { it.externalId } shouldContainExactly listOf("p-1")
        }

        test("breaks multi-step C1 -> C2 -> C1 cursor cycles in fetchLibraryItems random-offset walk") {
            val catalogCursors = mutableListOf<String?>()
            val (adapter, _) =
                buildAdapter { req ->
                    req.url.encodedPath shouldBe "/api/v2/admin/catalog/items"
                    val cursor = req.url.parameters["cursor"]
                    catalogCursors += cursor
                    when (cursor) {
                        null ->
                            respondJson(
                                """{"items":[{"content_id":"m-1","type":"movie","title":"M1"}],""" +
                                    """"page":{"has_more":true,"next_cursor":"C1"}}""",
                            )
                        "C1" ->
                            respondJson(
                                """{"items":[{"content_id":"m-2","type":"movie","title":"M2"}],""" +
                                    """"page":{"has_more":true,"next_cursor":"C2"}}""",
                            )
                        "C2" ->
                            respondJson(
                                """{"items":[{"content_id":"m-3","type":"movie","title":"M3"}],""" +
                                    """"page":{"has_more":true,"next_cursor":"C1"}}""",
                            )
                        else -> error("Unexpected cursor loop: $cursor")
                    }
                }

            val page = adapter.fetchLibraryItems("1", start = 2, size = 2, itemType = LibraryItemType.MOVIE).shouldBeRight()
            catalogCursors shouldContainExactly listOf(null, "C1", "C2")
            page.offset shouldBe 2
            page.items.map { it.ratingKey } shouldContainExactly listOf("m-3")
            page.totalSize shouldBe 3
        }
    })
