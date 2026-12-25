package app.hononeko.miru.analytics.http

import app.hononeko.miru.MiruJson
import app.hononeko.miru.analytics.cache.StatsCacheEndpoint
import app.hononeko.miru.analytics.cache.StatsCacheListener
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.http.auth.SESSION_COOKIE_NAME
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.createAnalyticsServices
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserPreferencesRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import java.nio.file.Files
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.StreamingRouteDeps

class TranscodeCausesRoutesTest :
    FunSpec({
        test("GET /api/v1/stats/transcode-causes, /api/v1/history filters, /api/v1/history/{id}, RBAC, and cache scope isolation") {
            val tempDir = Files.createTempDirectory("miru-transcode-causes-")
            val dbPath = tempDir.resolve("miru.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            try {
                val nowMs = 1_750_000_000_000L
                val servers = ExposedMediaServerRepository(handle)
                val users = ExposedUserRepository(handle)
                val history = ExposedPlaybackHistoryRepository(handle)
                val accounts = ExposedAuthAccountRepository(handle)
                val authConfig =
                    AuthConfig(
                        mode = AuthMode.LOCAL,
                        sessionSecret = "super-secret-session-signing-key-32-chars",
                    )
                val authService =
                    AuthService(
                        accountRepository = accounts,
                        sessionRepository = ExposedAuthSessionRepository(handle),
                        apiKeyRepository = ExposedApiKeyRepository(handle),
                        userRepository = users,
                        passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
                        authConfig = authConfig,
                        preferencesRepository = ExposedUserPreferencesRepository(handle),
                        clock = { nowMs },
                    )

                servers
                    .upsert(
                        MediaServerRecord(
                            id = "srv-1",
                            name = "Home Plex",
                            serverType = "plex",
                            machineId = "mach-1",
                            baseUrl = "http://plex:32400",
                            createdAtMs = nowMs - 10_000L,
                            updatedAtMs = nowMs - 10_000L,
                        ),
                    ).shouldBeRight()
                users
                    .upsert(
                        UserRecord(
                            id = "u-1",
                            serverId = "srv-1",
                            externalUserId = "1",
                            username = "alice",
                            displayName = "Alice",
                            createdAtMs = nowMs - 10_000L,
                            updatedAtMs = nowMs - 10_000L,
                        ),
                    ).shouldBeRight()
                users
                    .upsert(
                        UserRecord(
                            id = "u-2",
                            serverId = "srv-1",
                            externalUserId = "2",
                            username = "bob",
                            displayName = "Bob",
                            createdAtMs = nowMs - 10_000L,
                            updatedAtMs = nowMs - 10_000L,
                        ),
                    ).shouldBeRight()

                val adminSetup = authService.setupInitialAdmin("admin", "AdminPass12345!").shouldBeRight()
                authService
                    .createAccount(
                        username = "alice",
                        password = "AlicePass12345!",
                        role = MiruRole.USER,
                        linkedMediaUserIds = setOf("u-1"),
                    ).shouldBeRight()
                val userLogin = authService.login("alice", "AlicePass12345!").shouldBeRight()

                // 1. PGS burn-in + HDR + 4K->1080p transcode for Alice on Roku
                history
                    .insert(
                        PlaybackHistoryRecord(
                            id = "h-burn",
                            serverId = "srv-1",
                            userId = "u-1",
                            media = MediaMetadataRecord(ratingKey = "10", mediaType = "movie", title = "Dune", durationMs = 7_200_000L),
                            viewOffsetMs = 7_200_000L,
                            watchedDurationSec = 3_600,
                            completionPercent = 100.0,
                            isWatched = true,
                            streamTech =
                                StreamTechRecord(
                                    streamDecision = "transcode",
                                    videoDecision = "transcode",
                                    audioDecision = "transcode",
                                    hwTranscode = true,
                                    videoCodec = "hevc",
                                    transcodeVideoCodec = "h264",
                                    videoResolution = "4k",
                                    transcodeVideoResolution = "1080p",
                                    audioCodec = "truehd",
                                    transcodeAudioCodec = "aac",
                                    audioChannels = 8,
                                    transcodeAudioChannels = 2,
                                    subtitleDecision = "burn",
                                    subtitleCodec = "pgs",
                                    hdrToneMapped = true,
                                    serverTranscodeReasons = "SubtitleCodecNotSupported,VideoRangeTypeNotSupported",
                                ),
                            player = PlayerRecord(playerName = "Living Room", playerPlatform = "Roku", playerProduct = "Plex for Roku"),
                            startedAtMs = nowMs - 5_000L,
                            stoppedAtMs = nowMs - 1_000L,
                            primaryTranscodeCause = "subtitle_burn_in",
                            transcodeCauses =
                                "subtitle_burn_in,hdr_tone_mapping,resolution_or_bitrate,video_codec,audio_channels,audio_codec",
                        ),
                    ).shouldBeRight()

                // 2. Legacy pre-migration row (NULL primaryTranscodeCause/transcodeCauses) for Bob: Direct Stream remux
                history
                    .insert(
                        PlaybackHistoryRecord(
                            id = "h-remux",
                            serverId = "srv-1",
                            userId = "u-2",
                            media = MediaMetadataRecord(ratingKey = "11", mediaType = "movie", title = "Arrival", durationMs = 6_000_000L),
                            viewOffsetMs = 6_000_000L,
                            watchedDurationSec = 2_400,
                            completionPercent = 100.0,
                            isWatched = true,
                            streamTech =
                                StreamTechRecord(
                                    streamDecision = "direct_stream",
                                    videoDecision = "direct_stream",
                                    container = "mkv",
                                    transcodeContainer = "mp4",
                                ),
                            player = PlayerRecord(playerName = "Apple TV", playerPlatform = "tvOS", playerProduct = "Plex for Apple TV"),
                            startedAtMs = nowMs - 4_000L,
                            stoppedAtMs = nowMs - 500L,
                            primaryTranscodeCause = null,
                            transcodeCauses = null,
                        ),
                    ).shouldBeRight()

                val cache = StatsResultCache()
                val cacheEvents = mutableListOf<Pair<StatsCacheEndpoint<*>, Boolean>>()
                cache.listener = StatsCacheListener { ep, hit -> cacheEvents += ep to hit }

                val analyticsServices =
                    createAnalyticsServices(
                        playbackHistoryRepository = history,
                        userRepository = users,
                        clock = { nowMs },
                        mediaServerRepository = servers,
                        accountRepository = accounts,
                        statsCache = cache,
                    )
                val appConfig =
                    AppConfig(
                        server = ServerConfig(host = "127.0.0.1", port = 8080),
                        database = DatabaseConfig.Sqlite(dbPath),
                        session = SessionConfig(),
                        auth = authConfig,
                    )

                testApplication {
                    application {
                        miruModule(
                            config = appConfig,
                            auth = AuthRouteDeps(authService = authService),
                            streaming = StreamingRouteDeps(analyticsServices = analyticsServices),
                        )
                    }

                    // 0. Unauthenticated returns 401
                    client.get("/api/v1/stats/transcode-causes").status shouldBe HttpStatusCode.Unauthorized

                    // 1. Video transcode scope (default)
                    val videoRes =
                        client.get("/api/v1/stats/transcode-causes?range=30d") {
                            cookie(SESSION_COOKIE_NAME, adminSetup.signedToken)
                        }
                    videoRes.status shouldBe HttpStatusCode.OK
                    val videoBody = MiruJson.decodeFromString<TranscodeCausesStatsResponse>(videoRes.bodyAsText())
                    videoBody.scope shouldBe "video_transcode"
                    videoBody.totalPlays shouldBe 2L
                    videoBody.analyzedPlays shouldBe 1L
                    videoBody.lightweightConversionPlays shouldBe 1L
                    videoBody.causes.map { it.cause } shouldContainExactly listOf("subtitle_burn_in")

                    // 2. Cache hit on identical request, miss on different scope (no collision)
                    val videoResCached =
                        client.get("/api/v1/stats/transcode-causes?range=30d") {
                            cookie(SESSION_COOKIE_NAME, adminSetup.signedToken)
                        }
                    videoResCached.status shouldBe HttpStatusCode.OK
                    val allRes =
                        client.get("/api/v1/stats/transcode-causes?range=30d&scope=all_conversions") {
                            cookie(SESSION_COOKIE_NAME, adminSetup.signedToken)
                        }
                    allRes.status shouldBe HttpStatusCode.OK
                    val allBody = MiruJson.decodeFromString<TranscodeCausesStatsResponse>(allRes.bodyAsText())
                    allBody.scope shouldBe "all_conversions"
                    allBody.analyzedPlays shouldBe 2L
                    allBody.causes.map { it.cause } shouldContainExactly listOf("subtitle_burn_in", "container_remux")
                    cacheEvents shouldContainExactly
                        listOf(
                            StatsCacheEndpoint.TranscodeCauses to false,
                            StatsCacheEndpoint.TranscodeCauses to true,
                            StatsCacheEndpoint.TranscodeCauses to false,
                        )

                    // 3. Invalid scope returns 400 Problem Details
                    client
                        .get("/api/v1/stats/transcode-causes?scope=bogus") {
                            cookie(SESSION_COOKIE_NAME, adminSetup.signedToken)
                        }.status shouldBe HttpStatusCode.BadRequest

                    // 4. USER RBAC scoping only sees Alice (u-1)
                    val userScopedRes =
                        client.get("/api/v1/stats/transcode-causes?scope=all_conversions") {
                            cookie(SESSION_COOKIE_NAME, userLogin.signedToken)
                        }
                    userScopedRes.status shouldBe HttpStatusCode.OK
                    val userScopedBody = MiruJson.decodeFromString<TranscodeCausesStatsResponse>(userScopedRes.bodyAsText())
                    userScopedBody.totalPlays shouldBe 1L
                    userScopedBody.analyzedPlays shouldBe 1L

                    // 5. History drill-down by transcodeCause (persisted + legacy NULL fallback), player, platform
                    val burnHistoryRes =
                        client.get("/api/v1/history?transcodeCause=subtitle_burn_in&player=Plex+for+Roku&platform=Roku") {
                            cookie(SESSION_COOKIE_NAME, adminSetup.signedToken)
                        }
                    burnHistoryRes.status shouldBe HttpStatusCode.OK
                    val burnHistory = MiruJson.decodeFromString<HistoryListResponse>(burnHistoryRes.bodyAsText())
                    burnHistory.items shouldHaveSize 1
                    burnHistory.items.single().id shouldBe "h-burn"
                    burnHistory.items.single().primaryTranscodeCause shouldBe "subtitle_burn_in"

                    val legacyRemuxRes =
                        client.get("/api/v1/history?transcodeCause=container_remux") {
                            cookie(SESSION_COOKIE_NAME, adminSetup.signedToken)
                        }
                    legacyRemuxRes.status shouldBe HttpStatusCode.OK
                    val legacyRemux = MiruJson.decodeFromString<HistoryListResponse>(legacyRemuxRes.bodyAsText())
                    legacyRemux.items shouldHaveSize 1
                    legacyRemux.items.single().id shouldBe "h-remux"
                    legacyRemux.items.single().primaryTranscodeCause shouldBe "container_remux"

                    client
                        .get("/api/v1/history?transcodeCause=not_a_cause") {
                            cookie(SESSION_COOKIE_NAME, adminSetup.signedToken)
                        }.status shouldBe HttpStatusCode.BadRequest

                    // 5b. Multi-value repeated query params (OR within facet, AND across facets, RBAC & count caps)
                    val hwDecisionRes =
                        client.get("/api/v1/history?decision=hw_transcode") {
                            cookie(SESSION_COOKIE_NAME, adminSetup.signedToken)
                        }
                    hwDecisionRes.status shouldBe HttpStatusCode.OK
                    MiruJson
                        .decodeFromString<HistoryListResponse>(hwDecisionRes.bodyAsText())
                        .items
                        .map { it.id } shouldContainExactly listOf("h-burn")

                    val swDecisionRes =
                        client.get("/api/v1/history?decision=sw_transcode") {
                            cookie(SESSION_COOKIE_NAME, adminSetup.signedToken)
                        }
                    swDecisionRes.status shouldBe HttpStatusCode.OK
                    MiruJson
                        .decodeFromString<HistoryListResponse>(swDecisionRes.bodyAsText())
                        .items shouldHaveSize 0

                    val multiDecisionRes =
                        client.get("/api/v1/history?decision=direct_stream&decision=transcode") {
                            cookie(SESSION_COOKIE_NAME, adminSetup.signedToken)
                        }
                    multiDecisionRes.status shouldBe HttpStatusCode.OK
                    MiruJson
                        .decodeFromString<HistoryListResponse>(multiDecisionRes.bodyAsText())
                        .items
                        .map { it.id }
                        .toSet() shouldBe setOf("h-burn", "h-remux")

                    val multiPostFilterRes =
                        client.get(
                            "/api/v1/history?transcodeCause=subtitle_burn_in&transcodeCause=container_remux" +
                                "&player=plex+for+roku&player=Plex+for+Apple+TV&platform=roku&platform=tvos" +
                                "&userId=u-1&userId=u-2&mediaType=movie&mediaType=episode",
                        ) {
                            cookie(SESSION_COOKIE_NAME, adminSetup.signedToken)
                        }
                    multiPostFilterRes.status shouldBe HttpStatusCode.OK
                    MiruJson
                        .decodeFromString<HistoryListResponse>(multiPostFilterRes.bodyAsText())
                        .items
                        .map { it.id }
                        .toSet() shouldBe setOf("h-burn", "h-remux")

                    // Non-admin mixing own + another userId must fail closed with 403
                    client
                        .get("/api/v1/history?userId=u-1&userId=u-2") {
                            cookie(SESSION_COOKIE_NAME, userLogin.signedToken)
                        }.status shouldBe HttpStatusCode.Forbidden

                    // Invalid value among valid multi-values returns 400
                    client
                        .get("/api/v1/history?decision=transcode&decision=bogus") {
                            cookie(SESSION_COOKIE_NAME, adminSetup.signedToken)
                        }.status shouldBe HttpStatusCode.BadRequest

                    // Exceeding the 50-value per-facet cap returns 400; exactly 50 succeeds
                    val fiftyPlayers = (1..50).joinToString("&") { "player=Player$it" }
                    client
                        .get("/api/v1/history?$fiftyPlayers") {
                            cookie(SESSION_COOKIE_NAME, adminSetup.signedToken)
                        }.status shouldBe HttpStatusCode.OK
                    val fiftyOnePlayers = (1..51).joinToString("&") { "player=Player$it" }
                    client
                        .get("/api/v1/history?$fiftyOnePlayers") {
                            cookie(SESSION_COOKIE_NAME, adminSetup.signedToken)
                        }.status shouldBe HttpStatusCode.BadRequest
                    val fiftyOneDecisions = (1..51).joinToString("&") { "decision=transcode" }
                    client
                        .get("/api/v1/history?$fiftyOneDecisions") {
                            cookie(SESSION_COOKIE_NAME, adminSetup.signedToken)
                        }.status shouldBe HttpStatusCode.BadRequest

                    // 6. Expanded GET /api/v1/history/{id}
                    val detailRes =
                        client.get("/api/v1/history/h-burn") {
                            cookie(SESSION_COOKIE_NAME, adminSetup.signedToken)
                        }
                    detailRes.status shouldBe HttpStatusCode.OK
                    val detail = MiruJson.decodeFromString<HistoryDetailResponse>(detailRes.bodyAsText())
                    detail.streamTech.subtitleCodec shouldBe "pgs"
                    detail.streamTech.transcodeVideoResolution shouldBe "1080p"
                    detail.streamTech.audioChannels shouldBe 8
                    detail.streamTech.transcodeAudioChannels shouldBe 2
                    detail.streamTech.hdrToneMapped shouldBe true
                    detail.streamTech.transcodeReasons shouldContainExactly
                        listOf("SubtitleCodecNotSupported", "VideoRangeTypeNotSupported")
                    detail.streamTech.primaryTranscodeCause shouldBe "subtitle_burn_in"
                    detail.streamTech.transcodeCauses shouldContainExactly
                        listOf(
                            "subtitle_burn_in",
                            "hdr_tone_mapping",
                            "resolution_or_bitrate",
                            "video_codec",
                            "audio_channels",
                            "audio_codec",
                        )

                    // 7. GET /api/v1/stats/clients retains transcodeReasons for /api/v1 compatibility
                    val clientsRes =
                        client.get("/api/v1/stats/clients?range=30d") {
                            cookie(SESSION_COOKIE_NAME, adminSetup.signedToken)
                        }
                    clientsRes.status shouldBe HttpStatusCode.OK
                    val clientsBody = MiruJson.decodeFromString<ClientStatsResponse>(clientsRes.bodyAsText())
                    clientsBody.transcodeReasons.isNotEmpty() shouldBe true
                }
            } finally {
                handle.close()
                tempDir.toFile().deleteRecursively()
            }
        }
    })
