package app.hononeko.miru.adapter.dispatcharr

import app.hononeko.miru.adapter.MediaServerCategory
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.PlaybackState
import app.hononeko.miru.adapter.ServerAuthMethod
import app.hononeko.miru.adapter.ServerCredentials
import app.hononeko.miru.adapter.ServerInstanceConnectionConfig
import app.hononeko.miru.adapter.StreamDecision
import app.hononeko.miru.adapter.StreamLocation
import app.hononeko.miru.adapter.http.MAX_UPSTREAM_ARTWORK_BYTES
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.MediaServerRecord
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

private const val DISPATCHARR_URL = "http://dispatcharr.local:9191"

private fun jsonHeaders() = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())

class DispatcharrAdapterTest :
    FunSpec({
        test("X-API-Key auth checks health, maps multi-client active channels with EPG and app-keyed synthetic users, and fetches logos") {
            val apiKey = TestCredentials.apiKey(seed = "disp-api-key")
            val recorded = mutableListOf<HttpRequestData>()
            val nowMs = AtomicLong(1_750_011_300_000L)
            val engine =
                MockEngine { req ->
                    recorded += req
                    when (req.url.encodedPath) {
                        "/proxy/ts/status" ->
                            respond(
                                """{"count":2,"channels":[""" +
                                    """{"channel_id":"ch-uuid-1","stream_name":"ESPN HD","stream_profile":"Passthrough",""" +
                                    """"video_codec":"h264","audio_codec":"aac","resolution":"1920x1080",""" +
                                    """"audio_channels":"5.1","avg_bitrate_kbps":6400.4,"stream_type":"mpegts",""" +
                                    """"clients":[""" +
                                    """{"client_id":"c-1","ip_address":"192.168.1.50",""" +
                                    """"user_agent":"TiviMate/4.7.0 (Android TV)","output_format":"ts"},""" +
                                    """{"client_id":"c-2","ip_address":"203.0.113.10",""" +
                                    """"user_agent":"VLC/3.0.20 LibVLC/3.0.20","output_profile_id":7,"output_format":"hls"}""" +
                                    """]},""" +
                                    """{"channel_id":"ch-uuid-empty","stream_name":"Idle","clients":[]}""" +
                                    """]}""",
                                HttpStatusCode.OK,
                                jsonHeaders(),
                            )

                        "/api/core/version/" ->
                            respond("""{"version":"0.14.2"}""", HttpStatusCode.OK, jsonHeaders())

                        "/api/channels/channels/" ->
                            respond(
                                """{"count":1,"results":[{"id":10,"uuid":"ch-uuid-1","name":"ESPN HD",""" +
                                    """"channel_number":206,"logo_id":42,"tvg_id":"espn.us"}]}""",
                                HttpStatusCode.OK,
                                jsonHeaders(),
                            )

                        "/api/epg/current-programs/" ->
                            respond(
                                """[{"channel_uuid":"ch-uuid-1","title":"SportsCenter","sub_title":"Live Edition",""" +
                                    """"start_time":"2025-06-15T18:00:00Z","end_time":"2025-06-15T19:00:00Z"}]""",
                                HttpStatusCode.OK,
                                jsonHeaders(),
                            )

                        "/api/channels/logos/42/cache" ->
                            respond(byteArrayOf(10, 20, 30, 40), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/png"))

                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }

            val adapter =
                DispatcharrMediaServerAdapter(
                    baseUrl = DISPATCHARR_URL,
                    credentials = ServerCredentials.Token(apiKey),
                    httpClient = createDispatcharrHttpClient(engine = engine),
                    clock = nowMs::get,
                )

            val identity = adapter.checkHealth().shouldBeRight()
            identity.friendlyName shouldBe "Dispatcharr"
            identity.version shouldBe "0.14.2"
            identity.machineIdentifier shouldBe DispatcharrMapper.deterministicMachineId(DISPATCHARR_URL)

            val sessions = adapter.fetchActiveSessions().shouldBeRight()
            sessions shouldHaveSize 2

            val lanClient = sessions.first { it.player.address == "192.168.1.50" }
            lanClient.state shouldBe PlaybackState.PLAYING
            lanClient.viewOffsetMs shouldBe 900_000L
            lanClient.media.mediaType shouldBe MediaType.LIVE_TV
            lanClient.media.ratingKey shouldBe "channel:ch-uuid-1"
            lanClient.media.grandparentTitle shouldBe "ESPN HD"
            lanClient.media.title shouldBe "SportsCenter"
            lanClient.media.parentTitle shouldBe "Live Edition"
            lanClient.media.durationMs shouldBe 3_600_000L
            lanClient.media.thumbPath shouldBe "/api/channels/logos/42/cache"
            lanClient.user.externalId shouldBe "client:tivimate"
            lanClient.user.username shouldBe "TiviMate"
            lanClient.player.product shouldBe "TiviMate"
            lanClient.player.location shouldBe StreamLocation.LAN
            lanClient.player.isLocal shouldBe true
            lanClient.technical.decision shouldBe StreamDecision.DIRECT_STREAM
            lanClient.technical.videoResolution shouldBe "1080p"
            lanClient.technical.videoCodec shouldBe "h264"
            lanClient.technical.audioCodec shouldBe "aac"
            lanClient.technical.audioChannels shouldBe 6
            lanClient.technical.bitrateKbps shouldBe 6400

            val wanTranscodeClient = sessions.first { it.player.address == "203.0.113.10" }
            wanTranscodeClient.user.externalId shouldBe "client:vlc"
            wanTranscodeClient.user.username shouldBe "VLC"
            wanTranscodeClient.player.location shouldBe StreamLocation.WAN
            wanTranscodeClient.player.isLocal shouldBe false
            wanTranscodeClient.technical.decision shouldBe StreamDecision.TRANSCODE
            wanTranscodeClient.technical.container shouldBe "hls"

            // Channel logo lookup and safe artwork fetch
            adapter.mediaArtworkPath("channel:ch-uuid-1", isBackdrop = false) shouldBe "/api/channels/logos/42/cache"
            adapter.mediaArtworkPath("channel:ch-uuid-1", isBackdrop = true).shouldBeNull()
            val art = adapter.fetchArtwork("/api/channels/logos/42/cache").shouldBeRight()
            art.bytes shouldBe byteArrayOf(10, 20, 30, 40)
            art.contentType shouldBe "image/png"

            // All authenticated calls carried X-API-Key (never in query string)
            recorded.filterNot { it.url.encodedPath == "/api/core/version/" }.forEach { req ->
                req.headers["X-API-Key"] shouldBe apiKey
                req.url.toString() shouldNotContain apiKey
            }

            // Second poll within cache TTL reuses channel + EPG caches without extra HTTP calls
            val countBeforeSecondPoll = recorded.size
            adapter.fetchActiveSessions().shouldBeRight() shouldHaveSize 2
            recorded.size shouldBe countBeforeSecondPoll + 1
        }

        test("JWT auth logs in, refreshes on 401, falls back to full re-login when refresh fails, and redacts secrets") {
            val password = TestCredentials.password(seed = "disp-jwt-pw")
            val access1 = TestCredentials.jwt(seed = "disp-access-1")
            val access2 = TestCredentials.jwt(seed = "disp-access-2")
            val access3 = TestCredentials.jwt(seed = "disp-access-3")
            val refresh1 = TestCredentials.token(prefix = "ref", seed = "disp-ref-1")

            val statusCalls = AtomicInteger(0)
            val loginCalls = AtomicInteger(0)
            val refreshCalls = AtomicInteger(0)

            val engine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/api/accounts/token/" -> {
                            val n = loginCalls.incrementAndGet()
                            val tok = if (n == 1) access1 else access3
                            respond("""{"access":"$tok","refresh":"$refresh1"}""", HttpStatusCode.OK, jsonHeaders())
                        }

                        "/api/accounts/token/refresh/" -> {
                            val n = refreshCalls.incrementAndGet()
                            if (n == 1) {
                                respond("""{"access":"$access2"}""", HttpStatusCode.OK, jsonHeaders())
                            } else {
                                respond("", HttpStatusCode.Unauthorized)
                            }
                        }

                        "/proxy/ts/status" -> {
                            val auth = req.headers[HttpHeaders.Authorization]
                            when (statusCalls.incrementAndGet()) {
                                1 -> {
                                    auth shouldBe "Bearer $access1"
                                    respond("", HttpStatusCode.Unauthorized)
                                }

                                2 -> {
                                    auth shouldBe "Bearer $access2"
                                    respond("""{"count":0,"channels":[]}""", HttpStatusCode.OK, jsonHeaders())
                                }

                                3 -> {
                                    auth shouldBe "Bearer $access2"
                                    respond("", HttpStatusCode.Unauthorized)
                                }

                                else -> {
                                    auth shouldBe "Bearer $access3"
                                    respond("""{"count":0,"channels":[]}""", HttpStatusCode.OK, jsonHeaders())
                                }
                            }
                        }

                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }

            val adapter =
                DispatcharrMediaServerAdapter(
                    baseUrl = DISPATCHARR_URL,
                    credentials = ServerCredentials.UsernamePassword("admin", password),
                    httpClient = createDispatcharrHttpClient(engine = engine),
                )

            // First call: login -> 401 -> refresh -> access2 succeeds
            adapter.fetchActiveSessions().shouldBeRight().shouldBeEmpty()
            loginCalls.get() shouldBe 1
            refreshCalls.get() shouldBe 1

            // Second call: access2 -> 401 -> refresh fails -> fallback re-login -> access3 succeeds
            adapter.fetchActiveSessions().shouldBeRight().shouldBeEmpty()
            loginCalls.get() shouldBe 2
            refreshCalls.get() shouldBe 2

            // Secret redaction on transport errors
            val failingEngine =
                MockEngine {
                    throw IOException("failed Authorization: Bearer $access3 password=$password")
                }
            val failingAdapter =
                DispatcharrMediaServerAdapter(
                    baseUrl = DISPATCHARR_URL,
                    credentials = ServerCredentials.UsernamePassword("admin", password),
                    httpClient = createDispatcharrHttpClient(engine = failingEngine),
                )
            val err = failingAdapter.checkHealth().shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            err.message shouldNotContain password
            err.message shouldNotContain access3
        }

        test("EPG lookup fails open while preserving last known program and fetchArtwork enforces strict SSRF/redirect rules") {
            val apiKey = TestCredentials.apiKey(seed = "disp-epg-key")
            val nowMs = AtomicLong(1_000_000L)
            val epgShouldFail = AtomicInteger(0)

            val engine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/proxy/ts/status" ->
                            respond(
                                """{"count":1,"channels":[{"channel_id":"c-9","stream_name":"BBC News",""" +
                                    """"clients":[{"client_id":"1","ip_address":"10.0.0.5","user_agent":"Kodi/21"}]}]}""",
                                HttpStatusCode.OK,
                                jsonHeaders(),
                            )

                        "/api/channels/channels/" ->
                            respond("""[{"id":9,"uuid":"c-9","name":"BBC News","logo_id":99}]""", HttpStatusCode.OK, jsonHeaders())

                        "/api/epg/current-programs/" ->
                            if (epgShouldFail.get() == 0) {
                                respond("""[{"channel_uuid":"c-9","title":"World Tonight"}]""", HttpStatusCode.OK, jsonHeaders())
                            } else {
                                respond("", HttpStatusCode.ServiceUnavailable)
                            }

                        "/api/channels/logos/99/cache" ->
                            respond(
                                "",
                                HttpStatusCode.Found,
                                headersOf(HttpHeaders.Location, "http://169.254.169.254/latest/meta-data"),
                            )

                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }

            val adapter =
                DispatcharrMediaServerAdapter(
                    baseUrl = DISPATCHARR_URL,
                    credentials = ServerCredentials.Token(apiKey),
                    httpClient = createDispatcharrHttpClient(engine = engine),
                    clock = nowMs::get,
                )

            val first = adapter.fetchActiveSessions().shouldBeRight().single()
            first.media.title shouldBe "World Tonight"
            first.media.durationMs.shouldBeNull()
            first.viewOffsetMs shouldBe 0L

            // Advance past 60s EPG TTL and fail EPG upstream -> retains last known program fail-open
            nowMs.addAndGet(120_000L)
            epgShouldFail.set(1)
            val second = adapter.fetchActiveSessions().shouldBeRight().single()
            second.media.title shouldBe "World Tonight"
            second.media.grandparentTitle shouldBe "BBC News"

            // Reject external URLs, path traversal, non-numeric logo IDs, and 3xx redirects
            listOf(
                "",
                "http://evil.example/logo.png",
                "//evil.example/logo.png",
                "/api/channels/logos/../secret/cache",
                "/api/channels/logos/abc/cache",
                "/api/other/1/cache",
            ).forEach { badPath ->
                adapter.fetchArtwork(badPath).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            }
            adapter.fetchArtwork("/api/channels/logos/99/cache").shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()

            // Unsupported methods return empty/error cleanly
            adapter.fetchUsers().shouldBeRight().shouldBeEmpty()
            adapter.fetchUserLibraryAccess().shouldBeRight().shouldBeEmpty()
            adapter.fetchLibrarySections().shouldBeRight().shouldBeEmpty()
            adapter.fetchLibraryCount("1", null).shouldBeRight() shouldBe 0
            adapter.fetchLibraryItems("1", 0, 10, null).shouldBeRight().items.shouldBeEmpty()
            adapter.fetchMediaDetails("channel:c-9").shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
            adapter.terminateSession("s-1", "reason").shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
        }

        test("DispatcharrMediaServerProvider exposes LIVE_TV feature gate, capabilities, openConnection, and revoke notice") {
            val provider = DispatcharrMediaServerProvider(httpClientEngineFactory = { MockEngine { respond("", HttpStatusCode.OK) } })
            provider.serverType shouldBe "dispatcharr"
            provider.displayName shouldBe "Dispatcharr"
            provider.category shouldBe MediaServerCategory.LIVE_TV
            provider.requiredFeature shouldBe MiruFeature.LIVE_TV
            provider.supportedAuthMethods shouldBe linkedSetOf(ServerAuthMethod.TOKEN, ServerAuthMethod.USERNAME_PASSWORD)
            provider.capabilities.supportsTermination shouldBe false
            provider.capabilities.supportsUserIdentity shouldBe false
            provider.capabilities.supportsMediaDetails shouldBe false
            provider.capabilities.supportsPlaybackProgress shouldBe false
            provider.capabilities.supportsLibraries shouldBe false
            provider.capabilities.supportedMediaTypes shouldBe setOf(MediaType.LIVE_TV)

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            val opened =
                provider.openConnection(
                    config =
                        ServerInstanceConnectionConfig(
                            baseUrl = DISPATCHARR_URL,
                            credentials = ServerCredentials.Token(TestCredentials.apiKey(seed = "disp-open")),
                            pollIntervalSeconds = 20,
                            websocketEnabled = false,
                        ),
                    pipelineScope = scope,
                )
            opened.notificationSource.shouldBeNull()
            opened.adapter.serverType shouldBe "dispatcharr"
            opened.onClose()

            val revocation =
                provider.revokeCredentials(
                    MediaServerRecord(
                        id = "srv-d1",
                        name = "Dispatcharr",
                        serverType = "dispatcharr",
                        machineId = "m-1",
                        baseUrl = DISPATCHARR_URL,
                        createdAtMs = 1L,
                        updatedAtMs = 1L,
                    ),
                    plainSecret = null,
                )
            revocation.revoked shouldBe false
            revocation.notice.shouldNotBeNull() shouldContain "Dispatcharr"
        }

        test("resolves channel logos on cold-start via marker, status-only logo_id, and multi-page DRF next pagination") {
            val apiKey = TestCredentials.apiKey(seed = "disp-cold-logo")
            val channelRequests = AtomicInteger(0)
            val engine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/api/channels/channels/" -> {
                            channelRequests.incrementAndGet()
                            when (req.url.parameters["page"]) {
                                null ->
                                    respond(
                                        """{"count":2,"next":"$DISPATCHARR_URL/api/channels/channels/?page=2",""" +
                                            """"results":[{"id":1,"uuid":"ch-p1","name":"Page 1",""" +
                                            """"channel_number":"101.0","logo_id":11}]}""",
                                        HttpStatusCode.OK,
                                        jsonHeaders(),
                                    )

                                "2" ->
                                    respond(
                                        """{"count":2,"next":"http://evil.example/api/channels/channels/?page=3",""" +
                                            """"results":[{"id":2,"uuid":"ch-p2","name":"Page 2",""" +
                                            """"channel_number":"206.5","logo_id":22}]}""",
                                        HttpStatusCode.OK,
                                        jsonHeaders(),
                                    )

                                else -> respond("", HttpStatusCode.NotFound)
                            }
                        }

                        "/api/channels/logos/22/cache" ->
                            respond(byteArrayOf(1, 2, 3), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/png"))

                        "/api/channels/logos/88/cache" ->
                            respond(byteArrayOf(4, 5, 6), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/webp"))

                        "/proxy/ts/status" ->
                            respond(
                                """{"count":1,"channels":[{"channel_id":"ch-status-only","logo_id":88,""" +
                                    """"stream_name":"Status Logo TV","clients":[{"client_id":"c1","ip_address":"10.0.0.2"}]}]}""",
                                HttpStatusCode.OK,
                                jsonHeaders(),
                            )

                        "/api/epg/current-programs/" -> respond("""[]""", HttpStatusCode.OK, jsonHeaders())
                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }

            val adapter =
                DispatcharrMediaServerAdapter(
                    baseUrl = DISPATCHARR_URL,
                    credentials = ServerCredentials.Token(apiKey),
                    httpClient = createDispatcharrHttpClient(engine = engine),
                )

            // Cold-start (before any active stream): returns resolvable channel marker and fetches page 2 lazily
            val coldPath = adapter.mediaArtworkPath("channel:ch-p2", isBackdrop = false).shouldNotBeNull()
            coldPath shouldBe "dispatcharr-channel-logo:ch-p2"
            val coldArt = adapter.fetchArtwork(coldPath).shouldBeRight()
            coldArt.bytes shouldBe byteArrayOf(1, 2, 3)
            coldArt.contentType shouldBe "image/png"
            channelRequests.get() shouldBe 2

            // Subsequent call resolves directly to the canonical logo path from populated cache
            adapter.mediaArtworkPath("channel:ch-p2", isBackdrop = false) shouldBe "/api/channels/logos/22/cache"

            // Unknown channel after successful catalog load returns NotFound; traversal marker returns ValidationError
            adapter.fetchArtwork("dispatcharr-channel-logo:ch-missing").shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
            adapter.fetchArtwork("dispatcharr-channel-logo:../etc").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()

            // Status-only logo_id (absent from /api/channels/channels/) is remembered during fetchActiveSessions
            adapter.fetchActiveSessions().shouldBeRight() shouldHaveSize 1
            adapter.mediaArtworkPath("channel:ch-status-only", isBackdrop = false) shouldBe "/api/channels/logos/88/cache"
            val statusLogo = adapter.fetchArtwork("/api/channels/logos/88/cache").shouldBeRight()
            statusLogo.bytes shouldBe byteArrayOf(4, 5, 6)
            statusLogo.contentType shouldBe "image/webp"

            // Cold-start upstream outage returns UpstreamUnavailable (not NotFound, avoiding negative-cache poisoning)
            val downEngine = MockEngine { respond("", HttpStatusCode.ServiceUnavailable) }
            val downAdapter =
                DispatcharrMediaServerAdapter(
                    baseUrl = DISPATCHARR_URL,
                    credentials = ServerCredentials.Token(apiKey),
                    httpClient = createDispatcharrHttpClient(engine = downEngine),
                )
            downAdapter
                .fetchArtwork("dispatcharr-channel-logo:ch-1")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
        }

        test("getBytes streams bounded artwork, validates Content-Type, avoids NotFound on empty/oversized, and retries JWT 401") {
            val apiKey = TestCredentials.apiKey(seed = "disp-bytes-key")
            val oversizedEngine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/api/channels/logos/1/cache" ->
                            respond(
                                ByteArray(MAX_UPSTREAM_ARTWORK_BYTES + 1),
                                HttpStatusCode.OK,
                                headersOf(HttpHeaders.ContentType, "image/png"),
                            )

                        "/api/channels/logos/2/cache" ->
                            respond(byteArrayOf(), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/png"))

                        "/api/channels/logos/3/cache" ->
                            respond("<html><body>Login</body></html>", HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "text/html"))

                        "/api/channels/logos/4/cache" ->
                            respond(
                                byteArrayOf(7, 8, 9),
                                HttpStatusCode.OK,
                                headersOf(HttpHeaders.ContentType, ContentType.Application.OctetStream.toString()),
                            )

                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }
            val adapter =
                DispatcharrMediaServerAdapter(
                    baseUrl = DISPATCHARR_URL,
                    credentials = ServerCredentials.Token(apiKey),
                    httpClient = createDispatcharrHttpClient(engine = oversizedEngine),
                )

            adapter.fetchArtwork("/api/channels/logos/1/cache").shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            adapter.fetchArtwork("/api/channels/logos/2/cache").shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            adapter.fetchArtwork("/api/channels/logos/3/cache").shouldBeLeft().shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            val octetArt = adapter.fetchArtwork("/api/channels/logos/4/cache").shouldBeRight()
            octetArt.bytes shouldBe byteArrayOf(7, 8, 9)
            octetArt.contentType shouldBe "image/png"

            // JWT 401 retry on streaming getBytes
            val password = TestCredentials.password(seed = "disp-art-jwt-pw")
            val tok1 = TestCredentials.jwt(seed = "disp-art-tok-1")
            val tok2 = TestCredentials.jwt(seed = "disp-art-tok-2")
            val refTok = TestCredentials.token(prefix = "ref", seed = "disp-art-ref")
            val logoCalls = AtomicInteger(0)
            val jwtEngine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/api/accounts/token/" ->
                            respond("""{"access":"$tok1","refresh":"$refTok"}""", HttpStatusCode.OK, jsonHeaders())

                        "/api/accounts/token/refresh/" ->
                            respond("""{"access":"$tok2"}""", HttpStatusCode.OK, jsonHeaders())

                        "/api/channels/logos/55/cache" ->
                            if (logoCalls.incrementAndGet() == 1) {
                                req.headers[HttpHeaders.Authorization] shouldBe "Bearer $tok1"
                                respond("", HttpStatusCode.Unauthorized)
                            } else {
                                req.headers[HttpHeaders.Authorization] shouldBe "Bearer $tok2"
                                respond(byteArrayOf(9, 8, 7), HttpStatusCode.OK, headersOf(HttpHeaders.ContentType, "image/jpeg"))
                            }

                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }
            val jwtAdapter =
                DispatcharrMediaServerAdapter(
                    baseUrl = DISPATCHARR_URL,
                    credentials = ServerCredentials.UsernamePassword("admin", password),
                    httpClient = createDispatcharrHttpClient(engine = jwtEngine),
                )
            val jwtArt = jwtAdapter.fetchArtwork("/api/channels/logos/55/cache").shouldBeRight()
            jwtArt.bytes shouldBe byteArrayOf(9, 8, 7)
            jwtArt.contentType shouldBe "image/jpeg"
            logoCalls.get() shouldBe 2
        }

        test("decodes DRF stringified numbers, null clients, ffprobe audio layouts, and retains channel cache on malformed JSON") {
            val apiKey = TestCredentials.apiKey(seed = "disp-lenient-key")
            val nowMs = AtomicLong(1_750_011_300_000L)
            val corruptChannels = AtomicInteger(0)
            val engine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/proxy/ts/status" ->
                            respond(
                                """{"count":2,"channels":[""" +
                                    """{"channel_id":"ch-1","stream_name":"FOX HD","stream_profile":"Transcode-H264",""" +
                                    """"video_codec":"h264","audio_codec":"ac3","resolution":"1280x720",""" +
                                    """"audio_channels":6,"avg_bitrate_kbps":"4500.6","ffmpeg_speed":"1.05x",""" +
                                    """"uptime":"00:12:30","source_fps":"30000/1001",""" +
                                    """"clients":[{"client_id":"c-1","ip_address":"192.168.1.50:54321, 203.0.113.1",""" +
                                    """"user_agent":"TiviMate/4.7","user_id":12,"connected_at":"2025-06-15T18:00:00Z"}]},""" +
                                    """{"channel_id":"ch-null-clients","clients":null}]}""",
                                HttpStatusCode.OK,
                                jsonHeaders(),
                            )

                        "/api/channels/channels/" ->
                            if (corruptChannels.get() == 0) {
                                respond(
                                    """{"results":[{"id":1,"uuid":"ch-1","name":"FOX HD",""" +
                                        """"channel_number":"206.0","effective_channel_number":"206-1","logo_id":33}]}""",
                                    HttpStatusCode.OK,
                                    jsonHeaders(),
                                )
                            } else {
                                respond("{corrupt-json", HttpStatusCode.OK, jsonHeaders())
                            }

                        "/api/epg/current-programs/" -> respond("""[]""", HttpStatusCode.OK, jsonHeaders())
                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }

            val adapter =
                DispatcharrMediaServerAdapter(
                    baseUrl = DISPATCHARR_URL,
                    credentials = ServerCredentials.Token(apiKey),
                    httpClient = createDispatcharrHttpClient(engine = engine),
                    clock = nowMs::get,
                )

            val first = adapter.fetchActiveSessions().shouldBeRight().single()
            first.media.grandparentTitle shouldBe "FOX HD"
            first.media.thumbPath shouldBe "/api/channels/logos/33/cache"
            first.player.location shouldBe StreamLocation.LAN
            first.player.isLocal shouldBe true
            first.technical.decision shouldBe StreamDecision.TRANSCODE
            first.technical.audioChannels shouldBe 6
            first.technical.bitrateKbps shouldBe 4501
            first.technical.transcodeSpeed shouldBe 1.05

            // Expire 5m channel cache and return malformed JSON -> prior channel cache is retained, not poisoned with emptyMap
            nowMs.addAndGet(6L * 60L * 1_000L)
            corruptChannels.set(1)
            val second = adapter.fetchActiveSessions().shouldBeRight().single()
            second.media.thumbPath shouldBe "/api/channels/logos/33/cache"
            adapter.mediaArtworkPath("channel:ch-1", isBackdrop = false) shouldBe "/api/channels/logos/33/cache"
        }

        test("EPG cache invalidates ended programs, refuses expired fail-open, and preserves cache on malformed JSON") {
            val apiKey = TestCredentials.apiKey(seed = "disp-epg-expiry")
            val startMs = 1_750_010_400_000L // 2025-06-15T18:00:00Z
            val nowMs = AtomicLong(startMs + 59L * 60L * 1_000L + 40_000L) // 18:59:40Z (20s before end)
            val epgMode = AtomicInteger(0) // 0=ok, 1=malformed, 2=503

            val engine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/proxy/ts/status" ->
                            respond(
                                """{"count":1,"channels":[{"channel_id":"ch-epg","stream_name":"ESPN HD",""" +
                                    """"clients":[{"client_id":"1","ip_address":"10.0.0.5","user_agent":"VLC/3.0"}]}]}""",
                                HttpStatusCode.OK,
                                jsonHeaders(),
                            )

                        "/api/channels/channels/" ->
                            respond("""[{"uuid":"ch-epg","name":"ESPN HD","logo_id":5}]""", HttpStatusCode.OK, jsonHeaders())

                        "/api/epg/current-programs/" ->
                            when (epgMode.get()) {
                                0 ->
                                    respond(
                                        """[{"channel_uuid":"ch-epg","title":"SportsCenter",""" +
                                            """"start_time":"2025-06-15T18:00:00Z","end_time":"2025-06-15T19:00:00Z"}]""",
                                        HttpStatusCode.OK,
                                        jsonHeaders(),
                                    )

                                1 -> respond("{bad-epg-json", HttpStatusCode.OK, jsonHeaders())
                                else -> respond("", HttpStatusCode.ServiceUnavailable)
                            }

                        else -> respond("", HttpStatusCode.NotFound)
                    }
                }

            val adapter =
                DispatcharrMediaServerAdapter(
                    baseUrl = DISPATCHARR_URL,
                    credentials = ServerCredentials.Token(apiKey),
                    httpClient = createDispatcharrHttpClient(engine = engine),
                    clock = nowMs::get,
                )

            // 18:59:40Z -> caches SportsCenter (ends 19:00:00Z)
            val beforeEnd = adapter.fetchActiveSessions().shouldBeRight().single()
            beforeEnd.media.title shouldBe "SportsCenter"

            // 19:00:05Z (only 25s later, still inside 60s TTL, but past end_time!) + EPG 503 -> must NOT serve ended program
            nowMs.addAndGet(25_000L)
            epgMode.set(2)
            val afterEnd = adapter.fetchActiveSessions().shouldBeRight().single()
            afterEnd.media.title shouldBe "ESPN HD"

            // Re-seed unexpired program at 18:30:00Z, advance 65s to 18:31:05Z, return malformed JSON -> retains unexpired cache
            nowMs.set(startMs + 30L * 60L * 1_000L)
            epgMode.set(0)
            adapter.fetchActiveSessions().shouldBeRight().single().media.title shouldBe "SportsCenter"

            nowMs.addAndGet(65_000L)
            epgMode.set(1)
            val onMalformed = adapter.fetchActiveSessions().shouldBeRight().single()
            onMalformed.media.title shouldBe "SportsCenter"
        }

        test("DispatcharrMapper.isLocalAddress parses literals without DNS and parseAudioChannels strips ffprobe layout suffixes") {
            listOf(
                "localhost",
                "127.0.0.1:9191",
                "192.168.1.50:54321",
                "192.168.1.50, 203.0.113.10",
                "10.0.0.5",
                "100.64.0.1",
                "::1",
                "[::1]:8080",
                "fe80::1%eth0",
                "[fe80::1%eth0]:9191",
                "[fd12:3456::1]:443",
                "::ffff:10.0.0.5",
                "[::ffff:192.168.1.10]:443",
            ).forEach { addr ->
                DispatcharrMapper.isLocalAddress(addr) shouldBe true
            }

            listOf(
                null,
                "",
                "203.0.113.10",
                "203.0.113.10:50000, 192.168.1.50",
                "8.8.8.8",
                "2001:db8::1",
                "nonexistent.invalid",
            ).forEach { addr ->
                DispatcharrMapper.isLocalAddress(addr) shouldBe false
            }

            DispatcharrMapper.parseAudioChannels("5.1(side)") shouldBe 6
            DispatcharrMapper.parseAudioChannels("7.1(wide)") shouldBe 8
            DispatcharrMapper.parseAudioChannels("quad(side)") shouldBe 4
            DispatcharrMapper.parseAudioChannels("5.0(side)") shouldBe 5
            DispatcharrMapper.parseAudioChannels("6") shouldBe 6
            DispatcharrMapper.parseAudioChannels("5.-1").shouldBeNull()
        }
    })
