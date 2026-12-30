package app.hononeko.miru.http

import app.hononeko.miru.MiruJson
import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.adapter.plex.PlexFixtures
import app.hononeko.miru.adapter.plex.PlexMediaServerAdapter
import app.hononeko.miru.adapter.plex.PlexMediaServerProvider
import app.hononeko.miru.adapter.plex.createPlexHttpClient
import app.hononeko.miru.adapter.silo.SiloConfig
import app.hononeko.miru.adapter.silo.SiloMediaServerAdapter
import app.hononeko.miru.adapter.silo.SiloMediaServerProvider
import app.hononeko.miru.adapter.silo.createSiloHttpClient
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.http.auth.SESSION_COOKIE_NAME
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.adapter.plex.PlexConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.LibrarySnapshotRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserLibraryAccessRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryExclusionRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.service.MediaDetailsService
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.http.headersOf
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.jsonObject
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import app.hononeko.miru.domain.error.ProblemDetails
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.MediaRouteDeps

private const val PLEX_SECRET_URL = "http://plex-internal.secret:32400"
private const val PLEX_SECRET_TOKEN = "plex-secret-token-should-never-leak"
private val FIXED_NOW_MS = Instant.parse("2026-04-15T12:00:00Z").toEpochMilli()

private class MediaDetailsHarness(
    val tempDir: Path,
    val dbHandle: DatabaseHandle,
    val serverRepo: ExposedMediaServerRepository,
    val libraryRepo: ExposedLibraryRepository,
    val userRepo: ExposedUserRepository,
    val historyRepo: ExposedPlaybackHistoryRepository,
    val authService: AuthService,
    val mediaDetailsService: MediaDetailsService,
    val appConfig: AppConfig,
) : AutoCloseable {
    override fun close() {
        dbHandle.close()
        tempDir.toFile().deleteRecursively()
    }
}

private fun createHarness(
    authMode: AuthMode = AuthMode.LOCAL,
    plexHandler: suspend MockRequestHandleScope.(String) -> io.ktor.client.request.HttpResponseData = { path ->
        val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
        when (path) {
            "/library/metadata/12345" -> respond(PlexFixtures.movieMetadataDetailsJson, HttpStatusCode.OK, jsonHeaders)
            "/library/metadata/54321" -> respond(PlexFixtures.episodeMetadataDetailsJson, HttpStatusCode.OK, jsonHeaders)
            "/library/metadata/54300" -> respond(PlexFixtures.seasonMetadataDetailsJson, HttpStatusCode.OK, jsonHeaders)
            "/library/metadata/54000" -> respond(PlexFixtures.showMetadataDetailsJson, HttpStatusCode.OK, jsonHeaders)
            else -> respond("missing", HttpStatusCode.NotFound)
        }
    },
): MediaDetailsHarness {
    val dir = Files.createTempDirectory("miru-media-details-routes-")
    val dbPath = dir.resolve("miru-media-details.db").toString()
    val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
    val userRepo = ExposedUserRepository(handle)
    val historyRepo = ExposedPlaybackHistoryRepository(handle)
    val libraryRepo = ExposedLibraryRepository(handle)
    val authConfig =
        AuthConfig(
            mode = authMode,
            sessionSecret = "super-secret-session-signing-key-32-chars",
        )
    val accountRepo = ExposedAuthAccountRepository(handle)
    val authService =
        AuthService(
            accountRepository = accountRepo,
            sessionRepository = ExposedAuthSessionRepository(handle),
            apiKeyRepository = ExposedApiKeyRepository(handle),
            userRepository = userRepo,
            passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
            authConfig = authConfig,
            clock = { FIXED_NOW_MS },
        )
    val plexConfig = PlexConfig(baseUrl = PLEX_SECRET_URL, token = PLEX_SECRET_TOKEN)
    val adapter =
        PlexMediaServerAdapter(
            config = plexConfig,
            httpClient =
                createPlexHttpClient(
                    engine =
                        MockEngine { req ->
                            plexHandler(req.url.encodedPath)
                        },
                ),
        )
    val mediaDetailsService =
        MediaDetailsService(
            mediaServerAdapter = adapter,
            playbackHistoryRepository = historyRepo,
            libraryRepository = libraryRepo,
            mediaServerRepository = ExposedMediaServerRepository(handle),
            userRepository = userRepo,
            authAccountRepository = accountRepo,
            featurePolicy = MediaFeaturePolicy.ALL_ENABLED,
        )
    val appConfig =
        AppConfig(
            server = ServerConfig(host = "127.0.0.1", port = 8080),
            database = DatabaseConfig.Sqlite(dbPath),
            session = SessionConfig(),
            auth = authConfig,
        )
    return MediaDetailsHarness(
        tempDir = dir,
        dbHandle = handle,
        serverRepo = ExposedMediaServerRepository(handle),
        libraryRepo = libraryRepo,
        userRepo = userRepo,
        historyRepo = historyRepo,
        authService = authService,
        mediaDetailsService = mediaDetailsService,
        appConfig = appConfig,
    )
}

private fun ApplicationTestBuilder.setupApp(harness: MediaDetailsHarness) {
    application {
        miruModule(
            config = harness.appConfig,
            auth = AuthRouteDeps(authService = harness.authService),
            media = MediaRouteDeps(mediaDetailsService = harness.mediaDetailsService),
        )
    }
}

private suspend fun seedMediaHistory(harness: MediaDetailsHarness) {
    seedUsersAndServer(harness)
    val records =
        listOf(
            historyItem(
                id = "play-mov-1",
                userId = "u-alice",
                ratingKey = "12345",
                mediaType = "movie",
                title = "Spirited Away",
                year = 2001,
                durationMs = 7_500_000L,
                watchedDurationSec = 7_500,
                completionPercent = 100.0,
                streamDecision = "direct_play",
                startedAtMs = 10_000L,
                stoppedAtMs = 20_000L,
            ),
            historyItem(
                id = "play-ep-1",
                userId = "u-alice",
                ratingKey = "54321",
                mediaType = "episode",
                title = "Ozymandias",
                parentTitle = "Season 5",
                grandparentTitle = "Breaking Bad",
                parentIndex = 5,
                mediaIndex = 14,
                year = 2013,
                durationMs = 2_880_000L,
                watchedDurationSec = 2_880,
                completionPercent = 100.0,
                streamDecision = "direct_play",
                startedAtMs = 30_000L,
                stoppedAtMs = 40_000L,
            ),
            historyItem(
                id = "play-ep-2",
                userId = "u-bob",
                ratingKey = "54321",
                mediaType = "episode",
                title = "Ozymandias",
                parentTitle = "Season 5",
                grandparentTitle = "Breaking Bad",
                parentIndex = 5,
                mediaIndex = 14,
                year = 2013,
                durationMs = 2_880_000L,
                watchedDurationSec = 1_440,
                completionPercent = 50.0,
                streamDecision = "transcode",
                startedAtMs = 50_000L,
                stoppedAtMs = 60_000L,
            ),
            historyItem(
                id = "play-ep-other",
                userId = "u-bob",
                ratingKey = "54322",
                mediaType = "episode",
                title = "Felina",
                parentTitle = "Season 5",
                grandparentTitle = "Breaking Bad",
                parentIndex = 5,
                mediaIndex = 16,
                year = 2013,
                durationMs = 3_300_000L,
                watchedDurationSec = 3_300,
                completionPercent = 100.0,
                streamDecision = "direct_stream",
                startedAtMs = 70_000L,
                stoppedAtMs = 80_000L,
            ),
        )
    records.forEach { harness.historyRepo.insert(it).shouldBeRight() }
}

private suspend fun seedUsersAndServer(harness: MediaDetailsHarness) {
    harness.serverRepo
        .upsert(
            MediaServerRecord(
                id = "srv-1",
                name = "Main Plex",
                serverType = "PLEX",
                machineId = "mach-1",
                baseUrl = PLEX_SECRET_URL,
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        ).shouldBeRight()
    harness.userRepo
        .upsert(
            UserRecord(
                id = "u-alice",
                serverId = "srv-1",
                externalUserId = "101",
                username = "alice",
                displayName = "Alice",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        ).shouldBeRight()
    harness.userRepo
        .upsert(
            UserRecord(
                id = "u-bob",
                serverId = "srv-1",
                externalUserId = "102",
                username = "bob",
                displayName = "Bob",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        ).shouldBeRight()
}

@Suppress("LongParameterList")
private fun historyItem(
    id: String,
    userId: String,
    ratingKey: String,
    mediaType: String,
    title: String,
    parentTitle: String? = null,
    grandparentTitle: String? = null,
    parentIndex: Int? = null,
    mediaIndex: Int? = null,
    year: Int? = null,
    librarySectionKey: String? = null,
    durationMs: Long,
    watchedDurationSec: Int,
    completionPercent: Double,
    streamDecision: String,
    startedAtMs: Long,
    stoppedAtMs: Long,
): PlaybackHistoryRecord =
    PlaybackHistoryRecord(
        id = id,
        serverId = "srv-1",
        userId = userId,
        media =
            MediaMetadataRecord(
                ratingKey = ratingKey,
                mediaType = mediaType,
                title = title,
                parentTitle = parentTitle,
                grandparentTitle = grandparentTitle,
                parentIndex = parentIndex,
                mediaIndex = mediaIndex,
                year = year,
                librarySectionKey = librarySectionKey,
                durationMs = durationMs,
            ),
        viewOffsetMs = durationMs,
        watchedDurationSec = watchedDurationSec,
        completionPercent = completionPercent,
        isWatched = completionPercent >= 90.0,
        streamTech = StreamTechRecord(streamDecision = streamDecision),
        player = PlayerRecord(playerName = "Apple TV"),
        startedAtMs = startedAtMs,
        stoppedAtMs = stoppedAtMs,
    )

class MediaDetailsRoutesTest :
    FunSpec({
        test("GET /api/v1/media/{ratingKey} requires authentication when auth mode is LOCAL") {
            createHarness().use { harness ->
                testApplication {
                    setupApp(harness)
                    val response = client.get("/api/v1/media/12345")
                    response.status shouldBe HttpStatusCode.Unauthorized
                    response.contentType()?.withoutParameters() shouldBe ContentType.Application.ProblemJson
                }
            }
        }

        test("returns movie, episode with series+season, season, and show details using only proxied artwork URLs") {
            createHarness().use { harness ->
                val admin = harness.authService.setupInitialAdmin("admin", "Admin-strong-password-123").shouldBeRight()
                seedMediaHistory(harness)

                testApplication {
                    setupApp(harness)

                    val movieBody =
                        client
                            .get("/api/v1/media/12345") {
                                cookie(SESSION_COOKIE_NAME, admin.signedToken)
                            }.also { it.status shouldBe HttpStatusCode.OK }
                            .bodyAsText()
                    movieBody shouldNotContain PLEX_SECRET_URL
                    movieBody shouldNotContain PLEX_SECRET_TOKEN
                    movieBody shouldNotContain "/library/metadata/12345/thumb/1700000000"
                    movieBody shouldNotContain "/library/metadata/12345/art/1700000000"

                    val movie = MiruJson.decodeFromString<MediaDetailsResponse>(movieBody)
                    movie.ratingKey shouldBe "12345"
                    movie.mediaType shouldBe "movie"
                    movie.title shouldBe "Spirited Away"
                    movie.librarySectionKey shouldBe "1"
                    movie.thumbUrl shouldBe "/api/v1/media/12345/thumb?v=${shortArtworkVersionHash("1700000000")}"
                    movie.artUrl shouldBe "/api/v1/media/12345/art?v=${shortArtworkVersionHash("1700000000")}"
                    movie.addedAtMs shouldBe 1_700_000_000_000L
                    movie.series.shouldBeNull()
                    movie.season.shouldBeNull()
                    movie.seriesPlaySummary.shouldBeNull()
                    movie.technical.shouldNotBeNull().videoProfile shouldBe "high"
                    movie.playSummary.totalPlays shouldBe 1L
                    movie.playSummary.lastWatchedUsername shouldBe "Alice"
                    movie.playSummary.averageCompletionPercent shouldBe 100.0
                    movie.playSummary.directPlay shouldBe 1L
                    movie.playSummary.directStream shouldBe 0L
                    movie.playSummary.transcode shouldBe 0L

                    val episodeBody =
                        client
                            .get("/api/v1/media/54321") {
                                cookie(SESSION_COOKIE_NAME, admin.signedToken)
                            }.also { it.status shouldBe HttpStatusCode.OK }
                            .bodyAsText()
                    episodeBody shouldNotContain PLEX_SECRET_URL
                    episodeBody shouldNotContain PLEX_SECRET_TOKEN

                    val episode = MiruJson.decodeFromString<MediaDetailsResponse>(episodeBody)
                    episode.ratingKey shouldBe "54321"
                    episode.mediaType shouldBe "episode"
                    episode.parentIndex shouldBe 5
                    episode.mediaIndex shouldBe 14
                    episode.thumbUrl shouldBe "/api/v1/media/54321/thumb?v=${shortArtworkVersionHash("1700000100")}"
                    // An episode's art is its show's (/library/metadata/54000/art/...), so the URL names the show.
                    episode.artUrl shouldBe "/api/v1/media/54000/art?v=${shortArtworkVersionHash("1700000010")}"
                    episode.series.shouldNotBeNull().let { s ->
                        s.ratingKey shouldBe "54000"
                        s.title shouldBe "Breaking Bad"
                        s.seasonCount shouldBe 5
                        s.episodeCount shouldBe 62
                        s.thumbUrl shouldBe "/api/v1/media/54000/thumb"
                    }
                    episode.season.shouldNotBeNull().let { sn ->
                        sn.ratingKey shouldBe "54300"
                        sn.title shouldBe "Season 5"
                        sn.seasonIndex shouldBe 5
                        sn.episodeCount shouldBe 16
                        sn.currentEpisodeIndex shouldBe 14
                        sn.thumbUrl shouldBe "/api/v1/media/54300/thumb"
                    }
                    episode.playSummary.totalPlays shouldBe 2L
                    episode.playSummary.uniqueUsers shouldBe 2
                    episode.playSummary.transcode shouldBe 1L
                    episode.playSummary.swTranscode shouldBe 1L
                    episode.playSummary.hwTranscode shouldBe 0L
                    episode.playSummary.audioTranscode shouldBe 0L
                    episode.seriesPlaySummary.shouldNotBeNull().let { ss ->
                        ss.totalPlays shouldBe 3L
                        ss.uniqueUsers shouldBe 2
                        ss.lastWatchedUsername shouldBe "Bob"
                    }

                    val show =
                        MiruJson.decodeFromString<MediaDetailsResponse>(
                            client
                                .get("/api/v1/media/54000") {
                                    cookie(SESSION_COOKIE_NAME, admin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    show.mediaType shouldBe "show"
                    show.series.shouldNotBeNull().seasonCount shouldBe 5
                    show.season.shouldBeNull()
                    show.playSummary.totalPlays shouldBe 3L
                    show.playSummary.uniqueUsers shouldBe 2
                    show.playSummary.lastWatchedUsername shouldBe "Bob"
                    show.seriesPlaySummary.shouldNotBeNull().totalPlays shouldBe 3L
                }
            }
        }

        test("enforces USER library-section access control and RBAC scoping on playSummary and seriesPlaySummary") {
            var plexCallCount = 0
            createHarness(
                plexHandler = { path ->
                    plexCallCount += 1
                    val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    when (path) {
                        "/library/metadata/12345" -> respond(PlexFixtures.movieMetadataDetailsJson, HttpStatusCode.OK, jsonHeaders)
                        "/library/metadata/54321" -> respond(PlexFixtures.episodeMetadataDetailsJson, HttpStatusCode.OK, jsonHeaders)
                        "/library/metadata/54300" -> respond(PlexFixtures.seasonMetadataDetailsJson, HttpStatusCode.OK, jsonHeaders)
                        "/library/metadata/54000" -> respond(PlexFixtures.showMetadataDetailsJson, HttpStatusCode.OK, jsonHeaders)
                        else -> respond("missing", HttpStatusCode.NotFound)
                    }
                },
            ).use { harness ->
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-strong-password-123").shouldBeRight()
                seedMediaHistory(harness)
                // Alice (externalUserId 101) has access only to TV Shows section "2", NOT Movies section "1".
                harness.libraryRepo
                    .replaceUserLibraryAccess(
                        serverId = "srv-1",
                        records =
                            listOf(
                                UserLibraryAccessRecord(
                                    serverId = "srv-1",
                                    externalUserId = "101",
                                    allLibraries = false,
                                    sectionKeys = setOf("2"),
                                    updatedAtMs = 1_000L,
                                ),
                            ),
                    ).shouldBeRight()

                val aliceAccount =
                    harness.authService
                        .createAccount(
                            username = "alice-user",
                            password = "Alice-strong-password-123",
                            role = MiruRole.USER,
                            linkedMediaUserIds = setOf("u-alice"),
                            displayName = "Alice Liddell",
                        ).shouldBeRight()
                val aliceLogin = harness.authService.login(aliceAccount.account.username, "Alice-strong-password-123").shouldBeRight()

                val unlinkedAccount =
                    harness.authService
                        .createAccount(
                            username = "unlinked-user",
                            password = "Unlinked-strong-password-123",
                            role = MiruRole.USER,
                            linkedMediaUserIds = emptySet(),
                        ).shouldBeRight()
                val unlinkedLogin =
                    harness.authService.login(unlinkedAccount.account.username, "Unlinked-strong-password-123").shouldBeRight()

                testApplication {
                    setupApp(harness)

                    // ADMIN access remains unrestricted across all library sections
                    client
                        .get("/api/v1/media/12345") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.OK

                    // Alice can fetch episode 54321 and show 54000 in shared section "2" with scoped play summary
                    val aliceEp =
                        MiruJson.decodeFromString<MediaDetailsResponse>(
                            client
                                .get("/api/v1/media/54321") {
                                    cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    aliceEp.playSummary.totalPlays shouldBe 1L
                    aliceEp.playSummary.uniqueUsers shouldBe 1
                    // Named by her account's name, as everywhere else in Miru
                    aliceEp.playSummary.lastWatchedUsername shouldBe "Alice Liddell"
                    aliceEp.seriesPlaySummary.shouldNotBeNull().totalPlays shouldBe 1L

                    val aliceShow =
                        MiruJson.decodeFromString<MediaDetailsResponse>(
                            client
                                .get("/api/v1/media/54000") {
                                    cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    aliceShow.playSummary.totalPlays shouldBe 1L

                    // Alice is forbidden from unshared section "1" movie 12345
                    val aliceForbidden =
                        client.get("/api/v1/media/12345") {
                            cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                        }
                    aliceForbidden.status shouldBe HttpStatusCode.Forbidden
                    aliceForbidden.contentType()?.withoutParameters() shouldBe ContentType.Application.ProblemJson

                    // Unlinked USER fails closed with 403 Forbidden without making any Plex requests
                    val callsBeforeUnlinked = plexCallCount
                    client
                        .get("/api/v1/media/54321") {
                            cookie(SESSION_COOKIE_NAME, unlinkedLogin.signedToken)
                        }.status shouldBe HttpStatusCode.Forbidden
                    client
                        .get("/api/v1/media/12345") {
                            cookie(SESSION_COOKIE_NAME, unlinkedLogin.signedToken)
                        }.status shouldBe HttpStatusCode.Forbidden
                    plexCallCount shouldBe callsBeforeUnlinked
                }
            }
        }

        test("returns 400 for invalid ratingKey, 404 for missing media, and 502 without leaking secrets") {
            createHarness(
                plexHandler = { path ->
                    when (path) {
                        "/library/metadata/upstream-fail" ->
                            respond("upstream failed with $PLEX_SECRET_TOKEN", HttpStatusCode.InternalServerError)
                        else -> respond("missing", HttpStatusCode.NotFound)
                    }
                },
            ).use { harness ->
                val admin = harness.authService.setupInitialAdmin("admin", "Admin-strong-password-123").shouldBeRight()

                testApplication {
                    setupApp(harness)

                    val badResp =
                        client.get("/api/v1/media/invalid!key") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                        }
                    badResp.status shouldBe HttpStatusCode.BadRequest
                    badResp.contentType()?.withoutParameters() shouldBe ContentType.Application.ProblemJson
                    val badProblem = MiruJson.decodeFromString<ProblemDetails>(badResp.bodyAsText())
                    badProblem.errors.shouldNotBeNull() shouldContainKey "ratingKey"

                    val missingResp =
                        client.get("/api/v1/media/999999") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                        }
                    missingResp.status shouldBe HttpStatusCode.NotFound
                    missingResp.contentType()?.withoutParameters() shouldBe ContentType.Application.ProblemJson

                    val failResp =
                        client.get("/api/v1/media/upstream-fail") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                        }
                    failResp.status shouldBe HttpStatusCode.BadGateway
                    val failBody = failResp.bodyAsText()
                    failBody shouldNotContain PLEX_SECRET_TOKEN
                    failBody shouldNotContain PLEX_SECRET_URL
                }
            }
        }

        test("computes MediaDetailsResponse.externalUrl for Plex (self-hosted and app.plex.tv) without leaking machineId or baseUrl") {
            createHarness().use { harness ->
                val admin = harness.authService.setupInitialAdmin("admin", "Admin-strong-password-123").shouldBeRight()
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-plex",
                            name = "Main Plex",
                            serverType = "plex",
                            machineId = "mach-plex-1",
                            baseUrl = PLEX_SECRET_URL,
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                            externalUrl = "https://plex.example.com",
                        ),
                    ).shouldBeRight()

                val plexAdapter =
                    PlexMediaServerAdapter(
                        config = PlexConfig(baseUrl = PLEX_SECRET_URL, token = PLEX_SECRET_TOKEN),
                        httpClient =
                            createPlexHttpClient(
                                engine =
                                    MockEngine { req ->
                                        val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                                        when (req.url.encodedPath) {
                                            "/library/metadata/12345" ->
                                                respond(PlexFixtures.movieMetadataDetailsJson, HttpStatusCode.OK, jsonHeaders)
                                            else -> respond("missing", HttpStatusCode.NotFound)
                                        }
                                    },
                            ),
                    )
                val serviceWithRepo =
                    MediaDetailsService(
                        adapterResolver =
                            ServerAdapterResolver.single(
                                adapter = plexAdapter,
                                serverId = "srv-plex",
                                provider = PlexMediaServerProvider(),
                            ),
                        playbackHistoryRepository = harness.historyRepo,
                        libraryRepository = harness.libraryRepo,
                        mediaServerRepository = harness.serverRepo,
                        userRepository = harness.userRepo,
                    )

                testApplication {
                    application {
                        miruModule(
                            config = harness.appConfig,
                            auth = AuthRouteDeps(authService = harness.authService),
                            media = MediaRouteDeps(mediaDetailsService = serviceWithRepo),
                        )
                    }

                    val selfHostedBody =
                        client
                            .get("/api/v1/media/12345") { cookie(SESSION_COOKIE_NAME, admin.signedToken) }
                            .also { it.status shouldBe HttpStatusCode.OK }
                            .bodyAsText()
                    selfHostedBody shouldNotContain PLEX_SECRET_URL
                    val selfHostedJson = MiruJson.parseToJsonElement(selfHostedBody).jsonObject
                    selfHostedJson.containsKey("machineId") shouldBe false
                    val selfHosted = MiruJson.decodeFromString<MediaDetailsResponse>(selfHostedBody)
                    selfHosted.externalUrl shouldBe
                        "https://plex.example.com/web/index.html#!/server/mach-plex-1/details?key=%2Flibrary%2Fmetadata%2F12345"

                    harness.serverRepo.updateExternalUrl("srv-plex", "https://app.plex.tv", 2_000L).shouldBeRight()
                    val plexTvResp =
                        MiruJson.decodeFromString<MediaDetailsResponse>(
                            client
                                .get("/api/v1/media/12345") { cookie(SESSION_COOKIE_NAME, admin.signedToken) }
                                .also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    plexTvResp.externalUrl shouldBe
                        "https://app.plex.tv/desktop/#!/server/mach-plex-1/details?key=%2Flibrary%2Fmetadata%2F12345"

                    harness.serverRepo.updateExternalUrl("srv-plex", null, 3_000L).shouldBeRight()
                    val clearedBody =
                        client
                            .get("/api/v1/media/12345") { cookie(SESSION_COOKIE_NAME, admin.signedToken) }
                            .also { it.status shouldBe HttpStatusCode.OK }
                            .bodyAsText()
                    MiruJson.parseToJsonElement(clearedBody).jsonObject.containsKey("externalUrl") shouldBe false
                }
            }
        }

        test("falls back to archived history on upstream 404, respecting RBAC and not hiding transient errors") {
            createHarness(
                plexHandler = { path ->
                    when (path) {
                        "/library/metadata/del-ep-upstream-500" ->
                            respond("upstream failure", HttpStatusCode.InternalServerError)
                        "/library/metadata/del-ep-upstream-401" ->
                            respond("unauthorized", HttpStatusCode.Unauthorized)
                        else -> respond("missing", HttpStatusCode.NotFound)
                    }
                },
            ).use { harness ->
                val admin = harness.authService.setupInitialAdmin("admin", "Admin-strong-password-123").shouldBeRight()
                seedUsersAndServer(harness)
                harness.libraryRepo
                    .upsertSection(
                        LibrarySectionRecord(
                            serverId = "srv-1",
                            sectionKey = "1",
                            title = "Movies",
                            sectionType = "movie",
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.libraryRepo
                    .upsertSection(
                        LibrarySectionRecord(
                            serverId = "srv-1",
                            sectionKey = "2",
                            title = "TV Shows",
                            sectionType = "show",
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.libraryRepo
                    .replaceUserLibraryAccess(
                        serverId = "srv-1",
                        records =
                            listOf(
                                UserLibraryAccessRecord(
                                    serverId = "srv-1",
                                    externalUserId = "101",
                                    allLibraries = false,
                                    sectionKeys = setOf("2"),
                                    updatedAtMs = 1_000L,
                                ),
                            ),
                    ).shouldBeRight()

                listOf(
                    historyItem(
                        id = "h-del-mov",
                        userId = "u-alice",
                        ratingKey = "del-mov-1",
                        mediaType = "movie",
                        title = "Archived Movie",
                        year = 1999,
                        librarySectionKey = "1",
                        durationMs = 6_000_000L,
                        watchedDurationSec = 5_800,
                        completionPercent = 96.0,
                        streamDecision = "direct_play",
                        startedAtMs = 10_000L,
                        stoppedAtMs = 20_000L,
                    ),
                    historyItem(
                        id = "h-del-ep-alice",
                        userId = "u-alice",
                        ratingKey = "del-ep-1",
                        mediaType = "episode",
                        title = "Lost Pilot",
                        parentTitle = "Season 1",
                        grandparentTitle = "Archived Show",
                        parentIndex = 1,
                        mediaIndex = 1,
                        year = 2020,
                        librarySectionKey = "2",
                        durationMs = 2_400_000L,
                        watchedDurationSec = 2_400,
                        completionPercent = 100.0,
                        streamDecision = "direct_play",
                        startedAtMs = 30_000L,
                        stoppedAtMs = 40_000L,
                    ),
                    historyItem(
                        id = "h-del-ep-bob",
                        userId = "u-bob",
                        ratingKey = "del-ep-1",
                        mediaType = "episode",
                        title = "Lost Pilot",
                        parentTitle = "Season 1",
                        grandparentTitle = "Archived Show",
                        parentIndex = 1,
                        mediaIndex = 1,
                        year = 2020,
                        librarySectionKey = "2",
                        durationMs = 2_400_000L,
                        watchedDurationSec = 1_200,
                        completionPercent = 50.0,
                        streamDecision = "transcode",
                        startedAtMs = 50_000L,
                        stoppedAtMs = 60_000L,
                    ),
                    historyItem(
                        id = "h-del-ep-bob-only",
                        userId = "u-bob",
                        ratingKey = "del-ep-bob-only",
                        mediaType = "episode",
                        title = "Bob Only Episode",
                        parentTitle = "Season 1",
                        grandparentTitle = "Archived Show",
                        parentIndex = 1,
                        mediaIndex = 2,
                        year = 2020,
                        librarySectionKey = "2",
                        durationMs = 2_400_000L,
                        watchedDurationSec = 2_400,
                        completionPercent = 100.0,
                        streamDecision = "direct_stream",
                        startedAtMs = 70_000L,
                        stoppedAtMs = 80_000L,
                    ),
                    historyItem(
                        id = "h-err-500",
                        userId = "u-alice",
                        ratingKey = "del-ep-upstream-500",
                        mediaType = "movie",
                        title = "Upstream 500 Item",
                        librarySectionKey = "1",
                        durationMs = 3_000_000L,
                        watchedDurationSec = 3_000,
                        completionPercent = 100.0,
                        streamDecision = "direct_play",
                        startedAtMs = 90_000L,
                        stoppedAtMs = 100_000L,
                    ),
                    historyItem(
                        id = "h-err-401",
                        userId = "u-alice",
                        ratingKey = "del-ep-upstream-401",
                        mediaType = "movie",
                        title = "Upstream 401 Item",
                        librarySectionKey = "1",
                        durationMs = 3_000_000L,
                        watchedDurationSec = 3_000,
                        completionPercent = 100.0,
                        streamDecision = "direct_play",
                        startedAtMs = 110_000L,
                        stoppedAtMs = 120_000L,
                    ),
                ).forEach { harness.historyRepo.insert(it).shouldBeRight() }

                val aliceAccount =
                    harness.authService
                        .createAccount(
                            username = "alice-archived",
                            password = "Alice-strong-password-123",
                            role = MiruRole.USER,
                            linkedMediaUserIds = setOf("u-alice"),
                        ).shouldBeRight()
                val aliceLogin =
                    harness.authService.login(aliceAccount.account.username, "Alice-strong-password-123").shouldBeRight()

                testApplication {
                    setupApp(harness)

                    // Admin gets archived movie fallback with removedFromServer=true and null live-only fields
                    val archivedMovie =
                        MiruJson.decodeFromString<MediaDetailsResponse>(
                            client
                                .get("/api/v1/media/del-mov-1") { cookie(SESSION_COOKIE_NAME, admin.signedToken) }
                                .also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    archivedMovie.removedFromServer shouldBe true
                    archivedMovie.title shouldBe "Archived Movie"
                    archivedMovie.mediaType shouldBe "movie"
                    archivedMovie.year shouldBe 1999
                    archivedMovie.durationMs shouldBe 6_000_000L
                    archivedMovie.serverId shouldBe "srv-1"
                    archivedMovie.serverName shouldBe "Main Plex"
                    archivedMovie.serverType shouldBe "plex"
                    archivedMovie.librarySectionKey shouldBe "1"
                    archivedMovie.librarySectionTitle shouldBe "Movies"
                    archivedMovie.thumbUrl.shouldBeNull()
                    archivedMovie.artUrl.shouldBeNull()
                    archivedMovie.externalUrl.shouldBeNull()
                    archivedMovie.technical.shouldBeNull()
                    archivedMovie.summary.shouldBeNull()
                    archivedMovie.series.shouldBeNull()
                    archivedMovie.season.shouldBeNull()
                    archivedMovie.playSummary.totalPlays shouldBe 1L
                    archivedMovie.seriesPlaySummary.shouldBeNull()

                    // Admin gets archived episode fallback including seriesPlaySummary
                    val archivedEp =
                        MiruJson.decodeFromString<MediaDetailsResponse>(
                            client
                                .get("/api/v1/media/del-ep-1") { cookie(SESSION_COOKIE_NAME, admin.signedToken) }
                                .also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    archivedEp.removedFromServer shouldBe true
                    archivedEp.grandparentTitle shouldBe "Archived Show"
                    archivedEp.parentTitle shouldBe "Season 1"
                    archivedEp.parentIndex shouldBe 1
                    archivedEp.mediaIndex shouldBe 1
                    archivedEp.playSummary.totalPlays shouldBe 2L
                    archivedEp.playSummary.uniqueUsers shouldBe 2
                    archivedEp.seriesPlaySummary.shouldNotBeNull().totalPlays shouldBe 3L

                    // Alice (USER with section 2 only) gets RBAC-scoped archived episode with section metadata
                    val aliceEp =
                        MiruJson.decodeFromString<MediaDetailsResponse>(
                            client
                                .get("/api/v1/media/del-ep-1") { cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken) }
                                .also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    aliceEp.removedFromServer shouldBe true
                    aliceEp.librarySectionKey shouldBe "2"
                    aliceEp.librarySectionTitle shouldBe "TV Shows"
                    aliceEp.playSummary.totalPlays shouldBe 1L
                    aliceEp.seriesPlaySummary.shouldNotBeNull().totalPlays shouldBe 1L

                    // Alice gets her own archived watch stats even when the deleted movie belonged to a now-unshared
                    // section, without leaking the unshared section's key or title
                    val aliceArchivedMov =
                        MiruJson.decodeFromString<MediaDetailsResponse>(
                            client
                                .get("/api/v1/media/del-mov-1") { cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken) }
                                .also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    aliceArchivedMov.removedFromServer shouldBe true
                    aliceArchivedMov.title shouldBe "Archived Movie"
                    aliceArchivedMov.librarySectionKey.shouldBeNull()
                    aliceArchivedMov.librarySectionTitle.shouldBeNull()
                    aliceArchivedMov.playSummary.totalPlays shouldBe 1L

                    // Alice cannot see Bob-only deleted episode (returns 404 without leaking Bob's history)
                    client
                        .get("/api/v1/media/del-ep-bob-only") { cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken) }
                        .status shouldBe HttpStatusCode.NotFound

                    // Bare 404 with no playback history returns human-readable Problem Details
                    val bare404 =
                        client.get("/api/v1/media/never-watched-404") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                        }
                    bare404.status shouldBe HttpStatusCode.NotFound
                    val bareProblem = MiruJson.decodeFromString<ProblemDetails>(bare404.bodyAsText())
                    bareProblem.detail shouldBe "This media item is no longer available on the server."

                    // Transient upstream 500 and auth 401 do NOT fall back to archived history
                    client
                        .get("/api/v1/media/del-ep-upstream-500") { cookie(SESSION_COOKIE_NAME, admin.signedToken) }
                        .status shouldBe HttpStatusCode.BadGateway
                    client
                        .get("/api/v1/media/del-ep-upstream-401") { cookie(SESSION_COOKIE_NAME, admin.signedToken) }
                        .status shouldBe HttpStatusCode.BadGateway
                }
            }
        }

        test(
            "serves a linked USER's own archived stats when librarySectionKey is null/deleted or live shares are empty",
        ) {
            var plexCalls = 0
            createHarness(
                plexHandler = { path ->
                    plexCalls += 1
                    val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    when (path) {
                        "/library/metadata/12345" -> respond(PlexFixtures.movieMetadataDetailsJson, HttpStatusCode.OK, jsonHeaders)
                        else -> respond("missing", HttpStatusCode.NotFound)
                    }
                },
            ).use { harness ->
                harness.authService.setupInitialAdmin("admin", "Admin-strong-password-123").shouldBeRight()
                seedUsersAndServer(harness)
                harness.libraryRepo
                    .upsertSection(
                        LibrarySectionRecord(
                            serverId = "srv-1",
                            sectionKey = "1",
                            title = "Movies",
                            sectionType = "movie",
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.libraryRepo
                    .upsertSection(
                        LibrarySectionRecord(
                            serverId = "srv-1",
                            sectionKey = "2",
                            title = "TV Shows",
                            sectionType = "show",
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                // Mark both sections deep-synced and cache live movie 12345 so removed items resolve mediaAvailable = false.
                harness.libraryRepo
                    .insertSnapshot(
                        LibrarySnapshotRecord(
                            id = "snap-1",
                            serverId = "srv-1",
                            sectionKey = "1",
                            capturedAtMs = 2_000L,
                            itemCount = 1,
                            childCount = 0,
                            leafCount = 1,
                            totalSizeBytes = 0L,
                            totalDurationMs = 0L,
                        ),
                    ).shouldBeRight()
                harness.libraryRepo
                    .insertSnapshot(
                        LibrarySnapshotRecord(
                            id = "snap-2",
                            serverId = "srv-1",
                            sectionKey = "2",
                            capturedAtMs = 2_000L,
                            itemCount = 0,
                            childCount = 0,
                            leafCount = 0,
                            totalSizeBytes = 0L,
                            totalDurationMs = 0L,
                        ),
                    ).shouldBeRight()
                harness.libraryRepo
                    .upsertMediaItems(
                        listOf(
                            MediaItemCacheRecord(
                                serverId = "srv-1",
                                ratingKey = "12345",
                                sectionKey = "1",
                                mediaType = "movie",
                                title = "Spirited Away",
                                addedAtMs = 1_000L,
                                updatedAtMs = 2_000L,
                            ),
                        ),
                    ).shouldBeRight()

                // Alice has section-scoped access (section 2 only, allLibraries = false); Bob has NO current live library shares.
                harness.libraryRepo
                    .replaceUserLibraryAccess(
                        serverId = "srv-1",
                        records =
                            listOf(
                                UserLibraryAccessRecord(
                                    serverId = "srv-1",
                                    externalUserId = "101",
                                    allLibraries = false,
                                    sectionKeys = setOf("2"),
                                    updatedAtMs = 1_000L,
                                ),
                            ),
                    ).shouldBeRight()

                listOf(
                    historyItem(
                        id = "h-null-sec",
                        userId = "u-alice",
                        ratingKey = "1003",
                        mediaType = "episode",
                        title = "A Hard Day's Night",
                        parentTitle = "Season 1",
                        grandparentTitle = "Grey's Anatomy",
                        parentIndex = 1,
                        mediaIndex = 1,
                        year = 2005,
                        librarySectionKey = null,
                        durationMs = 2_580_000L,
                        watchedDurationSec = 2_580,
                        completionPercent = 100.0,
                        streamDecision = "direct_play",
                        startedAtMs = 10_000L,
                        stoppedAtMs = 20_000L,
                    ),
                    historyItem(
                        id = "h-deleted-sec",
                        userId = "u-alice",
                        ratingKey = "1004",
                        mediaType = "episode",
                        title = "The First Cut Is the Deepest",
                        parentTitle = "Season 1",
                        grandparentTitle = "Grey's Anatomy",
                        parentIndex = 1,
                        mediaIndex = 2,
                        year = 2005,
                        librarySectionKey = "99",
                        durationMs = 2_580_000L,
                        watchedDurationSec = 2_580,
                        completionPercent = 100.0,
                        streamDecision = "direct_play",
                        startedAtMs = 30_000L,
                        stoppedAtMs = 40_000L,
                    ),
                    historyItem(
                        id = "h-bob-archived",
                        userId = "u-bob",
                        ratingKey = "bob-del-1",
                        mediaType = "movie",
                        title = "Bob's Removed Film",
                        year = 2010,
                        librarySectionKey = "1",
                        durationMs = 5_400_000L,
                        watchedDurationSec = 5_400,
                        completionPercent = 100.0,
                        streamDecision = "direct_play",
                        startedAtMs = 50_000L,
                        stoppedAtMs = 60_000L,
                    ),
                    historyItem(
                        id = "h-bob-live",
                        userId = "u-bob",
                        ratingKey = "12345",
                        mediaType = "movie",
                        title = "Spirited Away",
                        year = 2001,
                        librarySectionKey = "1",
                        durationMs = 7_500_000L,
                        watchedDurationSec = 7_500,
                        completionPercent = 100.0,
                        streamDecision = "direct_play",
                        startedAtMs = 70_000L,
                        stoppedAtMs = 80_000L,
                    ),
                ).forEach { harness.historyRepo.insert(it).shouldBeRight() }

                val aliceAccount =
                    harness.authService
                        .createAccount(
                            username = "alice-scoped",
                            password = "Alice-strong-password-123",
                            role = MiruRole.USER,
                            linkedMediaUserIds = setOf("u-alice"),
                        ).shouldBeRight()
                val aliceLogin =
                    harness.authService.login(aliceAccount.account.username, "Alice-strong-password-123").shouldBeRight()

                val bobAccount =
                    harness.authService
                        .createAccount(
                            username = "bob-no-shares",
                            password = "Bob-strong-password-123",
                            role = MiruRole.USER,
                            linkedMediaUserIds = setOf("u-bob"),
                        ).shouldBeRight()
                val bobLogin =
                    harness.authService.login(bobAccount.account.username, "Bob-strong-password-123").shouldBeRight()

                val unlinkedAccount =
                    harness.authService
                        .createAccount(
                            username = "unlinked-archived",
                            password = "Unlinked-strong-password-123",
                            role = MiruRole.USER,
                            linkedMediaUserIds = emptySet(),
                        ).shouldBeRight()
                val unlinkedLogin =
                    harness.authService.login(unlinkedAccount.account.username, "Unlinked-strong-password-123").shouldBeRight()

                testApplication {
                    setupApp(harness)

                    // Section-scoped Alice gets archived stats when librarySectionKey is null (e.g. Tautulli import)
                    val nullSecEp =
                        MiruJson.decodeFromString<MediaDetailsResponse>(
                            client
                                .get("/api/v1/media/1003") { cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken) }
                                .also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    nullSecEp.removedFromServer shouldBe true
                    nullSecEp.title shouldBe "A Hard Day's Night"
                    nullSecEp.grandparentTitle shouldBe "Grey's Anatomy"
                    nullSecEp.librarySectionKey.shouldBeNull()
                    nullSecEp.librarySectionTitle.shouldBeNull()
                    nullSecEp.playSummary.totalPlays shouldBe 1L
                    nullSecEp.seriesPlaySummary.shouldNotBeNull().totalPlays shouldBe 2L

                    // Section-scoped Alice gets archived stats when librarySectionKey points to a deleted/unknown section
                    val deletedSecEp =
                        MiruJson.decodeFromString<MediaDetailsResponse>(
                            client
                                .get("/api/v1/media/1004") { cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken) }
                                .also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    deletedSecEp.removedFromServer shouldBe true
                    deletedSecEp.librarySectionKey.shouldBeNull()
                    deletedSecEp.librarySectionTitle.shouldBeNull()
                    deletedSecEp.seriesPlaySummary.shouldNotBeNull().totalPlays shouldBe 2L

                    // Linked USER Bob with NO active live shares can still view his own known-missing archived stats
                    // without triggering any upstream Plex requests
                    val callsBeforeBob = plexCalls
                    val bobArchived =
                        MiruJson.decodeFromString<MediaDetailsResponse>(
                            client
                                .get("/api/v1/media/bob-del-1") { cookie(SESSION_COOKIE_NAME, bobLogin.signedToken) }
                                .also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    bobArchived.removedFromServer shouldBe true
                    bobArchived.title shouldBe "Bob's Removed Film"
                    bobArchived.librarySectionKey.shouldBeNull()
                    bobArchived.librarySectionTitle.shouldBeNull()
                    bobArchived.playSummary.totalPlays shouldBe 1L

                    // Bob with NO live shares still gets 403 for live items (even ones he watched), other users'
                    // deleted items, and unwatched keys (no existence oracle) — all with 0 upstream calls
                    client
                        .get("/api/v1/media/12345") { cookie(SESSION_COOKIE_NAME, bobLogin.signedToken) }
                        .status shouldBe HttpStatusCode.Forbidden
                    client
                        .get("/api/v1/media/1003") { cookie(SESSION_COOKIE_NAME, bobLogin.signedToken) }
                        .status shouldBe HttpStatusCode.Forbidden
                    client
                        .get("/api/v1/media/never-watched-404") { cookie(SESSION_COOKIE_NAME, bobLogin.signedToken) }
                        .status shouldBe HttpStatusCode.Forbidden

                    // Unlinked USER fails closed with 403 on deleted items too, with 0 upstream calls
                    client
                        .get("/api/v1/media/1003") { cookie(SESSION_COOKIE_NAME, unlinkedLogin.signedToken) }
                        .status shouldBe HttpStatusCode.Forbidden
                    plexCalls shouldBe callsBeforeBob
                }
            }
        }

        test("falls back to archived history when Plex recycles a ratingKey as a CLIP or incompatible type, and supports ?archived=true") {
            var plexCalls = 0
            val clipFeaturetteJson =
                """
                {
                  "MediaContainer": {
                    "size": 1,
                    "Metadata": [
                      {
                        "ratingKey": "recycled-clip-1",
                        "type": "clip",
                        "title": "For The Love Of Film (Imax Featurette)",
                        "duration": 180000
                      }
                    ]
                  }
                }
                """.trimIndent()
            val clipTrailerJson =
                """
                {
                  "MediaContainer": {
                    "size": 1,
                    "Metadata": [
                      {
                        "ratingKey": "recycled-clip-2",
                        "type": "clip",
                        "title": "The Marvels (Teaser Trailer)",
                        "duration": 120000
                      }
                    ]
                  }
                }
                """.trimIndent()
            val recycledMovieJson =
                """
                {
                  "MediaContainer": {
                    "size": 1,
                    "librarySectionID": 1,
                    "librarySectionTitle": "Movies",
                    "Metadata": [
                      {
                        "ratingKey": "recycled-movie-key",
                        "type": "movie",
                        "title": "Unrelated New Movie",
                        "year": 2025,
                        "duration": 5400000
                      }
                    ]
                  }
                }
                """.trimIndent()

            createHarness(
                plexHandler = { path ->
                    plexCalls += 1
                    val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    when (path) {
                        "/library/metadata/recycled-clip-1" -> respond(clipFeaturetteJson, HttpStatusCode.OK, jsonHeaders)
                        "/library/metadata/recycled-clip-2" -> respond(clipTrailerJson, HttpStatusCode.OK, jsonHeaders)
                        "/library/metadata/recycled-movie-key" -> respond(recycledMovieJson, HttpStatusCode.OK, jsonHeaders)
                        "/library/metadata/12345" -> respond(PlexFixtures.movieMetadataDetailsJson, HttpStatusCode.OK, jsonHeaders)
                        else -> respond("missing", HttpStatusCode.NotFound)
                    }
                },
            ).use { harness ->
                val admin = harness.authService.setupInitialAdmin("admin", "Admin-strong-password-123").shouldBeRight()
                seedUsersAndServer(harness)
                harness.libraryRepo
                    .upsertSection(
                        LibrarySectionRecord(
                            serverId = "srv-1",
                            sectionKey = "1",
                            title = "Movies",
                            sectionType = "movie",
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.libraryRepo
                    .upsertSection(
                        LibrarySectionRecord(
                            serverId = "srv-1",
                            sectionKey = "2",
                            title = "TV Shows",
                            sectionType = "show",
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.libraryRepo
                    .insertSnapshot(
                        LibrarySnapshotRecord(
                            id = "snap-r1",
                            serverId = "srv-1",
                            sectionKey = "1",
                            capturedAtMs = 2_000L,
                            itemCount = 1,
                            childCount = 0,
                            leafCount = 1,
                            totalSizeBytes = 0L,
                            totalDurationMs = 0L,
                        ),
                    ).shouldBeRight()
                harness.libraryRepo
                    .insertSnapshot(
                        LibrarySnapshotRecord(
                            id = "snap-r2",
                            serverId = "srv-1",
                            sectionKey = "2",
                            capturedAtMs = 2_000L,
                            itemCount = 0,
                            childCount = 0,
                            leafCount = 0,
                            totalSizeBytes = 0L,
                            totalDurationMs = 0L,
                        ),
                    ).shouldBeRight()
                harness.libraryRepo
                    .upsertMediaItems(
                        listOf(
                            MediaItemCacheRecord(
                                serverId = "srv-1",
                                ratingKey = "12345",
                                sectionKey = "1",
                                mediaType = "movie",
                                title = "Spirited Away",
                                addedAtMs = 1_000L,
                                updatedAtMs = 2_000L,
                            ),
                        ),
                    ).shouldBeRight()
                harness.libraryRepo
                    .replaceUserLibraryAccess(
                        serverId = "srv-1",
                        records =
                            listOf(
                                UserLibraryAccessRecord(
                                    serverId = "srv-1",
                                    externalUserId = "101",
                                    allLibraries = false,
                                    sectionKeys = setOf("2"),
                                    updatedAtMs = 1_000L,
                                ),
                            ),
                    ).shouldBeRight()

                listOf(
                    historyItem(
                        id = "h-rec-1",
                        userId = "u-alice",
                        ratingKey = "recycled-clip-1",
                        mediaType = "episode",
                        title = "Pilot",
                        parentTitle = "Season 1",
                        grandparentTitle = "The Mentalist",
                        parentIndex = 1,
                        mediaIndex = 1,
                        librarySectionKey = "2",
                        durationMs = 2_600_000L,
                        watchedDurationSec = 2_600,
                        completionPercent = 100.0,
                        streamDecision = "direct_play",
                        startedAtMs = 10_000L,
                        stoppedAtMs = 20_000L,
                    ),
                    historyItem(
                        id = "h-rec-2",
                        userId = "u-alice",
                        ratingKey = "recycled-clip-2",
                        mediaType = "episode",
                        title = "Red Hair and Silver Tape",
                        parentTitle = "Season 1",
                        grandparentTitle = "The Mentalist",
                        parentIndex = 1,
                        mediaIndex = 2,
                        librarySectionKey = "2",
                        durationMs = 2_600_000L,
                        watchedDurationSec = 2_600,
                        completionPercent = 100.0,
                        streamDecision = "direct_play",
                        startedAtMs = 30_000L,
                        stoppedAtMs = 40_000L,
                    ),
                    historyItem(
                        id = "h-rec-3",
                        userId = "u-alice",
                        ratingKey = "recycled-movie-key",
                        mediaType = "episode",
                        title = "Red Tide",
                        parentTitle = "Season 1",
                        grandparentTitle = "The Mentalist",
                        parentIndex = 1,
                        mediaIndex = 3,
                        librarySectionKey = "2",
                        durationMs = 2_600_000L,
                        watchedDurationSec = 2_600,
                        completionPercent = 100.0,
                        streamDecision = "direct_play",
                        startedAtMs = 50_000L,
                        stoppedAtMs = 60_000L,
                    ),
                    historyItem(
                        id = "h-bob-only-arch",
                        userId = "u-bob",
                        ratingKey = "bob-only-recycled",
                        mediaType = "episode",
                        title = "Bob Secret Ep",
                        grandparentTitle = "Secret Show",
                        librarySectionKey = "2",
                        durationMs = 2_000_000L,
                        watchedDurationSec = 2_000,
                        completionPercent = 100.0,
                        streamDecision = "direct_play",
                        startedAtMs = 70_000L,
                        stoppedAtMs = 80_000L,
                    ),
                    historyItem(
                        id = "h-live-spirited",
                        userId = "u-alice",
                        ratingKey = "12345",
                        mediaType = "movie",
                        title = "Spirited Away",
                        year = 2001,
                        librarySectionKey = "1",
                        durationMs = 7_500_000L,
                        watchedDurationSec = 7_500,
                        completionPercent = 100.0,
                        streamDecision = "direct_play",
                        startedAtMs = 90_000L,
                        stoppedAtMs = 100_000L,
                    ),
                ).forEach { harness.historyRepo.insert(it).shouldBeRight() }

                val aliceAccount =
                    harness.authService
                        .createAccount(
                            username = "alice-recycled",
                            password = "Alice-strong-password-123",
                            role = MiruRole.USER,
                            linkedMediaUserIds = setOf("u-alice"),
                        ).shouldBeRight()
                val aliceLogin =
                    harness.authService.login(aliceAccount.account.username, "Alice-strong-password-123").shouldBeRight()

                testApplication {
                    setupApp(harness)

                    // Recycled Plex CLIP featurette falls back to archived "The Mentalist" episode stats
                    val clip1 =
                        MiruJson.decodeFromString<MediaDetailsResponse>(
                            client
                                .get("/api/v1/media/recycled-clip-1?serverId=srv-1") {
                                    cookie(SESSION_COOKIE_NAME, admin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    clip1.removedFromServer shouldBe true
                    clip1.grandparentTitle shouldBe "The Mentalist"
                    clip1.title shouldBe "Pilot"

                    // Recycled Plex CLIP teaser trailer also falls back to archived "The Mentalist" episode stats
                    val clip2 =
                        MiruJson.decodeFromString<MediaDetailsResponse>(
                            client
                                .get("/api/v1/media/recycled-clip-2?serverId=srv-1") {
                                    cookie(SESSION_COOKIE_NAME, admin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    clip2.removedFromServer shouldBe true
                    clip2.grandparentTitle shouldBe "The Mentalist"
                    clip2.title shouldBe "Red Hair and Silver Tape"

                    // Recycled incompatible non-clip type (episode history -> live movie) when knownMissing == true falls back
                    val incompatible =
                        MiruJson.decodeFromString<MediaDetailsResponse>(
                            client
                                .get("/api/v1/media/recycled-movie-key?serverId=srv-1") {
                                    cookie(SESSION_COOKIE_NAME, admin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    incompatible.removedFromServer shouldBe true
                    incompatible.grandparentTitle shouldBe "The Mentalist"
                    incompatible.title shouldBe "Red Tide"

                    // Live cached movie does NOT false-trigger archived fallback
                    val liveMovie =
                        MiruJson.decodeFromString<MediaDetailsResponse>(
                            client
                                .get("/api/v1/media/12345?serverId=srv-1") {
                                    cookie(SESSION_COOKIE_NAME, admin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    liveMovie.removedFromServer shouldBe false
                    liveMovie.title shouldBe "Spirited Away"

                    // Explicit ?archived=true returns archived stats with 0 upstream calls
                    val callsBeforeArchived = plexCalls
                    val explicitArchived =
                        MiruJson.decodeFromString<MediaDetailsResponse>(
                            client
                                .get("/api/v1/media/recycled-clip-1?serverId=srv-1&archived=true") {
                                    cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    explicitArchived.removedFromServer shouldBe true
                    explicitArchived.grandparentTitle shouldBe "The Mentalist"
                    plexCalls shouldBe callsBeforeArchived

                    // RBAC on ?archived=true: Alice cannot access Bob's history (404, 0 upstream calls)
                    client
                        .get("/api/v1/media/bob-only-recycled?serverId=srv-1&archived=true") {
                            cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                        }.status shouldBe HttpStatusCode.NotFound
                    plexCalls shouldBe callsBeforeArchived

                    // Invalid ?archived=maybe returns 400 ValidationError
                    val invalidResp =
                        client.get("/api/v1/media/12345?archived=maybe") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                        }
                    invalidResp.status shouldBe HttpStatusCode.BadRequest
                }
            }
        }

        test("returns up to 5 RBAC-scoped recentPlays for leaf, show, season, album, artist, and archived items with viewer identities") {
            val albumJson =
                """
                {
                  "MediaContainer": {
                    "size": 1,
                    "Metadata": [
                      {
                        "ratingKey": "70100",
                        "parentRatingKey": "70000",
                        "type": "album",
                        "title": "Modal Soul",
                        "parentTitle": "Nujabes",
                        "year": 2005,
                        "librarySectionID": "3",
                        "librarySectionTitle": "Music"
                      }
                    ]
                  }
                }
                """.trimIndent()
            val artistJson =
                """
                {
                  "MediaContainer": {
                    "size": 1,
                    "Metadata": [
                      {
                        "ratingKey": "70000",
                        "type": "artist",
                        "title": "Nujabes",
                        "librarySectionID": "3",
                        "librarySectionTitle": "Music"
                      }
                    ]
                  }
                }
                """.trimIndent()

            createHarness(
                plexHandler = { path ->
                    val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                    when (path) {
                        "/library/metadata/12345" -> respond(PlexFixtures.movieMetadataDetailsJson, HttpStatusCode.OK, jsonHeaders)
                        "/library/metadata/54000" -> respond(PlexFixtures.showMetadataDetailsJson, HttpStatusCode.OK, jsonHeaders)
                        "/library/metadata/54300" -> respond(PlexFixtures.seasonMetadataDetailsJson, HttpStatusCode.OK, jsonHeaders)
                        "/library/metadata/70100" -> respond(albumJson, HttpStatusCode.OK, jsonHeaders)
                        "/library/metadata/70000" -> respond(artistJson, HttpStatusCode.OK, jsonHeaders)
                        else -> respond("missing", HttpStatusCode.NotFound)
                    }
                },
            ).use { h ->
                h.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-1",
                            name = "Home Plex",
                            serverType = "PLEX",
                            baseUrl = PLEX_SECRET_URL,
                            machineId = "machine-recent",
                            createdAtMs = FIXED_NOW_MS,
                            updatedAtMs = FIXED_NOW_MS,
                        ),
                    ).shouldBeRight()
                h.userRepo
                    .upsert(
                        UserRecord(
                            id = "u-alice",
                            serverId = "srv-1",
                            externalUserId = "ext-alice",
                            username = "alice",
                            displayName = "Alice",
                            alias = "Ali",
                            createdAtMs = FIXED_NOW_MS,
                            updatedAtMs = FIXED_NOW_MS,
                        ),
                    ).shouldBeRight()
                h.userRepo
                    .upsert(
                        UserRecord(
                            id = "u-deact",
                            serverId = "srv-1",
                            externalUserId = "ext-deact",
                            username = "former_bob",
                            displayName = "Bob",
                            deactivatedAtMs = FIXED_NOW_MS - 1_000L,
                            createdAtMs = FIXED_NOW_MS,
                            updatedAtMs = FIXED_NOW_MS,
                        ),
                    ).shouldBeRight()
                h.libraryRepo
                    .replaceUserLibraryAccess(
                        serverId = "srv-1",
                        records =
                            listOf(
                                UserLibraryAccessRecord(
                                    serverId = "srv-1",
                                    externalUserId = "ext-alice",
                                    allLibraries = true,
                                    sectionKeys = emptySet(),
                                    updatedAtMs = FIXED_NOW_MS,
                                ),
                            ),
                    ).shouldBeRight()

                val admin = h.authService.setupInitialAdmin("admin", "AdminPass123!").shouldBeRight()
                val aliceAccount =
                    h.authService
                        .createAccount(
                            username = "alice_user",
                            password = "UserPass123!",
                            role = MiruRole.USER,
                            linkedMediaUserIds = setOf("u-alice"),
                        ).shouldBeRight()
                val aliceLogin = h.authService.login(aliceAccount.account.username, "UserPass123!").shouldBeRight()
                aliceAccount.account.id.shouldNotBeNull()

                // 6 plays on movie 12345 (3 by Alice, 3 by deactivated Bob)
                for (i in 1..6) {
                    val uid = if (i % 2 == 0) "u-deact" else "u-alice"
                    h.historyRepo
                        .insert(
                            PlaybackHistoryRecord(
                                id = "mov-play-$i",
                                serverId = "srv-1",
                                userId = uid,
                                media =
                                    MediaMetadataRecord(
                                        ratingKey = "12345",
                                        mediaType = "movie",
                                        title = "Spirited Away",
                                        year = 2001,
                                        librarySectionKey = "1",
                                        durationMs = 7_500_000L,
                                    ),
                                viewOffsetMs = 7_000_000L,
                                watchedDurationSec = 7_000,
                                pausedDurationSec = 60,
                                completionPercent = 93.3,
                                isWatched = true,
                                streamTech =
                                    StreamTechRecord(
                                        streamDecision = if (i == 6) "transcode" else "direct_play",
                                        videoDecision = if (i == 6) "transcode" else "direct_play",
                                        audioDecision = "copy",
                                        hwTranscode = i == 6,
                                        videoCodec = "hevc",
                                        audioCodec = "eac3",
                                        videoResolution = "1080p",
                                        bandwidthKbps = 12_000,
                                        transcodeVideoCodec = if (i == 6) "h264" else null,
                                        container = "mkv",
                                    ),
                                player =
                                    PlayerRecord(
                                        playerName = "Living Room TV",
                                        playerPlatform = "tvOS",
                                        playerProduct = "Plex for Apple TV",
                                        ipAddress = "192.168.1.50",
                                        location = "lan",
                                    ),
                                startedAtMs = FIXED_NOW_MS - (10 - i) * 60_000L,
                                stoppedAtMs = FIXED_NOW_MS - (10 - i) * 30_000L,
                            ),
                        ).shouldBeRight()
                }

                // Episode plays for Breaking Bad Season 5 (ratingKey 54300) and Season 4
                h.historyRepo
                    .insert(
                        PlaybackHistoryRecord(
                            id = "bb-s5e14",
                            serverId = "srv-1",
                            userId = "u-alice",
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "54321",
                                    mediaType = "episode",
                                    title = "Ozymandias",
                                    parentTitle = "Season 5",
                                    grandparentTitle = "Breaking Bad",
                                    parentIndex = 5,
                                    mediaIndex = 14,
                                    librarySectionKey = "2",
                                    durationMs = 2_820_000L,
                                ),
                            viewOffsetMs = 2_820_000L,
                            watchedDurationSec = 2_820,
                            pausedDurationSec = 0,
                            completionPercent = 100.0,
                            isWatched = true,
                            streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                            player = PlayerRecord(playerName = "Web", playerPlatform = "Chrome", playerProduct = "Plex Web"),
                            startedAtMs = FIXED_NOW_MS - 20_000L,
                            stoppedAtMs = FIXED_NOW_MS - 10_000L,
                        ),
                    ).shouldBeRight()
                h.historyRepo
                    .insert(
                        PlaybackHistoryRecord(
                            id = "bb-s4e13",
                            serverId = "srv-1",
                            userId = "u-deact",
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "54213",
                                    mediaType = "episode",
                                    title = "Face Off",
                                    parentTitle = "Season 4",
                                    grandparentTitle = "Breaking Bad",
                                    parentIndex = 4,
                                    mediaIndex = 13,
                                    librarySectionKey = "2",
                                    durationMs = 3_000_000L,
                                ),
                            viewOffsetMs = 3_000_000L,
                            watchedDurationSec = 3_000,
                            pausedDurationSec = 0,
                            completionPercent = 100.0,
                            isWatched = true,
                            streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                            player = PlayerRecord(playerName = "Web", playerPlatform = "Chrome", playerProduct = "Plex Web"),
                            startedAtMs = FIXED_NOW_MS - 40_000L,
                            stoppedAtMs = FIXED_NOW_MS - 30_000L,
                        ),
                    ).shouldBeRight()

                // Track plays for Album 70100 (Modal Soul) & Artist 70000 (Nujabes)
                h.historyRepo
                    .insert(
                        PlaybackHistoryRecord(
                            id = "trk-modal-1",
                            serverId = "srv-1",
                            userId = "u-alice",
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "70101",
                                    mediaType = "track",
                                    title = "Feather",
                                    parentTitle = "Modal Soul",
                                    grandparentTitle = "Nujabes",
                                    mediaIndex = 1,
                                    librarySectionKey = "3",
                                    durationMs = 180_000L,
                                ),
                            viewOffsetMs = 180_000L,
                            watchedDurationSec = 180,
                            pausedDurationSec = 0,
                            completionPercent = 100.0,
                            isWatched = true,
                            streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false, audioCodec = "flac"),
                            player = PlayerRecord(playerName = "Plexamp", playerPlatform = "iOS", playerProduct = "Plexamp"),
                            startedAtMs = FIXED_NOW_MS - 50_000L,
                            stoppedAtMs = FIXED_NOW_MS - 45_000L,
                        ),
                    ).shouldBeRight()

                // Archived item play
                h.historyRepo
                    .insert(
                        PlaybackHistoryRecord(
                            id = "arch-play-1",
                            serverId = "srv-1",
                            userId = "u-alice",
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "archived-999",
                                    mediaType = "movie",
                                    title = "Deleted Classic",
                                    librarySectionKey = "1",
                                    durationMs = 5_400_000L,
                                ),
                            viewOffsetMs = 5_400_000L,
                            watchedDurationSec = 5_400,
                            pausedDurationSec = 0,
                            completionPercent = 100.0,
                            isWatched = true,
                            streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                            player = PlayerRecord(playerName = "Apple TV"),
                            startedAtMs = FIXED_NOW_MS - 90_000L,
                            stoppedAtMs = FIXED_NOW_MS - 80_000L,
                        ),
                    ).shouldBeRight()

                testApplication {
                    setupApp(h)

                    // 1. Admin viewing movie gets 5 newest plays out of 6, with canonical display names & userDeactivated
                    val adminMovie =
                        MiruJson.decodeFromString<MediaDetailsResponse>(
                            client
                                .get("/api/v1/media/12345?serverId=srv-1") {
                                    cookie(SESSION_COOKIE_NAME, admin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    adminMovie.playSummary.totalPlays shouldBe 6L
                    adminMovie.recentPlays.map { it.id } shouldBe
                        listOf("mov-play-6", "mov-play-5", "mov-play-4", "mov-play-3", "mov-play-2")
                    adminMovie.recentPlays[0].userDeactivated shouldBe true
                    adminMovie.recentPlays[0].displayName shouldBe "Bob"
                    adminMovie.recentPlays[0].streamTech.hwTranscode shouldBe true
                    adminMovie.recentPlays[0].player.playerName shouldBe "Living Room TV"
                    adminMovie.recentPlays[1].userDeactivated shouldBe false
                    adminMovie.recentPlays[1].displayName shouldBe "Alice"

                    // 2. Scoped USER only sees their own 3 plays
                    val userMovie =
                        MiruJson.decodeFromString<MediaDetailsResponse>(
                            client
                                .get("/api/v1/media/12345?serverId=srv-1") {
                                    cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    userMovie.playSummary.totalPlays shouldBe 3L
                    userMovie.recentPlays.map { it.id } shouldBe listOf("mov-play-5", "mov-play-3", "mov-play-1")

                    // 3. Show container returns all episodes across seasons
                    val showResp =
                        MiruJson.decodeFromString<MediaDetailsResponse>(
                            client
                                .get("/api/v1/media/54000?serverId=srv-1") {
                                    cookie(SESSION_COOKIE_NAME, admin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    showResp.playSummary.totalPlays shouldBe 2L
                    showResp.recentPlays.map { it.id } shouldBe listOf("bb-s5e14", "bb-s4e13")

                    // 4. Season container returns only Season 5 episodes and consistent playSummary
                    val seasonResp =
                        MiruJson.decodeFromString<MediaDetailsResponse>(
                            client
                                .get("/api/v1/media/54300?serverId=srv-1") {
                                    cookie(SESSION_COOKIE_NAME, admin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    seasonResp.playSummary.totalPlays shouldBe 1L
                    seasonResp.recentPlays.map { it.id } shouldBe listOf("bb-s5e14")

                    // 5. Album & Artist containers return matching track plays
                    val albumResp =
                        MiruJson.decodeFromString<MediaDetailsResponse>(
                            client
                                .get("/api/v1/media/70100?serverId=srv-1") {
                                    cookie(SESSION_COOKIE_NAME, admin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    albumResp.playSummary.totalPlays shouldBe 1L
                    albumResp.recentPlays.map { it.id } shouldBe listOf("trk-modal-1")

                    val artistResp =
                        MiruJson.decodeFromString<MediaDetailsResponse>(
                            client
                                .get("/api/v1/media/70000?serverId=srv-1") {
                                    cookie(SESSION_COOKIE_NAME, admin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    artistResp.playSummary.totalPlays shouldBe 1L
                    artistResp.recentPlays.map { it.id } shouldBe listOf("trk-modal-1")

                    // 6. Archived item populates recentPlays
                    val archivedResp =
                        MiruJson.decodeFromString<MediaDetailsResponse>(
                            client
                                .get("/api/v1/media/archived-999?serverId=srv-1&archived=true") {
                                    cookie(SESSION_COOKIE_NAME, admin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    archivedResp.removedFromServer shouldBe true
                    archivedResp.playSummary.totalPlays shouldBe 1L
                    archivedResp.recentPlays.map { it.id } shouldBe listOf("arch-play-1")
                }
            }
        }

        test("GET /api/v1/media/resolve resolves canonical provider GUIDs with slug filtering and fail-closed USER RBAC") {
            createHarness().use { harness ->
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-plex-1",
                            slug = "plex-main",
                            name = "Plex Main",
                            serverType = "plex",
                            machineId = "mach-plex-1",
                            baseUrl = PLEX_SECRET_URL,
                            externalUrl = "https://app.plex.tv",
                            createdAtMs = FIXED_NOW_MS,
                            updatedAtMs = FIXED_NOW_MS,
                        ),
                    ).shouldBeRight()
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-jf-1",
                            slug = "jf-living",
                            name = "Jellyfin Living",
                            serverType = "jellyfin",
                            machineId = "mach-jf-1",
                            baseUrl = "http://jf:8096",
                            createdAtMs = FIXED_NOW_MS,
                            updatedAtMs = FIXED_NOW_MS,
                        ),
                    ).shouldBeRight()
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "u-res-1",
                            serverId = "srv-plex-1",
                            externalUserId = "ext-res-1",
                            username = "restricted_viewer",
                            displayName = "Restricted",
                            createdAtMs = FIXED_NOW_MS,
                            updatedAtMs = FIXED_NOW_MS,
                        ),
                    ).shouldBeRight()
                val admin = harness.authService.setupInitialAdmin("admin", "AdminPass123!").shouldBeRight()
                val restrictedAccount =
                    harness.authService
                        .createAccount(
                            username = "restricted_viewer",
                            password = "UserPass123!",
                            role = MiruRole.USER,
                            linkedMediaUserIds = setOf("u-res-1"),
                        ).shouldBeRight()
                val restrictedUser = harness.authService.login(restrictedAccount.account.username, "UserPass123!").shouldBeRight()
                harness.libraryRepo
                    .upsertSection(
                        LibrarySectionRecord("srv-plex-1", "1", "Movies", "movie", 1, 0, 1, 0L, 0L, FIXED_NOW_MS, FIXED_NOW_MS),
                    ).shouldBeRight()
                harness.libraryRepo
                    .upsertSection(
                        LibrarySectionRecord("srv-plex-1", "9", "Private", "movie", 1, 0, 1, 0L, 0L, FIXED_NOW_MS, FIXED_NOW_MS),
                    ).shouldBeRight()
                harness.libraryRepo
                    .upsertSection(
                        LibrarySectionRecord("srv-jf-1", "jf-sec", "Movies", "movie", 1, 0, 1, 0L, 0L, FIXED_NOW_MS, FIXED_NOW_MS),
                    ).shouldBeRight()
                harness.libraryRepo
                    .upsertMediaItems(
                        listOf(
                            MediaItemCacheRecord(
                                serverId = "srv-plex-1",
                                ratingKey = "12345",
                                sectionKey = "1",
                                mediaType = "movie",
                                title = "The Matrix",
                                year = 1999,
                                thumbPath = "/library/metadata/12345/thumb/1",
                                addedAtMs = FIXED_NOW_MS,
                                updatedAtMs = FIXED_NOW_MS,
                                providerGuid = "tmdb://603",
                                externalGuids = listOf("tmdb://603", "imdb://tt0133093"),
                            ),
                            MediaItemCacheRecord(
                                serverId = "srv-jf-1",
                                ratingKey = "jf-matrix",
                                sectionKey = "jf-sec",
                                mediaType = "movie",
                                title = "The Matrix",
                                year = 1999,
                                thumbPath = "/Items/jf-matrix/Images/Primary",
                                addedAtMs = FIXED_NOW_MS,
                                updatedAtMs = FIXED_NOW_MS,
                                providerGuid = "imdb://tt0133093",
                                externalGuids = listOf("imdb://tt0133093", "tmdb://603"),
                            ),
                            MediaItemCacheRecord(
                                serverId = "srv-plex-1",
                                ratingKey = "99999",
                                sectionKey = "9",
                                mediaType = "movie",
                                title = "Secret Film",
                                year = 2024,
                                addedAtMs = FIXED_NOW_MS,
                                updatedAtMs = FIXED_NOW_MS,
                                providerGuid = "tmdb://999999",
                            ),
                        ),
                    ).shouldBeRight()
                harness.libraryRepo
                    .replaceUserLibraryAccess(
                        "srv-plex-1",
                        listOf(
                            UserLibraryAccessRecord(
                                serverId = "srv-plex-1",
                                externalUserId = "ext-res-1",
                                allLibraries = false,
                                sectionKeys = setOf("1"),
                                updatedAtMs = FIXED_NOW_MS,
                            ),
                        ),
                    ).shouldBeRight()

                testApplication {
                    setupApp(harness)

                    // Admin resolves shorthand GUID across both servers
                    val adminResp =
                        MiruJson.decodeFromString<MediaResolveResponse>(
                            client
                                .get("/api/v1/media/resolve?guid=imdb:tt0133093") {
                                    cookie(SESSION_COOKIE_NAME, admin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    adminResp.guid shouldBe "imdb://tt0133093"
                    adminResp.matches.size shouldBe 1
                    adminResp.matches.single().guids shouldBe listOf("tmdb://603", "imdb://tt0133093")
                    adminResp.matches.single().targets.map { it.serverSlug to it.ratingKey } shouldBe
                        listOf("jf-living" to "jf-matrix", "plex-main" to "12345")

                    // Filter by persistent server slug
                    val slugFiltered =
                        MiruJson.decodeFromString<MediaResolveResponse>(
                            client
                                .get("/api/v1/media/resolve?guid=tmdb://603&mediaType=movie&serverId=plex-main") {
                                    cookie(SESSION_COOKIE_NAME, admin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    slugFiltered.matches.single().targets.map { it.serverId to it.ratingKey } shouldBe listOf("srv-plex-1" to "12345")

                    // Restricted USER sees only their accessible section target and zero matches for unshared sections
                    val userVisible =
                        MiruJson.decodeFromString<MediaResolveResponse>(
                            client
                                .get("/api/v1/media/resolve?guid=tmdb://603") {
                                    cookie(SESSION_COOKIE_NAME, restrictedUser.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    userVisible.matches.single().targets.map { it.serverId to it.ratingKey } shouldBe listOf("srv-plex-1" to "12345")

                    val userHidden =
                        MiruJson.decodeFromString<MediaResolveResponse>(
                            client
                                .get("/api/v1/media/resolve?guid=tmdb://999999") {
                                    cookie(SESSION_COOKIE_NAME, restrictedUser.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    userHidden.matches shouldBe emptyList()

                    // Invalid guid / mediaType -> 400
                    client
                        .get("/api/v1/media/resolve?guid=plex://invalid&mediaType=banana") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                        }.status shouldBe HttpStatusCode.BadRequest
                }
            }
        }

        test("GET /api/v1/media/resolve resolves a synced show identically by TMDB, TVDB, and IMDb GUIDs") {
            createHarness().use { harness ->
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-plex-1",
                            slug = "plex-main",
                            name = "Main Plex",
                            serverType = "PLEX",
                            machineId = "mach-plex-1",
                            baseUrl = "http://plex.local:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.libraryRepo
                    .upsertSection(
                        LibrarySectionRecord("srv-plex-1", "2", "TV Shows", "show", 1, 1, 1, 0L, 0L, 1_000L, 1_000L),
                    ).shouldBeRight()
                harness.libraryRepo
                    .upsertMediaItems(
                        listOf(
                            MediaItemCacheRecord(
                                serverId = "srv-plex-1",
                                ratingKey = "ep-got-1",
                                sectionKey = "2",
                                mediaType = "episode",
                                title = "Winter Is Coming",
                                grandparentTitle = "Game of Thrones",
                                grandparentRatingKey = "show-got",
                                addedAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                                metadataSyncedAtMs = 1_000L,
                                grandparentProviderGuid = "tmdb://1399",
                                grandparentExternalGuids = listOf("tmdb://1399", "tvdb://121361", "imdb://tt0944947"),
                            ),
                        ),
                    ).shouldBeRight()

                val admin = harness.authService.setupInitialAdmin("admin", "Admin-password-123").shouldBeRight()
                val expectedGuids = listOf("tmdb://1399", "tvdb://121361", "imdb://tt0944947")

                testApplication {
                    setupApp(harness)

                    for (queryGuid in expectedGuids) {
                        val resp =
                            MiruJson.decodeFromString<MediaResolveResponse>(
                                client
                                    .get("/api/v1/media/resolve?mediaType=show&guid=$queryGuid") {
                                        cookie(SESSION_COOKIE_NAME, admin.signedToken)
                                    }.also { it.status shouldBe HttpStatusCode.OK }
                                    .bodyAsText(),
                            )
                        resp.guid shouldBe queryGuid
                        resp.matches.size shouldBe 1
                        resp.matches.single().guids shouldBe expectedGuids
                        resp.matches.single().targets.map { it.serverSlug to it.ratingKey } shouldBe listOf("plex-main" to "show-got")
                    }
                }
            }
        }

        test("GET /api/v1/media/{ratingKey}/children lists direct children or allLeaves, enforces RBAC and capability conflict") {
            val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            val showChildrenJson =
                """
                {
                  "MediaContainer": {
                    "size": 1,
                    "Metadata": [
                      {
                        "ratingKey": "54300",
                        "type": "season",
                        "title": "Season 1",
                        "index": 1,
                        "parentRatingKey": "54000",
                        "parentTitle": "Breaking Bad",
                        "leafCount": 7
                      }
                    ]
                  }
                }
                """.trimIndent()
            val showLeavesJson =
                """
                {
                  "MediaContainer": {
                    "size": 1,
                    "Metadata": [
                      {
                        "ratingKey": "54321",
                        "type": "episode",
                        "title": "Pilot",
                        "index": 1,
                        "parentIndex": 1,
                        "parentRatingKey": "54300",
                        "grandparentRatingKey": "54000",
                        "parentTitle": "Season 1",
                        "grandparentTitle": "Breaking Bad",
                        "duration": 3480000
                      }
                    ]
                  }
                }
                """.trimIndent()

            createHarness(
                plexHandler = { path ->
                    when (path) {
                        "/library/metadata/54000" -> respond(PlexFixtures.showMetadataDetailsJson, HttpStatusCode.OK, jsonHeaders)
                        "/library/metadata/54000/children" -> respond(showChildrenJson, HttpStatusCode.OK, jsonHeaders)
                        "/library/metadata/54000/allLeaves" -> respond(showLeavesJson, HttpStatusCode.OK, jsonHeaders)
                        else -> respond("missing", HttpStatusCode.NotFound)
                    }
                },
            ).use { harness ->
                val admin = harness.authService.setupInitialAdmin("admin", "Admin-strong-password-123").shouldBeRight()
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-default",
                            name = "Default Plex",
                            serverType = "plex",
                            machineId = "mach-default",
                            baseUrl = PLEX_SECRET_URL,
                            createdAtMs = FIXED_NOW_MS,
                            updatedAtMs = FIXED_NOW_MS,
                        ),
                    ).shouldBeRight()
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "u-child-1",
                            serverId = "srv-default",
                            externalUserId = "ext-child-1",
                            username = "viewer",
                            createdAtMs = FIXED_NOW_MS,
                            updatedAtMs = FIXED_NOW_MS,
                        ),
                    ).shouldBeRight()
                harness.authService
                    .createAccount(
                        username = "viewer_child",
                        password = "Viewer-password-123",
                        role = MiruRole.USER,
                        linkedMediaUserIds = setOf("u-child-1"),
                    ).shouldBeRight()
                val restrictedUser = harness.authService.login("viewer_child", "Viewer-password-123").shouldBeRight()
                harness.libraryRepo
                    .replaceUserLibraryAccess(
                        "srv-default",
                        listOf(
                            UserLibraryAccessRecord(
                                serverId = "srv-default",
                                externalUserId = "ext-child-1",
                                allLibraries = false,
                                sectionKeys = setOf("1"),
                                updatedAtMs = FIXED_NOW_MS,
                            ),
                        ),
                    ).shouldBeRight()

                testApplication {
                    setupApp(harness)

                    val directResp =
                        MiruJson.decodeFromString<MediaChildrenResponse>(
                            client
                                .get("/api/v1/media/54000/children") {
                                    cookie(SESSION_COOKIE_NAME, admin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    directResp.parentRatingKey shouldBe "54000"
                    directResp.allLeaves shouldBe false
                    directResp.children.map { it.ratingKey to it.mediaType } shouldBe listOf("54300" to "season")

                    val leavesResp =
                        MiruJson.decodeFromString<MediaChildrenResponse>(
                            client
                                .get("/api/v1/media/54000/children?allLeaves=true") {
                                    cookie(SESSION_COOKIE_NAME, admin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    leavesResp.allLeaves shouldBe true
                    leavesResp.children.map { it.ratingKey to it.mediaType } shouldBe listOf("54321" to "episode")

                    // Restricted user without access to TV library section ("2") -> 403
                    client
                        .get("/api/v1/media/54000/children") {
                            cookie(SESSION_COOKIE_NAME, restrictedUser.signedToken)
                        }.status shouldBe HttpStatusCode.Forbidden

                    // Invalid allLeaves value -> 400
                    client
                        .get("/api/v1/media/54000/children?allLeaves=maybe") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                        }.status shouldBe HttpStatusCode.BadRequest
                }
            }
        }

        test("GET /api/v1/media/{ratingKey}/children returns 409 Conflict when server has supportsMediaChildren=false") {
            createHarness().use { harness ->
                val admin = harness.authService.setupInitialAdmin("admin", "Admin-strong-password-123").shouldBeRight()
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-silo",
                            slug = "home-silo",
                            name = "Home Silo",
                            serverType = "silo",
                            machineId = "silo-1",
                            baseUrl = "http://silo.local:9000",
                            createdAtMs = FIXED_NOW_MS,
                            updatedAtMs = FIXED_NOW_MS,
                        ),
                    ).shouldBeRight()
                val restrictedCapabilities =
                    app.hononeko.miru.adapter.MediaServerCapabilities(supportsMediaChildren = false)
                val plexAdapter =
                    PlexMediaServerAdapter(
                        config = PlexConfig(baseUrl = PLEX_SECRET_URL, token = PLEX_SECRET_TOKEN),
                        httpClient = createPlexHttpClient(engine = MockEngine { respond("unused", HttpStatusCode.NotFound) }),
                    )
                val restrictedService =
                    MediaDetailsService(
                        adapterResolver =
                            ServerAdapterResolver.of(
                                adapterForServer = { plexAdapter },
                                activeServerAdapters = { listOf("srv-silo" to plexAdapter) },
                                capabilitiesForServer = { restrictedCapabilities },
                            ),
                        playbackHistoryRepository = harness.historyRepo,
                        libraryRepository = harness.libraryRepo,
                        mediaServerRepository = harness.serverRepo,
                        userRepository = harness.userRepo,
                    )

                testApplication {
                    application {
                        miruModule(
                            config = harness.appConfig,
                            auth = AuthRouteDeps(authService = harness.authService),
                            media = MediaRouteDeps(mediaDetailsService = restrictedService),
                        )
                    }
                    client
                        .get("/api/v1/media/54000/children?serverId=home-silo") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                        }.status shouldBe HttpStatusCode.Conflict
                }
            }
        }

        test("GET /api/v1/media/{ratingKey}/children?allLeaves=true lists synced Silo episodes with RBAC and fail-closed checks") {
            val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            createHarness().use { harness ->
                val admin = harness.authService.setupInitialAdmin("admin", "Admin-strong-password-123").shouldBeRight()
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-silo",
                            slug = "home-silo",
                            name = "Home Silo",
                            serverType = "silo",
                            machineId = "silo-mach-1",
                            baseUrl = "http://silo.local:9000",
                            createdAtMs = FIXED_NOW_MS,
                            updatedAtMs = FIXED_NOW_MS,
                        ),
                    ).shouldBeRight()
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-other-silo",
                            slug = "other-silo",
                            name = "Other Silo",
                            serverType = "silo",
                            machineId = "silo-mach-2",
                            baseUrl = "http://silo2.local:9000",
                            createdAtMs = FIXED_NOW_MS,
                            updatedAtMs = FIXED_NOW_MS,
                        ),
                    ).shouldBeRight()

                val showKey = "series-tmdb-1396"
                val unsyncedShowKey = "series-tmdb-9999"
                val excludedShowKey = "series-tmdb-8888"
                val movieKey = "movie-tmdb-438631"

                harness.libraryRepo
                    .upsertSection(
                        LibrarySectionRecord("srv-silo", "lib-tv", "TV Shows", "show", 1, 2, 3, 0L, 0L, FIXED_NOW_MS, FIXED_NOW_MS),
                    ).shouldBeRight()
                harness.libraryRepo
                    .upsertSection(
                        LibrarySectionRecord(
                            serverId = "srv-silo",
                            sectionKey = "lib-unsynced",
                            title = "Unsynced TV",
                            sectionType = "show",
                            itemCount = 1,
                            childCount = 1,
                            leafCount = 1,
                            totalSizeBytes = 0L,
                            totalDurationMs = 0L,
                            lastSyncedAtMs = FIXED_NOW_MS,
                            updatedAtMs = FIXED_NOW_MS,
                        ),
                    ).shouldBeRight()
                harness.libraryRepo
                    .upsertSection(
                        LibrarySectionRecord("srv-silo", "lib-excl", "Excluded TV", "show", 1, 1, 1, 0L, 0L, FIXED_NOW_MS, FIXED_NOW_MS),
                    ).shouldBeRight()
                harness.libraryRepo
                    .insertSnapshot(
                        LibrarySnapshotRecord(
                            id = "snap-silo-tv",
                            serverId = "srv-silo",
                            sectionKey = "lib-tv",
                            capturedAtMs = FIXED_NOW_MS,
                            itemCount = 1,
                            childCount = 2,
                            leafCount = 3,
                            totalSizeBytes = 0L,
                            totalDurationMs = 0L,
                        ),
                    ).shouldBeRight()
                val exclusionRepo = ExposedLibraryExclusionRepository(harness.dbHandle)
                exclusionRepo.replaceForServer("srv-silo", setOf("lib-excl"), FIXED_NOW_MS).shouldBeRight()

                harness.libraryRepo
                    .upsertMediaItems(
                        listOf(
                            MediaItemCacheRecord(
                                serverId = "srv-silo",
                                ratingKey = "episode-tmdb-1396-2-1",
                                sectionKey = "lib-tv",
                                mediaType = "episode",
                                title = "Seven Thirty-Seven",
                                parentTitle = "Season 2",
                                grandparentTitle = "Breaking Bad",
                                year = 2009,
                                thumbPath = "/api/v2/item-posters/episode-tmdb-1396-2-1",
                                addedAtMs = FIXED_NOW_MS,
                                updatedAtMs = FIXED_NOW_MS,
                                grandparentRatingKey = showKey,
                                grandparentProviderGuid = "tmdb://1396",
                                grandparentExternalGuids = listOf("tmdb://1396", "tvdb://81189"),
                                parentIndex = 2,
                                mediaIndex = 1,
                                metadataSyncedAtMs = FIXED_NOW_MS,
                            ),
                            MediaItemCacheRecord(
                                serverId = "srv-silo",
                                ratingKey = "episode-tmdb-1396-1-2",
                                sectionKey = "lib-tv",
                                mediaType = "episode",
                                title = "Cat's in the Bag...",
                                parentTitle = "Season 1",
                                grandparentTitle = "Breaking Bad",
                                year = 2008,
                                thumbPath = "/api/v2/item-posters/episode-tmdb-1396-1-2",
                                addedAtMs = FIXED_NOW_MS,
                                updatedAtMs = FIXED_NOW_MS,
                                grandparentRatingKey = showKey,
                                grandparentProviderGuid = "tmdb://1396",
                                grandparentExternalGuids = listOf("tmdb://1396", "tvdb://81189"),
                                parentIndex = 1,
                                mediaIndex = 2,
                                metadataSyncedAtMs = FIXED_NOW_MS,
                            ),
                            MediaItemCacheRecord(
                                serverId = "srv-silo",
                                ratingKey = "episode-tmdb-1396-1-1",
                                sectionKey = "lib-tv",
                                mediaType = "episode",
                                title = "Pilot",
                                parentTitle = "Season 1",
                                grandparentTitle = "Breaking Bad",
                                year = 2008,
                                thumbPath = "/api/v2/item-posters/episode-tmdb-1396-1-1",
                                addedAtMs = FIXED_NOW_MS,
                                updatedAtMs = FIXED_NOW_MS,
                                grandparentRatingKey = showKey,
                                grandparentProviderGuid = "tmdb://1396",
                                grandparentExternalGuids = listOf("tmdb://1396", "tvdb://81189"),
                                parentIndex = 1,
                                mediaIndex = 1,
                                metadataSyncedAtMs = FIXED_NOW_MS,
                            ),
                            // Different server with the same show key must not bleed into srv-silo results
                            MediaItemCacheRecord(
                                serverId = "srv-other-silo",
                                ratingKey = "episode-tmdb-1396-1-99",
                                sectionKey = "lib-tv",
                                mediaType = "episode",
                                title = "Wrong Server",
                                grandparentTitle = "Breaking Bad",
                                addedAtMs = FIXED_NOW_MS,
                                updatedAtMs = FIXED_NOW_MS,
                                grandparentRatingKey = showKey,
                                parentIndex = 1,
                                mediaIndex = 99,
                            ),
                            // Excluded section episode must not appear
                            MediaItemCacheRecord(
                                serverId = "srv-silo",
                                ratingKey = "episode-tmdb-1396-9-1",
                                sectionKey = "lib-excl",
                                mediaType = "episode",
                                title = "Excluded Ep",
                                grandparentTitle = "Breaking Bad",
                                addedAtMs = FIXED_NOW_MS,
                                updatedAtMs = FIXED_NOW_MS,
                                grandparentRatingKey = showKey,
                                parentIndex = 9,
                                mediaIndex = 1,
                            ),
                        ),
                    ).shouldBeRight()

                // Users for RBAC checks: viewerAllowed can access lib-tv; viewerDenied only has lib-movies
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "u-silo-ok",
                            serverId = "srv-silo",
                            externalUserId = "prof-ok",
                            username = "allowed_viewer",
                            createdAtMs = FIXED_NOW_MS,
                            updatedAtMs = FIXED_NOW_MS,
                        ),
                    ).shouldBeRight()
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "u-silo-deny",
                            serverId = "srv-silo",
                            externalUserId = "prof-deny",
                            username = "denied_viewer",
                            createdAtMs = FIXED_NOW_MS,
                            updatedAtMs = FIXED_NOW_MS,
                        ),
                    ).shouldBeRight()
                harness.libraryRepo
                    .replaceUserLibraryAccess(
                        "srv-silo",
                        listOf(
                            UserLibraryAccessRecord(
                                serverId = "srv-silo",
                                externalUserId = "prof-ok",
                                allLibraries = false,
                                sectionKeys = setOf("lib-tv"),
                                updatedAtMs = FIXED_NOW_MS,
                            ),
                            UserLibraryAccessRecord(
                                serverId = "srv-silo",
                                externalUserId = "prof-deny",
                                allLibraries = false,
                                sectionKeys = setOf("lib-movies"),
                                updatedAtMs = FIXED_NOW_MS,
                            ),
                        ),
                    ).shouldBeRight()
                harness.authService
                    .createAccount(
                        username = "silo_ok",
                        password = "Viewer-password-123",
                        role = MiruRole.USER,
                        linkedMediaUserIds = setOf("u-silo-ok"),
                    ).shouldBeRight()
                harness.authService
                    .createAccount(
                        username = "silo_deny",
                        password = "Viewer-password-123",
                        role = MiruRole.USER,
                        linkedMediaUserIds = setOf("u-silo-deny"),
                    ).shouldBeRight()
                val allowedSession = harness.authService.login("silo_ok", "Viewer-password-123").shouldBeRight()
                val deniedSession = harness.authService.login("silo_deny", "Viewer-password-123").shouldBeRight()

                val siloAdapter =
                    SiloMediaServerAdapter(
                        config = SiloConfig(baseUrl = "http://silo.local:9000", apiKey = "silo-test-key"),
                        httpClient =
                            createSiloHttpClient(
                                engine =
                                    MockEngine { req ->
                                        when (req.url.parameters["content_ids"]) {
                                            showKey ->
                                                respond(
                                                    """{"items":[{"content_id":"$showKey","type":"series",""" +
                                                        """"title":"Breaking Bad","year":2008,""" +
                                                        """"library_ids":["lib-tv"],"tmdb_id":"1396"}]}""",
                                                    HttpStatusCode.OK,
                                                    jsonHeaders,
                                                )
                                            unsyncedShowKey ->
                                                respond(
                                                    """{"items":[{"content_id":"$unsyncedShowKey","type":"series",""" +
                                                        """"title":"Unsynced Show","library_ids":["lib-unsynced"]}]}""",
                                                    HttpStatusCode.OK,
                                                    jsonHeaders,
                                                )
                                            excludedShowKey ->
                                                respond(
                                                    """{"items":[{"content_id":"$excludedShowKey","type":"series",""" +
                                                        """"title":"Excluded Show","library_ids":["lib-excl"]}]}""",
                                                    HttpStatusCode.OK,
                                                    jsonHeaders,
                                                )
                                            movieKey ->
                                                respond(
                                                    """{"items":[{"content_id":"$movieKey","type":"movie",""" +
                                                        """"title":"Dune","library_ids":["lib-tv"]}]}""",
                                                    HttpStatusCode.OK,
                                                    jsonHeaders,
                                                )
                                            else -> respond("""{"items":[]}""", HttpStatusCode.OK, jsonHeaders)
                                        }
                                    },
                            ),
                    )
                val siloService =
                    MediaDetailsService(
                        adapterResolver =
                            ServerAdapterResolver.of(
                                adapterForServer = { sid -> if (sid == "srv-silo") siloAdapter else null },
                                activeServerAdapters = { listOf("srv-silo" to siloAdapter) },
                                capabilitiesForServer = { SiloMediaServerProvider.CAPABILITIES },
                            ),
                        playbackHistoryRepository = harness.historyRepo,
                        libraryRepository = harness.libraryRepo,
                        mediaServerRepository = harness.serverRepo,
                        userRepository = harness.userRepo,
                    )

                testApplication {
                    application {
                        miruModule(
                            config = harness.appConfig,
                            auth = AuthRouteDeps(authService = harness.authService),
                            media = MediaRouteDeps(mediaDetailsService = siloService),
                        )
                    }

                    // 1. Resolve show by TMDB GUID -> pick Silo target -> enumerate episodes via allLeaves=true
                    val resolved =
                        MiruJson.decodeFromString<MediaResolveResponse>(
                            client
                                .get("/api/v1/media/resolve?guid=tmdb://1396&mediaType=show") {
                                    cookie(SESSION_COOKIE_NAME, admin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    val siloTarget = resolved.matches.single().targets.first { it.serverId == "srv-silo" }
                    siloTarget.ratingKey shouldBe showKey

                    val leavesResp =
                        MiruJson.decodeFromString<MediaChildrenResponse>(
                            client
                                .get("/api/v1/media/${siloTarget.ratingKey}/children?serverId=home-silo&allLeaves=true") {
                                    cookie(SESSION_COOKIE_NAME, admin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    leavesResp.serverId shouldBe "srv-silo"
                    leavesResp.serverType shouldBe "silo"
                    leavesResp.parentRatingKey shouldBe showKey
                    leavesResp.allLeaves shouldBe true
                    leavesResp.children.map { Triple(it.ratingKey, it.parentIndex, it.mediaIndex) } shouldBe
                        listOf(
                            Triple("episode-tmdb-1396-1-1", 1, 1),
                            Triple("episode-tmdb-1396-1-2", 1, 2),
                            Triple("episode-tmdb-1396-2-1", 2, 1),
                        )
                    leavesResp.children.first().grandparentRatingKey shouldBe showKey
                    leavesResp.children.first().parentTitle shouldBe "Season 1"
                    leavesResp.children.first().grandparentTitle shouldBe "Breaking Bad"
                    leavesResp.children.first().thumbUrl.shouldNotBeNull()

                    // 2. Omitting serverId still resolves Silo automatically for allLeaves=true
                    val unscopedResp =
                        MiruJson.decodeFromString<MediaChildrenResponse>(
                            client
                                .get("/api/v1/media/$showKey/children?allLeaves=true") {
                                    cookie(SESSION_COOKIE_NAME, admin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    unscopedResp.children.size shouldBe 3

                    // 3. Direct children (allLeaves=false) still returns 409 Conflict
                    client
                        .get("/api/v1/media/$showKey/children?serverId=home-silo") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                        }.status shouldBe HttpStatusCode.Conflict

                    // 4. Unsynced section (no deep-sync snapshot) fails closed with 409 Conflict
                    client
                        .get("/api/v1/media/$unsyncedShowKey/children?serverId=home-silo&allLeaves=true") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                        }.status shouldBe HttpStatusCode.Conflict

                    // 5. Excluded section fails closed with 409 Conflict
                    client
                        .get("/api/v1/media/$excludedShowKey/children?serverId=home-silo&allLeaves=true") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                        }.status shouldBe HttpStatusCode.Conflict

                    // 6. Non-container (movie) fails closed with 409 Conflict
                    client
                        .get("/api/v1/media/$movieKey/children?serverId=home-silo&allLeaves=true") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                        }.status shouldBe HttpStatusCode.Conflict

                    // 7. Missing upstream show returns 404 Not Found
                    client
                        .get("/api/v1/media/series-tmdb-missing/children?serverId=home-silo&allLeaves=true") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                        }.status shouldBe HttpStatusCode.NotFound

                    // 8. RBAC: allowed USER gets 200 OK; restricted USER without TV section access gets 403 Forbidden
                    val userLeaves =
                        MiruJson.decodeFromString<MediaChildrenResponse>(
                            client
                                .get("/api/v1/media/$showKey/children?serverId=home-silo&allLeaves=true") {
                                    cookie(SESSION_COOKIE_NAME, allowedSession.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    userLeaves.children.size shouldBe 3

                    client
                        .get("/api/v1/media/$showKey/children?serverId=home-silo&allLeaves=true") {
                            cookie(SESSION_COOKIE_NAME, deniedSession.signedToken)
                        }.status shouldBe HttpStatusCode.Forbidden
                }
            }
        }

        test("GET /api/v1/media/{ratingKey}/children?allLeaves=true fails closed on >5000 episodes and supportsLibraries=false") {
            val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
            createHarness().use { harness ->
                val admin = harness.authService.setupInitialAdmin("admin", "Admin-strong-password-123").shouldBeRight()
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-silo-cap",
                            slug = "cap-silo",
                            name = "Cap Silo",
                            serverType = "silo",
                            machineId = "silo-cap-1",
                            baseUrl = "http://silo.local:9000",
                            createdAtMs = FIXED_NOW_MS,
                            updatedAtMs = FIXED_NOW_MS,
                        ),
                    ).shouldBeRight()
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-livetv",
                            slug = "live-tv",
                            name = "Live TV",
                            serverType = "silo",
                            machineId = "livetv-1",
                            baseUrl = "http://livetv.local:9000",
                            createdAtMs = FIXED_NOW_MS,
                            updatedAtMs = FIXED_NOW_MS,
                        ),
                    ).shouldBeRight()
                harness.libraryRepo
                    .upsertSection(
                        LibrarySectionRecord("srv-silo-cap", "lib-tv", "TV", "show", 1, 1, 5_001, 0L, 0L, FIXED_NOW_MS, FIXED_NOW_MS),
                    ).shouldBeRight()
                harness.libraryRepo
                    .insertSnapshot(LibrarySnapshotRecord("snap-cap", "srv-silo-cap", "lib-tv", FIXED_NOW_MS, 1, 1, 5_001, 0L, 0L))
                    .shouldBeRight()

                val hugeShowKey = "series-tmdb-huge"
                val overCapEpisodes =
                    (1..5_001).map { idx ->
                        MediaItemCacheRecord(
                            serverId = "srv-silo-cap",
                            ratingKey = "ep-$idx",
                            sectionKey = "lib-tv",
                            mediaType = "episode",
                            title = "Episode $idx",
                            grandparentTitle = "Endless Show",
                            grandparentRatingKey = hugeShowKey,
                            parentIndex = 1,
                            mediaIndex = idx,
                            addedAtMs = FIXED_NOW_MS,
                            updatedAtMs = FIXED_NOW_MS,
                        )
                    }
                harness.libraryRepo.upsertMediaItems(overCapEpisodes).shouldBeRight()

                val siloAdapter =
                    SiloMediaServerAdapter(
                        config = SiloConfig(baseUrl = "http://silo.local:9000", apiKey = "silo-test-key"),
                        httpClient =
                            createSiloHttpClient(
                                engine =
                                    MockEngine {
                                        respond(
                                            """{"items":[{"content_id":"$hugeShowKey","type":"series",""" +
                                                """"title":"Endless Show","library_ids":["lib-tv"]}]}""",
                                            HttpStatusCode.OK,
                                            jsonHeaders,
                                        )
                                    },
                            ),
                    )
                val noLibCaps = MediaServerCapabilities(supportsLibraries = false, supportsMediaChildren = false)
                val service =
                    MediaDetailsService(
                        adapterResolver =
                            ServerAdapterResolver.of(
                                adapterForServer = { siloAdapter },
                                activeServerAdapters = { listOf("srv-silo-cap" to siloAdapter, "srv-livetv" to siloAdapter) },
                                capabilitiesForServer = { sid ->
                                    if (sid == "srv-livetv") noLibCaps else SiloMediaServerProvider.CAPABILITIES
                                },
                            ),
                        playbackHistoryRepository = harness.historyRepo,
                        libraryRepository = harness.libraryRepo,
                        mediaServerRepository = harness.serverRepo,
                        userRepository = harness.userRepo,
                    )

                testApplication {
                    application {
                        miruModule(
                            config = harness.appConfig,
                            auth = AuthRouteDeps(authService = harness.authService),
                            media = MediaRouteDeps(mediaDetailsService = service),
                        )
                    }

                    // > 5,000 synced episodes returns 400 Bad Request rather than clipping
                    client
                        .get("/api/v1/media/$hugeShowKey/children?serverId=cap-silo&allLeaves=true") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                        }.status shouldBe HttpStatusCode.BadRequest

                    // Server with supportsLibraries=false returns 409 Conflict even for allLeaves=true
                    client
                        .get("/api/v1/media/$hugeShowKey/children?serverId=live-tv&allLeaves=true") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                        }.status shouldBe HttpStatusCode.Conflict
                }
            }
        }

        test("GET /api/v1/media/{ratingKey}/stats returns multi-window and per-user stats with RBAC and archived fallback") {
            createHarness().use { harness ->
                val dayMs = 86_400_000L
                val admin = harness.authService.setupInitialAdmin("admin", "Admin-strong-password-123").shouldBeRight()
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-default",
                            slug = "plex-main",
                            name = "Main Plex",
                            serverType = "plex",
                            machineId = "mach-1",
                            baseUrl = PLEX_SECRET_URL,
                            createdAtMs = FIXED_NOW_MS,
                            updatedAtMs = FIXED_NOW_MS,
                        ),
                    ).shouldBeRight()
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "u-alice",
                            serverId = "srv-default",
                            externalUserId = "ext-alice",
                            username = "alice",
                            displayName = "Alice A",
                            createdAtMs = FIXED_NOW_MS,
                            updatedAtMs = FIXED_NOW_MS,
                        ),
                    ).shouldBeRight()
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "u-bob",
                            serverId = "srv-default",
                            externalUserId = "ext-bob",
                            username = "bob",
                            displayName = "Bob B",
                            createdAtMs = FIXED_NOW_MS,
                            updatedAtMs = FIXED_NOW_MS,
                        ),
                    ).shouldBeRight()
                harness.authService
                    .createAccount(
                        username = "alice_stats",
                        password = "Alice-password-123",
                        role = MiruRole.USER,
                        linkedMediaUserIds = setOf("u-alice"),
                    ).shouldBeRight()
                val aliceLogin = harness.authService.login("alice_stats", "Alice-password-123").shouldBeRight()
                harness.libraryRepo
                    .replaceUserLibraryAccess(
                        "srv-default",
                        listOf(
                            UserLibraryAccessRecord(
                                serverId = "srv-default",
                                externalUserId = "ext-alice",
                                allLibraries = true,
                                sectionKeys = emptySet(),
                                updatedAtMs = FIXED_NOW_MS,
                            ),
                        ),
                    ).shouldBeRight()

                val movieBase =
                    PlaybackHistoryRecord(
                        id = "p-1",
                        serverId = "srv-default",
                        userId = "u-alice",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "12345",
                                mediaType = "movie",
                                title = "The Matrix",
                                librarySectionKey = "1",
                                durationMs = 7_200_000L,
                            ),
                        viewOffsetMs = 7_200_000L,
                        watchedDurationSec = 7_000,
                        pausedDurationSec = 0,
                        completionPercent = 97.2,
                        isWatched = true,
                        streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                        player = PlayerRecord(playerName = "Apple TV", playerPlatform = "tvOS"),
                        startedAtMs = FIXED_NOW_MS - 4 * 3_600_000L,
                        stoppedAtMs = FIXED_NOW_MS - 2 * 3_600_000L,
                    )
                harness.historyRepo.insert(movieBase).shouldBeRight()
                harness.historyRepo
                    .insert(
                        movieBase.copy(
                            id = "p-2",
                            userId = "u-bob",
                            watchedDurationSec = 3_600,
                            startedAtMs = FIXED_NOW_MS - 10 * dayMs - 3_600_000L,
                            stoppedAtMs = FIXED_NOW_MS - 10 * dayMs,
                        ),
                    ).shouldBeRight()

                val clockedService =
                    MediaDetailsService(
                        adapterResolver =
                            ServerAdapterResolver.single(
                                adapter =
                                    PlexMediaServerAdapter(
                                        config = PlexConfig(baseUrl = PLEX_SECRET_URL, token = PLEX_SECRET_TOKEN),
                                        httpClient =
                                            createPlexHttpClient(
                                                engine =
                                                    MockEngine { req ->
                                                        val jsonHeaders =
                                                            headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                                                        if (req.url.encodedPath == "/library/metadata/12345") {
                                                            respond(PlexFixtures.movieMetadataDetailsJson, HttpStatusCode.OK, jsonHeaders)
                                                        } else {
                                                            respond("missing", HttpStatusCode.NotFound)
                                                        }
                                                    },
                                            ),
                                    ),
                                serverId = "srv-default",
                            ),
                        playbackHistoryRepository = harness.historyRepo,
                        libraryRepository = harness.libraryRepo,
                        mediaServerRepository = harness.serverRepo,
                        userRepository = harness.userRepo,
                        clock = { FIXED_NOW_MS },
                    )

                testApplication {
                    application {
                        miruModule(
                            config = harness.appConfig,
                            auth = AuthRouteDeps(authService = harness.authService),
                            media = MediaRouteDeps(mediaDetailsService = clockedService),
                        )
                    }

                    val adminStats =
                        MiruJson.decodeFromString<MediaStatsResponse>(
                            client
                                .get("/api/v1/media/12345/stats?serverId=plex-main") {
                                    cookie(SESSION_COOKIE_NAME, admin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    adminStats.ratingKey shouldBe "12345"
                    adminStats.windows.associate { it.days to it.totalPlays } shouldBe
                        mapOf(1 to 1L, 7 to 1L, 30 to 2L, 0 to 2L)
                    adminStats.users.map { Triple(it.userId, it.externalUserId, it.totalPlays) } shouldBe
                        listOf(Triple("u-alice", "ext-alice", 1L), Triple("u-bob", "ext-bob", 1L))

                    // USER only sees their own watch history
                    val aliceStats =
                        MiruJson.decodeFromString<MediaStatsResponse>(
                            client
                                .get("/api/v1/media/12345/stats?days=1,30,0") {
                                    cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    aliceStats.windows.associate { it.days to it.totalPlays } shouldBe mapOf(1 to 1L, 30 to 1L, 0 to 1L)
                    aliceStats.users.map { it.userId } shouldBe listOf("u-alice")

                    // Invalid days -> 400
                    client
                        .get("/api/v1/media/12345/stats?days=-5") {
                            cookie(SESSION_COOKIE_NAME, admin.signedToken)
                        }.status shouldBe HttpStatusCode.BadRequest
                }
            }
        }

        test("getMediaChildren never falls back to another server adapter when resolved server disappears mid-request") {
            createHarness().use { harness ->
                var srv2Called = false
                var srv1Available = true
                val srv1Adapter =
                    object : app.hononeko.miru.adapter.MediaServerAdapter, app.hononeko.miru.adapter.MediaDetailsCapability {
                        override val serverType: String = "plex"
                        override suspend fun checkHealth() = error("unused")
                        override suspend fun fetchActiveSessions() = error("unused")
                        override suspend fun fetchMediaDetails(ratingKey: String) =
                            arrow.core.Either.Right(
                                app.hononeko.miru.adapter.MediaItemDetails(
                                    ratingKey = ratingKey,
                                    mediaType = app.hononeko.miru.adapter.MediaType.SHOW,
                                    title = "Severance",
                                    librarySectionId = "2",
                                ),
                            ).also {
                                // Simulate concurrent server removal after details lookup & section RBAC
                                srv1Available = false
                            }
                        override suspend fun fetchArtwork(path: String, width: Int?, height: Int?) = error("unused")
                        override fun mediaArtworkPath(ratingKey: String, isBackdrop: Boolean): String? = null
                    }
                val srv2Adapter =
                    object : app.hononeko.miru.adapter.MediaServerAdapter, app.hononeko.miru.adapter.MediaDetailsCapability {
                        override val serverType: String = "plex"
                        override suspend fun checkHealth() = error("unused")
                        override suspend fun fetchActiveSessions() = error("unused")
                        override suspend fun fetchMediaDetails(ratingKey: String) = error("unused")
                        override suspend fun fetchMediaChildren(ratingKey: String, allLeaves: Boolean) =
                            arrow.core.Either.Right(emptyList<app.hononeko.miru.adapter.MediaItemDetails>()).also {
                                srv2Called = true
                            }
                        override suspend fun fetchArtwork(path: String, width: Int?, height: Int?) = error("unused")
                        override fun mediaArtworkPath(ratingKey: String, isBackdrop: Boolean): String? = null
                    }
                val raceResolver =
                    object : app.hononeko.miru.adapter.ServerAdapterResolver {
                        override suspend fun adapterForServer(serverId: String?): app.hononeko.miru.adapter.MediaServerAdapter? =
                            when (serverId) {
                                "srv-1" -> if (srv1Available) srv1Adapter else null
                                "srv-2" -> srv2Adapter
                                else -> null
                            }

                        override suspend fun activeServerAdapters(): List<Pair<String?, app.hononeko.miru.adapter.MediaServerAdapter>> =
                            listOfNotNull(
                                if (srv1Available) "srv-1" to srv1Adapter else null,
                                "srv-2" to srv2Adapter,
                            )
                    }

                val service =
                    MediaDetailsService(
                        adapterResolver = raceResolver,
                        playbackHistoryRepository = harness.historyRepo,
                        libraryRepository = harness.libraryRepo,
                        mediaServerRepository = harness.serverRepo,
                        userRepository = harness.userRepo,
                    )
                val adminPrincipal =
                    app.hononeko.miru.auth.MiruPrincipal(
                        accountId = "acct-admin",
                        username = "admin",
                        role = MiruRole.ADMIN,
                        authSource = app.hononeko.miru.auth.AuthSource.SESSION_COOKIE,
                    )
                val err = service.getMediaChildren(adminPrincipal, ratingKey = "54000", serverId = "srv-1").leftOrNull()
                (err is app.hononeko.miru.domain.error.MiruError.NotFound) shouldBe true
                srv2Called shouldBe false
            }
        }

        test("GET /api/v1/media/{ratingKey} surfaces RBAC-scoped Seerr provenance and externalUrl deep-links only when enabled") {
            createHarness().use { harness ->
                seedMediaHistory(harness)
                val nowMs = FIXED_NOW_MS
                val externalIntegrationRepo =
                    app.hononeko.miru.persistence.exposed.ExposedExternalIntegrationRepository(harness.dbHandle)
                val mediaRequestRepo =
                    app.hononeko.miru.persistence.exposed.ExposedMediaRequestRepository(harness.dbHandle)
                val accountRepo =
                    app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository(harness.dbHandle)

                // Seed media_items_cache so Canonical Media Graph resolves movie (12345) & show (54000) -> episode (54321)
                harness.libraryRepo
                    .upsertMediaItems(
                        listOf(
                            MediaItemCacheRecord(
                                serverId = "srv-1",
                                sectionKey = "1",
                                ratingKey = "12345",
                                mediaType = "movie",
                                title = "Spirited Away",
                                year = 2001,
                                providerGuid = "tmdb://129",
                                addedAtMs = nowMs - 100_000L,
                                updatedAtMs = nowMs,
                            ),
                            MediaItemCacheRecord(
                                serverId = "srv-1",
                                sectionKey = "2",
                                ratingKey = "54321",
                                grandparentRatingKey = "54000",
                                mediaType = "episode",
                                title = "Ozymandias",
                                grandparentTitle = "Breaking Bad",
                                year = 2013,
                                grandparentProviderGuid = "tmdb://1396",
                                addedAtMs = nowMs - 100_000L,
                                updatedAtMs = nowMs,
                            ),
                        ),
                    ).shouldBeRight()

                val showEntityId =
                    harness.libraryRepo
                        .resolveMediaEntityIdsByExternalGuids("show", listOf("tmdb://1396"))
                        .shouldBeRight()["tmdb://1396"]
                        .shouldNotBeNull()

                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-strong-password-1").shouldBeRight()
                val aliceAccount =
                    harness.authService
                        .createAccount(
                            username = "alice",
                            password = "Alice-strong-password-1",
                            role = MiruRole.USER,
                            linkedMediaUserIds = setOf("u-alice"),
                        ).shouldBeRight()
                val bobAccount =
                    harness.authService
                        .createAccount(
                            username = "bob",
                            password = "Bob-strong-password-1",
                            role = MiruRole.USER,
                            linkedMediaUserIds = setOf("u-bob"),
                        ).shouldBeRight()
                harness.libraryRepo
                    .replaceUserLibraryAccess(
                        "srv-1",
                        listOf(
                            UserLibraryAccessRecord("srv-1", "101", allLibraries = true, updatedAtMs = nowMs),
                            UserLibraryAccessRecord("srv-1", "102", allLibraries = true, updatedAtMs = nowMs),
                        ),
                    ).shouldBeRight()
                val aliceLogin = harness.authService.login("alice", "Alice-strong-password-1").shouldBeRight()
                val bobLogin = harness.authService.login("bob", "Bob-strong-password-1").shouldBeRight()

                mediaRequestRepo
                    .upsertBatch(
                        listOf(
                            app.hononeko.miru.persistence.model.MediaRequestCacheRecord(
                                id = "seerr-int-seerr-1-801",
                                sourceType = "seerr",
                                sourceInstanceId = "int-seerr-1",
                                externalRequestId = "801",
                                requestStatus = app.hononeko.miru.requests.CanonicalRequestStatus.COMPLETED,
                                mediaStatus = app.hononeko.miru.requests.CanonicalMediaAvailabilityStatus.AVAILABLE,
                                is4k = true,
                                mediaType = app.hononeko.miru.canonical.CanonicalRequestMediaType.TV,
                                tmdbId = 1396L,
                                mediaEntityId = showEntityId,
                                miruUserId = "u-alice",
                                miruAccountId = aliceAccount.account.id,
                                requesterDisplayName = "Alice Seerr",
                                requestedAtMs = nowMs - 50_000L,
                                availableAtMs = nowMs - 40_000L,
                                syncedAtMs = nowMs,
                            ),
                        ),
                    ).shouldBeRight()

                externalIntegrationRepo
                    .upsert(
                        app.hononeko.miru.persistence.model.ExternalIntegrationRecord(
                            id = "int-seerr-1",
                            integrationType = app.hononeko.miru.integration.IntegrationType.SEERR,
                            baseUrl = "http://seerr-internal:5055",
                            configJson = """{"externalUrl":"https://requests.example.com","showExternalUrlToViewers":false}""",
                            enabled = true,
                            createdAtMs = nowMs,
                            updatedAtMs = nowMs,
                        ),
                    ).shouldBeRight()

                val sourceRegistry =
                    object : app.hononeko.miru.requests.CanonicalRequestSourceRegistry {
                        override suspend fun availability() =
                            arrow.core.Either.Right(
                                app.hononeko.miru.canonical.CanonicalSourceAvailability(
                                    configuredSourceCount = 1,
                                    enabledSourceCount = 1,
                                ),
                            )

                        override suspend fun listSources() =
                            arrow.core.Either.Right(
                                listOf(
                                    io.mockk.mockk<app.hononeko.miru.requests.CanonicalRequestProvider>(relaxed = true) {
                                        io.mockk.every { isEnabled } returns true
                                        io.mockk.every { source } returns
                                            app.hononeko.miru.canonical.CanonicalSourceRef(
                                                providerType = "seerr",
                                                instanceId = "int-seerr-1",
                                                displayName = "Seerr",
                                            )
                                    },
                                ),
                            )

                        override suspend fun findSource(
                            providerType: String,
                            instanceId: String,
                        ) = arrow.core.Either.Right(null)
                    }
                val resolverEnabled =
                    app.hononeko.miru.service.MediaSeerrContextResolver(
                        externalIntegrationRepository = externalIntegrationRepo,
                        mediaRequestRepository = mediaRequestRepo,
                        canonicalRequestSourceRegistry = sourceRegistry,
                        userRepository = harness.userRepo,
                        authAccountRepository = accountRepo,
                        seerrIntegrationEnabled = true,
                    )
                val plexAdapter =
                    PlexMediaServerAdapter(
                        config = PlexConfig(baseUrl = PLEX_SECRET_URL, token = PLEX_SECRET_TOKEN),
                        httpClient =
                            createPlexHttpClient(
                                engine =
                                    MockEngine { req ->
                                        val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                                        when (req.url.encodedPath) {
                                            "/library/metadata/12345" ->
                                                respond(PlexFixtures.movieMetadataDetailsJson, HttpStatusCode.OK, jsonHeaders)
                                            "/library/metadata/54321" ->
                                                respond(PlexFixtures.episodeMetadataDetailsJson, HttpStatusCode.OK, jsonHeaders)
                                            "/library/metadata/54300" ->
                                                respond(PlexFixtures.seasonMetadataDetailsJson, HttpStatusCode.OK, jsonHeaders)
                                            "/library/metadata/54000" ->
                                                respond(PlexFixtures.showMetadataDetailsJson, HttpStatusCode.OK, jsonHeaders)
                                            else -> respond("missing", HttpStatusCode.NotFound)
                                        }
                                    },
                            ),
                    )
                val enabledService =
                    MediaDetailsService(
                        adapterResolver = ServerAdapterResolver.single(plexAdapter, serverId = "srv-1"),
                        playbackHistoryRepository = harness.historyRepo,
                        libraryRepository = harness.libraryRepo,
                        mediaServerRepository = harness.serverRepo,
                        userRepository = harness.userRepo,
                        authAccountRepository = accountRepo,
                        seerrContextResolver = resolverEnabled,
                    )

                testApplication {
                    application {
                        miruModule(
                            config = harness.appConfig,
                            auth = AuthRouteDeps(authService = harness.authService),
                            media = MediaRouteDeps(mediaDetailsService = enabledService),
                        )
                    }

                    // ADMIN on episode 54321 -> resolves parent show TMDB 1396, seerrUrl, and Alice's 4K request
                    val adminEp =
                        MiruJson.decodeFromString<MediaDetailsResponse>(
                            client.get("/api/v1/media/54321?serverId=srv-1") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    adminEp.seerr.shouldNotBeNull().apply {
                        seerrUrl shouldBe "https://requests.example.com/tv/1396"
                        tmdbId shouldBe 1396L
                        requests.size shouldBe 1
                        requests[0].requestId shouldBe 801L
                        requests[0].is4k shouldBe true
                        requests[0].miruAccountId shouldBe aliceAccount.account.id
                    }

                    // ADMIN on non-requested movie 12345 -> still receives seerrUrl with empty requests
                    val adminMovie =
                        MiruJson.decodeFromString<MediaDetailsResponse>(
                            client.get("/api/v1/media/12345?serverId=srv-1") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    adminMovie.seerr.shouldNotBeNull().apply {
                        seerrUrl shouldBe "https://requests.example.com/movie/129"
                        requests shouldBe emptyList()
                    }

                    // USER Alice (showExternalUrlToViewers=false) -> sees own request, seerrUrl is null
                    val aliceEp =
                        MiruJson.decodeFromString<MediaDetailsResponse>(
                            client.get("/api/v1/media/54321?serverId=srv-1") {
                                cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                            }.bodyAsText(),
                        )
                    aliceEp.seerr.shouldNotBeNull().apply {
                        seerrUrl.shouldBeNull()
                        requests.size shouldBe 1
                        requests[0].requestedByViewer shouldBe true
                        requests[0].miruAccountId.shouldBeNull()
                    }

                    // USER Bob (showExternalUrlToViewers=false, not requester) -> seerr is null completely
                    val bobEpHidden =
                        MiruJson.decodeFromString<MediaDetailsResponse>(
                            client.get("/api/v1/media/54321?serverId=srv-1") {
                                cookie(SESSION_COOKIE_NAME, bobLogin.signedToken)
                            }.bodyAsText(),
                        )
                    bobEpHidden.seerr.shouldBeNull()

                    // Enable showExternalUrlToViewers=true -> Bob receives seerrUrl (0 requests), Alice receives both
                    externalIntegrationRepo
                        .upsert(
                            app.hononeko.miru.persistence.model.ExternalIntegrationRecord(
                                id = "int-seerr-1",
                                integrationType = app.hononeko.miru.integration.IntegrationType.SEERR,
                                baseUrl = "http://seerr-internal:5055",
                                configJson = """{"externalUrl":"https://requests.example.com","showExternalUrlToViewers":true}""",
                                enabled = true,
                                createdAtMs = nowMs,
                                updatedAtMs = nowMs,
                            ),
                        ).shouldBeRight()

                    val bobEpShown =
                        MiruJson.decodeFromString<MediaDetailsResponse>(
                            client.get("/api/v1/media/54321?serverId=srv-1") {
                                cookie(SESSION_COOKIE_NAME, bobLogin.signedToken)
                            }.bodyAsText(),
                        )
                    bobEpShown.seerr.shouldNotBeNull().apply {
                        seerrUrl shouldBe "https://requests.example.com/tv/1396"
                        requests shouldBe emptyList()
                    }
                    bobAccount.account.id.shouldNotBeNull()
                }

                // When Seerr feature is disabled (default harness without seerrContextResolver), seerr is always null
                testApplication {
                    setupApp(harness)
                    val disabledEp =
                        MiruJson.decodeFromString<MediaDetailsResponse>(
                            client.get("/api/v1/media/54321?serverId=srv-1") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    disabledEp.seerr.shouldBeNull()
                }
            }
        }
    })
