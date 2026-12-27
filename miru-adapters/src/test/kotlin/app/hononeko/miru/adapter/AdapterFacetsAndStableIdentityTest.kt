package app.hononeko.miru.adapter

import app.hononeko.miru.adapter.dispatcharr.DispatcharrMediaServerAdapter
import app.hononeko.miru.adapter.dispatcharr.DispatcharrMediaServerProvider
import app.hononeko.miru.adapter.dispatcharr.createDispatcharrHttpClient
import app.hononeko.miru.adapter.http.MediaServerHttpClient
import app.hononeko.miru.adapter.http.ServerOrigin
import app.hononeko.miru.adapter.jellyfin.JellyfinMediaServerAdapter
import app.hononeko.miru.adapter.jellyfin.createJellyfinHttpClient
import app.hononeko.miru.adapter.navidrome.NavidromeMediaServerAdapter
import app.hononeko.miru.adapter.navidrome.NavidromeMediaServerProvider
import app.hononeko.miru.adapter.navidrome.NavidromeSseFrame
import app.hononeko.miru.adapter.navidrome.NavidromeSseParser
import app.hononeko.miru.adapter.navidrome.createNavidromeHttpClient
import app.hononeko.miru.adapter.opensubsonic.OpenSubsonicMediaServerAdapter
import app.hononeko.miru.adapter.opensubsonic.OpenSubsonicMediaServerProvider
import app.hononeko.miru.adapter.plex.PlexMediaServerAdapter
import app.hononeko.miru.adapter.plex.createPlexHttpClient
import app.hononeko.miru.adapter.silo.SiloConfig
import app.hononeko.miru.adapter.silo.SiloMediaServerAdapter
import app.hononeko.miru.adapter.silo.createSiloHttpClient
import app.hononeko.miru.adapter.subsonic.createSubsonicHttpClient
import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.adapter.jellyfin.JellyfinConfig
import app.hononeko.miru.adapter.plex.PlexConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.error.UpstreamFailureReason
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeFalse
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.HttpRequestTimeoutException
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import java.io.IOException

private fun jsonRespHeaders() = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())

class AdapterFacetsAndStableIdentityTest :
    FunSpec({
        test("Dispatcharr uses upstream instance_id or persisted stableMachineId across baseUrl changes and emits AnonymousClient viewer") {
            val apiKey = TestCredentials.apiKey(seed = "disp-stable-id")

            // 1. Upstream instance_id wins even if baseUrl changes
            fun adapterWithUpstreamInstance(url: String) =
                DispatcharrMediaServerAdapter(
                    baseUrl = url,
                    credentials = ServerCredentials.Token(apiKey),
                    httpClient =
                        createDispatcharrHttpClient(
                            engine =
                                MockEngine { req ->
                                    when (req.url.encodedPath) {
                                        "/api/core/version/" ->
                                            respond(
                                                """{"version":"0.15.0","instance_id":"disp-inst-uuid-42"}""",
                                                headers = jsonRespHeaders(),
                                            )
                                        "/proxy/stats/" ->
                                            respond("", HttpStatusCode.NotFound)
                                        "/proxy/ts/status" ->
                                            respond(
                                                """{"count":1,"channels":[{"channel_id":"ch-1","stream_name":"BBC One",""" +
                                                    """"clients":[{"client_id":"c-1","ip_address":"10.0.0.5",""" +
                                                    """"user_agent":"TiviMate/5.0"}]}]}""",
                                                headers = jsonRespHeaders(),
                                            )
                                        else -> respond("[]", headers = jsonRespHeaders())
                                    }
                                },
                        ),
                )

            val firstId = adapterWithUpstreamInstance("http://10.0.0.10:9191").checkHealth().shouldBeRight().machineIdentifier
            val movedId = adapterWithUpstreamInstance("http://dispatcharr.internal:9191").checkHealth().shouldBeRight().machineIdentifier
            firstId shouldBe "dispatcharr-disp-inst-uuid-42"
            movedId shouldBe firstId

            val session = adapterWithUpstreamInstance("http://10.0.0.10:9191").fetchActiveSessions().shouldBeRight().single()
            val viewer = session.viewer.shouldBeInstanceOf<ViewerIdentity.AnonymousClient>()
            viewer.displayLabel shouldBe "TiviMate"
            session.user.isAnonymous.shouldBeTrue()
            session.user.identity shouldBe viewer

            // 2. When upstream has no instance_id, persistedMachineId via provider stays stable across baseUrl edits
            val provider =
                DispatcharrMediaServerProvider(
                    httpClientEngineFactory = {
                        MockEngine { req ->
                            when (req.url.encodedPath) {
                                "/api/core/version/" -> respond("""{"version":"0.15.0"}""", headers = jsonRespHeaders())
                                "/proxy/ts/status" -> respond("""{"count":0,"channels":[]}""", headers = jsonRespHeaders())
                                else -> respond("[]", headers = jsonRespHeaders())
                            }
                        }
                    },
                )
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val moved =
                    provider.openConnection(
                        ServerInstanceConnectionConfig(
                            baseUrl = "http://new-host.local:9191",
                            credentials = ServerCredentials.Token(apiKey),
                            pollIntervalSeconds = 15,
                            websocketEnabled = false,
                            persistedMachineId = "dispatcharr:persisted-mid-99",
                        ),
                        scope,
                    )
                moved.adapter.checkHealth().shouldBeRight().machineIdentifier shouldBe "dispatcharr:persisted-mid-99"
                moved.onClose()

                // 3. Without upstream ID or persistedMachineId, legacy deterministic hash remains backward-compatible
                val legacyA =
                    provider.openConnection(
                        ServerInstanceConnectionConfig(
                            baseUrl = "http://host-a.local:9191",
                            credentials = ServerCredentials.Token(apiKey),
                            pollIntervalSeconds = 15,
                            websocketEnabled = false,
                        ),
                        scope,
                    )
                val legacyB =
                    provider.openConnection(
                        ServerInstanceConnectionConfig(
                            baseUrl = "http://host-b.local:9191",
                            credentials = ServerCredentials.Token(apiKey),
                            pollIntervalSeconds = 15,
                            websocketEnabled = false,
                        ),
                        scope,
                    )
                val legacyIdA = legacyA.adapter.checkHealth().shouldBeRight().machineIdentifier
                val legacyIdB = legacyB.adapter.checkHealth().shouldBeRight().machineIdentifier
                legacyIdA shouldNotBe legacyIdB
                legacyA.onClose()
                legacyB.onClose()

                // 4. R16: persistedMachineId takes priority over newly-introduced upstream instance_id so
                //    upgrading Dispatcharr never splits history or creates a duplicate media_servers row.
                val upgradedProvider =
                    DispatcharrMediaServerProvider(
                        httpClientEngineFactory = {
                            MockEngine { req ->
                                when (req.url.encodedPath) {
                                    "/api/core/version/" ->
                                        respond(
                                            """{"version":"0.16.0","instance_id":"disp-inst-newly-introduced"}""",
                                            headers = jsonRespHeaders(),
                                        )
                                    "/proxy/ts/status" -> respond("""{"count":0,"channels":[]}""", headers = jsonRespHeaders())
                                    else -> respond("[]", headers = jsonRespHeaders())
                                }
                            }
                        },
                    )
                val upgraded =
                    upgradedProvider.openConnection(
                        ServerInstanceConnectionConfig(
                            baseUrl = "http://host-a.local:9191",
                            credentials = ServerCredentials.Token(apiKey),
                            pollIntervalSeconds = 15,
                            websocketEnabled = false,
                            persistedMachineId = legacyIdA,
                        ),
                        scope,
                    )
                upgraded.adapter.checkHealth().shouldBeRight().machineIdentifier shouldBe legacyIdA
                upgraded.onClose()
            } finally {
                scope.cancel()
            }
        }

        test("OpenSubsonic and Navidrome prefer persistedMachineId over newly-introduced upstream serverId and baseUrl hashing") {
            val osToken = TestCredentials.apiKey(seed = "os-stable-id")
            val osWithServerId =
                OpenSubsonicMediaServerAdapter(
                    baseUrl = "http://music-new.local:4533",
                    credentials = ServerCredentials.Token(osToken),
                    httpClient =
                        createSubsonicHttpClient(
                            engine =
                                MockEngine {
                                    respond(
                                        """{"subsonic-response":{"status":"ok","version":"1.16.1","type":"gonic",""" +
                                            """"serverVersion":"0.17.0","serverId":"gonic-inst-7"}}""",
                                        headers = jsonRespHeaders(),
                                    )
                                },
                        ),
                )
            osWithServerId.checkHealth().shouldBeRight().machineIdentifier shouldBe "gonic:gonic-inst-7"
            osWithServerId.imageScaling.shouldNotBeNull().scaleMode shouldBe ImageScaleMode.NATIVE_DIMENSIONS
            osWithServerId.sessionControl.shouldBeNull()
            osWithServerId.historyExport.shouldBeNull()
            osWithServerId.realtimeEvents.shouldBeNull()

            val osProvider =
                OpenSubsonicMediaServerProvider(
                    httpClientEngineFactory = {
                        MockEngine {
                            respond(
                                """{"subsonic-response":{"status":"ok","version":"1.16.1","type":"gonic","serverVersion":"0.17.0"}}""",
                                headers = jsonRespHeaders(),
                            )
                        }
                    },
                )
            val ndProvider =
                NavidromeMediaServerProvider(
                    httpClientEngineFactory = {
                        MockEngine { req ->
                            when (req.url.encodedPath) {
                                "/rest/ping" ->
                                    respond(
                                        """{"subsonic-response":{"status":"ok","version":"1.16.1","type":"navidrome",""" +
                                            """"serverVersion":"0.55.2","openSubsonic":true}}""",
                                        headers = jsonRespHeaders(),
                                    )
                                else ->
                                    respond(
                                        """{"subsonic-response":{"status":"ok","version":"1.16.1","openSubsonicExtensions":[]}}""",
                                        headers = jsonRespHeaders(),
                                    )
                            }
                        }
                    },
                )
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
            try {
                val osOpened =
                    osProvider.openConnection(
                        ServerInstanceConnectionConfig(
                            baseUrl = "http://moved-gonic.local:4533",
                            credentials = ServerCredentials.Token(osToken),
                            pollIntervalSeconds = 15,
                            websocketEnabled = false,
                            persistedMachineId = "gonic:stable-persisted-1",
                        ),
                        scope,
                    )
                osOpened.adapter.checkHealth().shouldBeRight().machineIdentifier shouldBe "gonic:stable-persisted-1"
                osOpened.onClose()

                val ndOpened =
                    ndProvider.openConnection(
                        ServerInstanceConnectionConfig(
                            baseUrl = "http://moved-navidrome.local:4533",
                            credentials = ServerCredentials.Token(TestCredentials.apiKey(seed = "nd-stable")),
                            pollIntervalSeconds = 15,
                            websocketEnabled = true,
                            persistedMachineId = "navidrome:stable-persisted-2",
                        ),
                        scope,
                    )
                ndOpened.adapter.checkHealth().shouldBeRight().machineIdentifier shouldBe "navidrome:stable-persisted-2"
                ndOpened.adapter.realtimeEvents.shouldBeNull()
                ndOpened.adapter.capabilities.supportsRealtime.shouldBeFalse()
                ndOpened.adapter.imageScaling.shouldNotBeNull().scaleMode shouldBe ImageScaleMode.NATIVE_DIMENSIONS
                ndOpened.onClose()

                val ndNativeAdapter =
                    NavidromeMediaServerAdapter(
                        baseUrl = "http://moved-navidrome.local:4533",
                        credentials = ServerCredentials.UsernamePassword("alice", "pw"),
                        httpClient = createNavidromeHttpClient(engine = MockEngine { respond("", HttpStatusCode.OK) }),
                        stableMachineId = "navidrome:stable-native-3",
                    )
                ndNativeAdapter.realtimeEvents.shouldNotBeNull()
                ndNativeAdapter.capabilities.supportsRealtime.shouldBeTrue()
                ndNativeAdapter.capabilities.supportsTermination.shouldBeFalse()
                ndNativeAdapter.capabilities.historyExportMode shouldBe HistoryExportMode.NONE
                ndNativeAdapter.sessionControl.shouldBeNull()
                ndNativeAdapter.historyExport.shouldBeNull()

                // R16: persistedMachineId wins over newly-introduced upstream serverId for existing OpenSubsonic & Navidrome servers
                val upgradedOs =
                    OpenSubsonicMediaServerAdapter(
                        baseUrl = "http://music.local:4533",
                        credentials = ServerCredentials.Token(osToken),
                        httpClient =
                            createSubsonicHttpClient(
                                engine =
                                    MockEngine {
                                        respond(
                                            """{"subsonic-response":{"status":"ok","version":"1.16.1","type":"gonic",""" +
                                                """"serverVersion":"0.18.0","serverId":"gonic-new-upstream-id"}}""",
                                            headers = jsonRespHeaders(),
                                        )
                                    },
                            ),
                        stableMachineId = "gonic:legacy-persisted-id",
                    )
                upgradedOs.checkHealth().shouldBeRight().machineIdentifier shouldBe "gonic:legacy-persisted-id"

                val upgradedNd =
                    NavidromeMediaServerAdapter(
                        baseUrl = "http://navidrome.local:4533",
                        credentials = ServerCredentials.Token(TestCredentials.apiKey(seed = "nd-r16-upgrade")),
                        httpClient =
                            createNavidromeHttpClient(
                                engine =
                                    MockEngine {
                                        respond(
                                            """{"subsonic-response":{"status":"ok","version":"1.16.1","type":"navidrome",""" +
                                                """"serverVersion":"0.56.0","serverId":"nd-new-upstream-id"}}""",
                                            headers = jsonRespHeaders(),
                                        )
                                    },
                            ),
                        stableMachineId = "navidrome:legacy-persisted-id",
                    )
                upgradedNd.checkHealth().shouldBeRight().machineIdentifier shouldBe "navidrome:legacy-persisted-id"
            } finally {
                scope.cancel()
            }

            // Navidrome SSE nowPlayingCount emits SessionsInvalidated rather than forging a PlayingEvent
            val frames =
                NavidromeSseParser.parse(NavidromeSseFrame(event = "nowPlayingCount", data = """{"count":3}"""))
            frames shouldHaveSize 1
            frames.single().shouldBeInstanceOf<MediaServerEvent.SessionsInvalidated>().reason shouldBe "nowPlayingCount=3"
        }

        test("Silo events() has zero side effects while onTimelineEvent updates recent items, and Plex/Jellyfin scaling modes match") {
            val eventBus = MutableSharedFlow<MediaServerEvent>(extraBufferCapacity = 4)
            val requestedContentIds = mutableListOf<String>()
            val silo =
                SiloMediaServerAdapter(
                    config = SiloConfig(baseUrl = "http://silo.local:8080", apiKey = TestCredentials.siloApiKey(seed = "silo-se")),
                    httpClient =
                        createSiloHttpClient(
                            engine =
                                MockEngine { req ->
                                    req.url.parameters.getAll("content_ids")?.let { requestedContentIds += it }
                                    respond("""{"items":[],"page":{"has_more":false}}""", headers = jsonRespHeaders())
                                },
                        ),
                    eventSource = eventBus,
                )
            silo.imageScaling.shouldBeNull()

            // Collecting events() alone must NOT record recent timeline item IDs
            val collector = launch { silo.events().first() }
            while (eventBus.subscriptionCount.value == 0) {
                yield()
            }
            val ev = MediaServerEvent.TimelineEvent(itemId = "ep-pure", sectionId = "2", metadataState = "created")
            eventBus.tryEmit(ev)
            collector.join()

            silo.fetchRecentLibraryItems("2", start = 0, size = 10, itemType = LibraryItemType.EPISODE).shouldBeRight()
            requestedContentIds.shouldBe(emptyList())

            // Explicit onTimelineEvent records the changed item
            silo.onTimelineEvent(ev)
            silo.fetchRecentLibraryItems("2", start = 0, size = 10, itemType = LibraryItemType.EPISODE).shouldBeRight()
            requestedContentIds shouldBe listOf("ep-pure")

            val plex =
                PlexMediaServerAdapter(
                    config = PlexConfig(baseUrl = "http://plex.local:32400", token = TestCredentials.plexToken(seed = "plex-scale")),
                    httpClient = createPlexHttpClient(engine = MockEngine { respond("", HttpStatusCode.OK) }),
                )
            plex.imageScaling.shouldNotBeNull().apply {
                scaleMode shouldBe ImageScaleMode.TRANSCODE_PROXY
                supportsArbitrarySourceScaling.shouldBeTrue()
            }

            val jellyfin =
                JellyfinMediaServerAdapter(
                    config =
                        JellyfinConfig(
                            baseUrl = "http://jf.local:8096",
                            apiKey = TestCredentials.jellyfinApiKey(seed = "jf-scale"),
                        ),
                    httpClient = createJellyfinHttpClient(engine = MockEngine { respond("", HttpStatusCode.OK) }),
                )
            jellyfin.imageScaling.shouldNotBeNull().apply {
                scaleMode shouldBe ImageScaleMode.NATIVE_DIMENSIONS
                supportsArbitrarySourceScaling.shouldBeFalse()
            }
        }

        test("MediaServerHttpClient classifies HTTP status codes, timeouts, and IO errors with typed UpstreamFailureReason") {
            val origins = setOf(ServerOrigin("http", "plex.local", 80))

            fun statusReason(status: HttpStatusCode): MiruError.UpstreamUnavailable {
                val client =
                    MediaServerHttpClient(
                        provider = "plex",
                        displayName = "Plex",
                        httpClient = HttpClient(MockEngine { respond("err", status) }),
                        allowedOrigins = origins,
                    )
                return client
                    .mapStatusError(status = status, operation = "fetch artwork", notFoundResource = "Artwork")
                    .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
            }

            statusReason(HttpStatusCode.PayloadTooLarge).apply {
                reason shouldBe UpstreamFailureReason.PAYLOAD_TOO_LARGE
                httpStatusCode shouldBe 413
                isResizableFallbackCandidate.shouldBeTrue()
            }
            statusReason(HttpStatusCode.BadRequest).apply {
                reason shouldBe UpstreamFailureReason.CLIENT_ERROR
                httpStatusCode shouldBe 400
                isResizableFallbackCandidate.shouldBeTrue()
            }
            statusReason(HttpStatusCode.TooManyRequests).apply {
                reason shouldBe UpstreamFailureReason.RATE_LIMITED
                httpStatusCode shouldBe 429
                isResizableFallbackCandidate.shouldBeFalse()
            }
            statusReason(HttpStatusCode.ServiceUnavailable).apply {
                reason shouldBe UpstreamFailureReason.SERVER_ERROR
                httpStatusCode shouldBe 503
                isResizableFallbackCandidate.shouldBeFalse()
            }

            val timeoutClient =
                MediaServerHttpClient(
                    provider = "plex",
                    displayName = "Plex",
                    httpClient = HttpClient(MockEngine { throw HttpRequestTimeoutException("http://plex.local/img", 5_000L) }),
                    allowedOrigins = origins,
                )
            timeoutClient
                .executeRaw(url = "http://plex.local/img", operation = "fetch artwork")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                .apply {
                    reason shouldBe UpstreamFailureReason.TIMEOUT
                    isResizableFallbackCandidate.shouldBeFalse()
                }

            val ioClient =
                MediaServerHttpClient(
                    provider = "plex",
                    displayName = "Plex",
                    httpClient = HttpClient(MockEngine { throw IOException("reset by peer") }),
                    allowedOrigins = origins,
                )
            ioClient
                .executeRaw(url = "http://plex.local/img", operation = "fetch artwork")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.UpstreamUnavailable>()
                .apply {
                    reason shouldBe UpstreamFailureReason.NETWORK_ERROR
                    isResizableFallbackCandidate.shouldBeFalse()
                }
        }

        test("relocated PlexConfig and JellyfinConfig preserve defaults, configured checks, and secret redaction") {
            val plexToken = TestCredentials.plexToken(seed = "plex-cfg-reloc")
            val jfKey = TestCredentials.jellyfinApiKey(seed = "jf-cfg-reloc")

            val emptyPlex = PlexConfig()
            emptyPlex.isStaticConfigured.shouldBeFalse()
            PlexConfig.DEFAULT_PLEX_TV_BASE_URL shouldBe app.hononeko.miru.config.MediaServersConfig.DEFAULT_PLEX_TV_BASE_URL

            val plex = PlexConfig(baseUrl = "http://plex.local:32400", token = plexToken)
            plex.isStaticConfigured.shouldBeTrue()
            plex.toString().contains(plexToken).shouldBeFalse()
            plex.toString().contains("token=***").shouldBeTrue()

            val emptyJf = JellyfinConfig()
            emptyJf.isConfigured.shouldBeFalse()

            val jf = JellyfinConfig(baseUrl = "http://jf.local:8096", apiKey = jfKey)
            jf.isConfigured.shouldBeTrue()
            jf.toString().contains(jfKey).shouldBeFalse()
            jf.toString().contains("apiKey=***").shouldBeTrue()
        }
    })
