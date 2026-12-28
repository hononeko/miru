package app.hononeko.miru.http

import app.hononeko.miru.MiruJson
import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.analytics.patterns.CURRENT_DETECTOR_VERSION
import app.hononeko.miru.persistence.exposed.ExposedWrappedSnapshotRepository
import app.hononeko.miru.analytics.persistence.WrappedSnapshotRecord
import app.hononeko.miru.analytics.service.StoredWrappedPattern
import app.hononeko.miru.analytics.service.StoredWrappedPatternMediaRef
import app.hononeko.miru.analytics.service.WrappedPatternsSnapshotPayload
import app.hononeko.miru.analytics.http.ClientStatsResponse
import app.hononeko.miru.analytics.http.DailyMediaResponse
import app.hononeko.miru.analytics.http.HeatmapStatsResponse
import app.hononeko.miru.analytics.http.HistoryDetailResponse
import app.hononeko.miru.analytics.http.HistoryFilterOptionsResponse
import app.hononeko.miru.analytics.http.HistoryListResponse
import app.hononeko.miru.analytics.http.OverviewStatsResponse
import app.hononeko.miru.analytics.http.UserStatsResponse
import app.hononeko.miru.analytics.http.WrappedStatsResponse
import app.hononeko.miru.analytics.service.AnalyticsServices
import app.hononeko.miru.analytics.service.StatsOverviewService
import app.hononeko.miru.createAnalyticsServices
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.http.auth.SESSION_COOKIE_NAME
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.model.HourlyPlayBucket
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.LibrarySnapshotRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserPreferencesRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.repository.PlaybackHistoryRepository
import arrow.core.Either
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.maps.shouldContainKey
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.parameter
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsBytes
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.io.ByteArrayInputStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.zip.GZIPInputStream
import app.hononeko.miru.domain.error.ProblemDetails
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.StreamingRouteDeps

private class HistoryTestHarness(
    val tempDir: Path,
    val dbHandle: DatabaseHandle,
    val serverRepo: ExposedMediaServerRepository,
    val userRepo: ExposedUserRepository,
    val historyRepo: ExposedPlaybackHistoryRepository,
    val libraryRepo: ExposedLibraryRepository,
    val wrappedSnapshotRepo: ExposedWrappedSnapshotRepository,
    val authService: AuthService,
    val analyticsServices: AnalyticsServices,
    val appConfig: AppConfig,
) : AutoCloseable {
    override fun close() {
        dbHandle.close()
        tempDir.toFile().deleteRecursively()
    }
}

private val FIXED_NOW_MS = Instant.parse("2026-04-15T12:00:00Z").toEpochMilli()

private fun createHistoryHarness(
    authMode: AuthMode = AuthMode.LOCAL,
    clock: () -> Long = { FIXED_NOW_MS },
    adapterResolverProvider: () -> app.hononeko.miru.adapter.ServerAdapterResolver? = { null },
): HistoryTestHarness {
    val dir = Files.createTempDirectory("miru-history-routes-test-")
    val dbPath = dir.resolve("miru-history.db").toString()
    val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
    val userRepo = ExposedUserRepository(handle)
    val historyRepo = ExposedPlaybackHistoryRepository(handle)
    val accountRepo = ExposedAuthAccountRepository(handle)
    val serverRepo = ExposedMediaServerRepository(handle)
    val libraryRepo = ExposedLibraryRepository(handle)
    val wrappedSnapshotRepo = ExposedWrappedSnapshotRepository(handle)
    val preferencesRepo = ExposedUserPreferencesRepository(handle)
    val authConfig =
        AuthConfig(
            mode = authMode,
            sessionSecret = "super-secret-session-signing-key-32-chars",
        )
    val authService =
        AuthService(
            accountRepository = accountRepo,
            sessionRepository = ExposedAuthSessionRepository(handle),
            apiKeyRepository = ExposedApiKeyRepository(handle),
            userRepository = userRepo,
            passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
            authConfig = authConfig,
            preferencesRepository = preferencesRepo,
            clock = clock,
        )
    val analyticsServices =
        createAnalyticsServices(
            playbackHistoryRepository = historyRepo,
            userRepository = userRepo,
            clock = clock,
            mediaServerRepository = serverRepo,
            accountRepository = accountRepo,
            statsCache = StatsResultCache(),
            libraryRepository = libraryRepo,
            userPreferencesRepository = preferencesRepo,
            wrappedSnapshotRepository = wrappedSnapshotRepo,
            adapterResolverProvider = adapterResolverProvider,
            featurePolicy = MediaFeaturePolicy.ALL_ENABLED,
        )
    val appConfig =
        AppConfig(
            server = ServerConfig(host = "127.0.0.1", port = 8080),
            database = DatabaseConfig.Sqlite(dbPath),
            session = SessionConfig(),
            auth = authConfig,
        )
    return HistoryTestHarness(
        tempDir = dir,
        dbHandle = handle,
        serverRepo = serverRepo,
        userRepo = userRepo,
        historyRepo = historyRepo,
        libraryRepo = libraryRepo,
        wrappedSnapshotRepo = wrappedSnapshotRepo,
        authService = authService,
        analyticsServices = analyticsServices,
        appConfig = appConfig,
    )
}

private fun ApplicationTestBuilder.setupApp(harness: HistoryTestHarness) {
    application {
        miruModule(
            config = harness.appConfig,
            auth = AuthRouteDeps(authService = harness.authService),
            streaming = StreamingRouteDeps(analyticsServices = harness.analyticsServices),
        )
    }
}

private suspend fun seedUsersAndHistory(harness: HistoryTestHarness) {
    harness.serverRepo
        .upsert(
            MediaServerRecord(
                id = "srv-1",
                name = "Main Plex",
                serverType = "PLEX",
                machineId = "mach-1",
                baseUrl = "http://plex.local:32400",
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

    buildSeedHistoryRecords().forEach { harness.historyRepo.insert(it).shouldBeRight() }
}

private fun buildSeedHistoryRecords(): List<PlaybackHistoryRecord> =
    buildSeedMovieRecords() + buildSeedEpisodeRecords()

private fun buildSeedMovieRecords(): List<PlaybackHistoryRecord> =
    listOf(
        historyMovieRecord(
            id = "hist-1",
            userId = "u-alice",
            ratingKey = "mov-1",
            title = "Spirited Away",
            year = 2001,
            thumbPath = "/library/metadata/mov-1/thumb",
            watchedDurationSec = 7_200,
            pausedDurationSec = 45,
            completionPercent = 96.0,
            streamTech =
                StreamTechRecord(
                    streamDecision = "direct_play",
                    videoDecision = "directplay",
                    audioDecision = "directplay",
                    hwTranscode = false,
                    videoCodec = "hevc",
                    audioCodec = "flac",
                    videoResolution = "1080p",
                    bandwidthKbps = 12_000,
                ),
            player =
                PlayerRecord(
                    playerName = "Living Room Apple TV",
                    playerPlatform = "tvOS",
                    playerProduct = "Plex for Apple TV",
                    playerMachineId = "atv-1",
                    ipAddress = "10.0.0.15",
                    location = "lan",
                ),
            startedAt = "2026-04-13T18:00:00Z",
            stoppedAt = "2026-04-13T20:05:00Z",
        ),
        historyMovieRecord(
            id = "hist-3",
            userId = "u-bob",
            ratingKey = "mov-1",
            title = "Spirited Away",
            year = 2001,
            thumbPath = null,
            watchedDurationSec = 3_000,
            pausedDurationSec = 0,
            completionPercent = 40.0,
            streamTech =
                StreamTechRecord(
                    streamDecision = "direct_stream",
                    videoDecision = "copy",
                    audioDecision = "transcode",
                    hwTranscode = false,
                    videoCodec = "hevc",
                    audioCodec = "aac",
                    videoResolution = "1080p",
                    bandwidthKbps = 8_000,
                ),
            player =
                PlayerRecord(
                    playerName = "Pixel 9",
                    playerPlatform = "Android",
                    playerProduct = "Plex for Android",
                    playerMachineId = "and-1",
                    ipAddress = "10.0.0.42",
                    location = "lan",
                ),
            startedAt = "2026-03-26T20:00:00Z",
            stoppedAt = "2026-03-26T20:50:00Z",
        ),
        historyMovieRecord(
            id = "hist-5",
            userId = "u-alice",
            ratingKey = "mov-2",
            title = "Akira",
            year = 1988,
            thumbPath = "/library/metadata/mov-2/thumb",
            watchedDurationSec = 7_440,
            pausedDurationSec = 0,
            completionPercent = 100.0,
            streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
            player = PlayerRecord(playerName = "Chrome", playerPlatform = "Web", playerProduct = "Plex Web"),
            startedAt = "2025-12-16T18:00:00Z",
            stoppedAt = "2025-12-16T20:04:00Z",
        ),
    )

private fun buildSeedEpisodeRecords(): List<PlaybackHistoryRecord> =
    listOf(
        historyEpisodeRecord(
            id = "hist-2",
            userId = "u-alice",
            ratingKey = "ep-1",
            title = "The Journey Begins",
            grandparentTitle = "Frieren",
            year = 2023,
            thumbPath = "/library/metadata/ep-1/thumb",
            librarySectionKey = "sec-anime",
            durationMs = 1_440_000L,
            viewOffsetMs = 1_400_000L,
            watchedDurationSec = 1_400,
            pausedDurationSec = 10,
            completionPercent = 97.2,
            streamTech =
                StreamTechRecord(
                    streamDecision = "transcode",
                    videoDecision = "transcode",
                    audioDecision = "copy",
                    hwTranscode = true,
                    videoCodec = "h264",
                    audioCodec = "aac",
                    videoResolution = "720p",
                    bandwidthKbps = 4_000,
                ),
            player =
                PlayerRecord(
                    playerName = "Chrome",
                    playerPlatform = "Web",
                    playerProduct = "Plex Web",
                    playerMachineId = "web-1",
                    ipAddress = "203.0.113.10",
                    location = "wan",
                ),
            startedAt = "2026-04-14T19:00:00Z",
            stoppedAt = "2026-04-14T19:25:00Z",
        ),
        historyEpisodeRecord(
            id = "hist-4",
            userId = "u-bob",
            ratingKey = "ep-2",
            title = "Pilot",
            grandparentTitle = "Andor",
            year = 2022,
            thumbPath = "/library/metadata/ep-2/thumb",
            librarySectionKey = "sec-tv",
            durationMs = 2_400_000L,
            viewOffsetMs = 2_350_000L,
            watchedDurationSec = 2_350,
            pausedDurationSec = 30,
            completionPercent = 98.0,
            streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
            player = PlayerRecord(playerName = "iPad", playerPlatform = "iOS", playerProduct = "Plex for iOS"),
            startedAt = "2026-02-14T21:00:00Z",
            stoppedAt = "2026-02-14T21:40:00Z",
        ),
    )

@Suppress("LongParameterList")
private fun historyMovieRecord(
    id: String,
    userId: String,
    ratingKey: String,
    title: String,
    year: Int,
    thumbPath: String?,
    watchedDurationSec: Int,
    pausedDurationSec: Int,
    completionPercent: Double,
    streamTech: StreamTechRecord,
    player: PlayerRecord,
    startedAt: String,
    stoppedAt: String,
    durationMs: Long = 7_500_000L,
): PlaybackHistoryRecord =
    PlaybackHistoryRecord(
        id = id,
        serverId = "srv-1",
        userId = userId,
        media =
            MediaMetadataRecord(
                ratingKey = ratingKey,
                mediaType = "movie",
                title = title,
                year = year,
                thumbPath = thumbPath,
                librarySectionKey = "sec-movies",
                durationMs = durationMs,
            ),
        viewOffsetMs = watchedDurationSec * 1_000L,
        watchedDurationSec = watchedDurationSec,
        pausedDurationSec = pausedDurationSec,
        completionPercent = completionPercent,
        isWatched = completionPercent >= 80.0,
        streamTech = streamTech,
        player = player,
        startedAtMs = Instant.parse(startedAt).toEpochMilli(),
        stoppedAtMs = Instant.parse(stoppedAt).toEpochMilli(),
    )

@Suppress("LongParameterList")
private fun historyEpisodeRecord(
    id: String,
    userId: String,
    ratingKey: String,
    title: String,
    grandparentTitle: String,
    year: Int,
    thumbPath: String?,
    librarySectionKey: String,
    durationMs: Long,
    viewOffsetMs: Long,
    watchedDurationSec: Int,
    pausedDurationSec: Int,
    completionPercent: Double,
    streamTech: StreamTechRecord,
    player: PlayerRecord,
    startedAt: String,
    stoppedAt: String,
): PlaybackHistoryRecord =
    PlaybackHistoryRecord(
        id = id,
        serverId = "srv-1",
        userId = userId,
        media =
            MediaMetadataRecord(
                ratingKey = ratingKey,
                mediaType = "episode",
                title = title,
                parentTitle = "Season 1",
                grandparentTitle = grandparentTitle,
                parentIndex = 1,
                mediaIndex = 1,
                year = year,
                thumbPath = thumbPath,
                librarySectionKey = librarySectionKey,
                durationMs = durationMs,
            ),
        viewOffsetMs = viewOffsetMs,
        watchedDurationSec = watchedDurationSec,
        pausedDurationSec = pausedDurationSec,
        completionPercent = completionPercent,
        isWatched = completionPercent >= 80.0,
        streamTech = streamTech,
        player = player,
        startedAtMs = Instant.parse(startedAt).toEpochMilli(),
        stoppedAtMs = Instant.parse(stoppedAt).toEpochMilli(),
    )

class HistoryStatsRoutesTest :
    FunSpec({
        test("rejects unauthenticated requests with 401 when auth mode is LOCAL") {
            createHistoryHarness().use { harness ->
                harness.authService.setupInitialAdmin("admin", "Admin-strong-password-123").shouldBeRight()
                testApplication {
                    setupApp(harness)
                    client.get("/api/v1/history").status shouldBe HttpStatusCode.Unauthorized
                    client.get("/api/v1/history/hist-1").status shouldBe HttpStatusCode.Unauthorized
                    client.get("/api/v1/stats/overview").status shouldBe HttpStatusCode.Unauthorized
                    client.get("/api/v1/stats/heatmap").status shouldBe HttpStatusCode.Unauthorized
                    client.get("/api/v1/stats/clients").status shouldBe HttpStatusCode.Unauthorized
                    client.get("/api/v1/stats/wrapped/2026").status shouldBe HttpStatusCode.Unauthorized
                    client.get("/api/v1/users/u-alice/stats").status shouldBe HttpStatusCode.Unauthorized
                }
            }
        }

        test("returns empty collections and zero metrics on empty dataset") {
            createHistoryHarness().use { harness ->
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-strong-password-123").shouldBeRight()
                testApplication {
                    setupApp(harness)

                    val historyResp =
                        client.get("/api/v1/history") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    historyResp.status shouldBe HttpStatusCode.OK
                    val historyBody = MiruJson.decodeFromString<HistoryListResponse>(historyResp.bodyAsText())
                    historyBody.items.shouldBeEmpty()
                    historyBody.totalCount shouldBe 0L
                    historyBody.totalPages shouldBe 0

                    val overviewResp =
                        client.get("/api/v1/stats/overview?range=all") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    overviewResp.status shouldBe HttpStatusCode.OK
                    val overview = MiruJson.decodeFromString<OverviewStatsResponse>(overviewResp.bodyAsText())
                    overview.totalPlays shouldBe 0L
                    overview.totalWatchDurationSec shouldBe 0L
                    overview.activeUsers shouldBe 0
                    overview.playsPerDay.shouldBeEmpty()
                    overview.topMovies.shouldBeEmpty()
                    overview.topShows.shouldBeEmpty()
                    overview.decisionBreakdown.directPlayPercent shouldBe 0.0
                }
            }
        }

        test("supports all filters, sorting, pagination, and detail endpoint for ADMIN") {
            createHistoryHarness().use { harness ->
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-strong-password-123").shouldBeRight()
                seedUsersAndHistory(harness)

                testApplication {
                    setupApp(harness)

                    // Filter by userId, mediaType, libraryId, decision, from/to, q
                    val filteredResp =
                        client.get(
                            "/api/v1/history?userId=u-alice&mediaType=episode&libraryId=sec-anime" +
                                "&decision=transcode&from=2026-04-14T00:00:00Z&to=2026-04-15T00:00:00Z&q=frieren",
                        ) {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    filteredResp.status shouldBe HttpStatusCode.OK
                    val filtered = MiruJson.decodeFromString<HistoryListResponse>(filteredResp.bodyAsText())
                    filtered.totalCount shouldBe 1L
                    filtered.totalPages shouldBe 1
                    filtered.items.single().let { item ->
                        item.id shouldBe "hist-2"
                        item.username shouldBe "alice"
                        item.displayName shouldBe "Alice"
                        item.thumbUrl shouldBe "/api/v1/media/ep-1/thumb?serverId=srv-1"
                        item.streamDecision shouldBe "transcode"
                        item.hwTranscode shouldBe true
                    }

                    // Sorting by title ascending + pagination
                    val sortedPage1Resp =
                        client.get("/api/v1/history?sortBy=title&sortDir=asc&page=1&pageSize=2") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    sortedPage1Resp.status shouldBe HttpStatusCode.OK
                    val sortedPage1 = MiruJson.decodeFromString<HistoryListResponse>(sortedPage1Resp.bodyAsText())
                    sortedPage1.totalCount shouldBe 5L
                    sortedPage1.totalPages shouldBe 3
                    sortedPage1.items.map { it.title } shouldContainExactly listOf("Akira", "Pilot")

                    // Sorting by watched_duration desc, completion_percent asc, started_at asc
                    val durationDesc =
                        MiruJson.decodeFromString<HistoryListResponse>(
                            client
                                .get("/api/v1/history?sortBy=watched_duration&sortDir=desc&pageSize=2") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.bodyAsText(),
                        )
                    durationDesc.items.map { it.id } shouldContainExactly listOf("hist-5", "hist-1")

                    val completionAsc =
                        MiruJson.decodeFromString<HistoryListResponse>(
                            client
                                .get("/api/v1/history?sortBy=completion_percent&sortDir=asc&pageSize=2") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.bodyAsText(),
                        )
                    completionAsc.items.map { it.id } shouldContainExactly listOf("hist-3", "hist-1")

                    val startedAsc =
                        MiruJson.decodeFromString<HistoryListResponse>(
                            client
                                .get("/api/v1/history?sortBy=started_at&sortDir=asc&pageSize=2") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.bodyAsText(),
                        )
                    startedAsc.items.map { it.id } shouldContainExactly listOf("hist-5", "hist-4")

                    // History detail endpoint
                    val detailResp =
                        client.get("/api/v1/history/hist-1") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    detailResp.status shouldBe HttpStatusCode.OK
                    val detail = MiruJson.decodeFromString<HistoryDetailResponse>(detailResp.bodyAsText())
                    detail.id shouldBe "hist-1"
                    detail.username shouldBe "alice"
                    detail.displayName shouldBe "Alice"
                    detail.media.thumbUrl shouldBe "/api/v1/media/mov-1/thumb?serverId=srv-1"
                    detail.streamTech.videoCodec shouldBe "hevc"
                    detail.streamTech.audioCodec shouldBe "flac"
                    detail.player.ipAddress shouldBe "10.0.0.15"
                    detail.pausedDurationSec shouldBe 45
                    detail.completionPercent shouldBe 96.0

                    // Missing record -> 404
                    val missingDetail =
                        client.get("/api/v1/history/does-not-exist") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    missingDetail.status shouldBe HttpStatusCode.NotFound
                    missingDetail.contentType()?.withoutParameters() shouldBe ContentType.Application.ProblemJson
                }
            }
        }

        test("computes overview and user stats across 7d, 30d, 90d, and all ranges") {
            createHistoryHarness().use { harness ->
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-strong-password-123").shouldBeRight()
                seedUsersAndHistory(harness)

                testApplication {
                    setupApp(harness)

                    val overview7d =
                        MiruJson.decodeFromString<OverviewStatsResponse>(
                            client
                                .get("/api/v1/stats/overview?range=7d") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.bodyAsText(),
                        )
                    overview7d.range shouldBe "7d"
                    overview7d.totalPlays shouldBe 2L
                    overview7d.totalWatchDurationSec shouldBe 8_600L
                    overview7d.activeUsers shouldBe 1
                    overview7d.playsPerDay.map { it.date to it.playCount } shouldContainExactly
                        listOf("2026-04-13" to 1L, "2026-04-14" to 1L)
                    overview7d.decisionBreakdown.directPlay shouldBe 1L
                    overview7d.decisionBreakdown.transcode shouldBe 1L
                    overview7d.decisionBreakdown.hwTranscode shouldBe 1L
                    overview7d.decisionBreakdown.directPlayPercent shouldBe 50.0
                    overview7d.decisionBreakdown.transcodePercent shouldBe 50.0
                    overview7d.decisionBreakdown.hwTranscodePercent shouldBe 50.0

                    val overview30d =
                        MiruJson.decodeFromString<OverviewStatsResponse>(
                            client
                                .get("/api/v1/stats/overview") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.bodyAsText(),
                        )
                    overview30d.range shouldBe "30d"
                    overview30d.totalPlays shouldBe 3L
                    overview30d.activeUsers shouldBe 2
                    overview30d.topMovies.single().let { movie ->
                        movie.ratingKey shouldBe "mov-1"
                        movie.title shouldBe "Spirited Away"
                        movie.playCount shouldBe 2L
                        movie.watchDurationSec shouldBe 10_200L
                        movie.thumbUrl shouldBe "/api/v1/media/mov-1/thumb?serverId=srv-1"
                    }
                    overview30d.topShows.single().let { show ->
                        show.title shouldBe "Frieren"
                        show.playCount shouldBe 1L
                        show.thumbUrl shouldBe "/api/v1/media/ep-1/thumb?serverId=srv-1"
                    }

                    val overview90d =
                        MiruJson.decodeFromString<OverviewStatsResponse>(
                            client
                                .get("/api/v1/stats/overview?range=90d") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.bodyAsText(),
                        )
                    overview90d.totalPlays shouldBe 4L

                    val overviewAll =
                        MiruJson.decodeFromString<OverviewStatsResponse>(
                            client
                                .get("/api/v1/stats/overview?range=all") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.bodyAsText(),
                        )
                    overviewAll.fromMs.shouldBeNull()
                    overviewAll.totalPlays shouldBe 5L

                    // User stats
                    val aliceStatsResp =
                        client.get("/api/v1/users/u-alice/stats?range=all") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    aliceStatsResp.status shouldBe HttpStatusCode.OK
                    val aliceStats = MiruJson.decodeFromString<UserStatsResponse>(aliceStatsResp.bodyAsText())
                    aliceStats.userId shouldBe "u-alice"
                    aliceStats.username shouldBe "alice"
                    aliceStats.totalPlays shouldBe 3L
                    aliceStats.topMovies shouldHaveSize 2
                    aliceStats.topShows shouldHaveSize 1
                    aliceStats.topPlatforms.map { it.platform to it.playCount } shouldContainExactly
                        listOf("Chrome" to 2L, "tvOS" to 1L)
                    aliceStats.topPlayerPlatforms.map { Triple(it.player, it.platform, it.playCount) } shouldContainExactly
                        listOf(
                            Triple("Plex Web", "Chrome", 2L),
                            Triple("Plex for Apple TV", "tvOS", 1L),
                        )
                    aliceStats.libraryBreakdown.map { it.librarySectionKey to it.playCount } shouldContainExactly
                        listOf("sec-movies" to 2L, "sec-anime" to 1L)

                    // Missing user -> 404
                    val missingUserResp =
                        client.get("/api/v1/users/u-missing/stats") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    missingUserResp.status shouldBe HttpStatusCode.NotFound
                }
            }
        }

        test("enforces USER RBAC scoping on history, detail, overview stats, and user stats") {
            createHistoryHarness().use { harness ->
                harness.authService.setupInitialAdmin("admin", "Admin-strong-password-123").shouldBeRight()
                seedUsersAndHistory(harness)

                val aliceAccount =
                    harness.authService
                        .createAccount(
                            username = "alice-user",
                            password = "Alice-strong-password-123",
                            role = MiruRole.USER,
                            linkedMediaUserIds = setOf("u-alice"),
                        ).shouldBeRight()
                val aliceApiKey =
                    harness.authService
                        .createApiKey(
                            accountId = aliceAccount.account.id,
                            name = "Alice Key",
                            role = MiruRole.USER,
                        ).shouldBeRight()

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

                    // Scoped history without userId only returns alice's plays
                    val aliceHistoryResp =
                        client.get("/api/v1/history") {
                            header("X-Api-Key", aliceApiKey.rawKey)
                        }
                    aliceHistoryResp.status shouldBe HttpStatusCode.OK
                    val aliceHistory = MiruJson.decodeFromString<HistoryListResponse>(aliceHistoryResp.bodyAsText())
                    aliceHistory.totalCount shouldBe 3L
                    aliceHistory.items.all { it.userId == "u-alice" } shouldBe true

                    // Querying another user's history returns 403
                    client
                        .get("/api/v1/history?userId=u-bob") {
                            header("X-Api-Key", aliceApiKey.rawKey)
                        }.status shouldBe HttpStatusCode.Forbidden

                    // Detail of own play succeeds, other user's play returns 403
                    client
                        .get("/api/v1/history/hist-1") {
                            header("X-Api-Key", aliceApiKey.rawKey)
                        }.status shouldBe HttpStatusCode.OK
                    client
                        .get("/api/v1/history/hist-3") {
                            header("X-Api-Key", aliceApiKey.rawKey)
                        }.status shouldBe HttpStatusCode.Forbidden

                    // Overview stats for USER only counts alice's plays
                    val aliceOverview =
                        MiruJson.decodeFromString<OverviewStatsResponse>(
                            client
                                .get("/api/v1/stats/overview?range=30d") {
                                    header("X-Api-Key", aliceApiKey.rawKey)
                                }.bodyAsText(),
                        )
                    aliceOverview.totalPlays shouldBe 2L
                    aliceOverview.activeUsers shouldBe 1

                    // User stats allowed for own linked user, forbidden for bob
                    client
                        .get("/api/v1/users/u-alice/stats") {
                            header("X-Api-Key", aliceApiKey.rawKey)
                        }.status shouldBe HttpStatusCode.OK
                    client
                        .get("/api/v1/users/u-bob/stats") {
                            header("X-Api-Key", aliceApiKey.rawKey)
                        }.status shouldBe HttpStatusCode.Forbidden

                    // Unlinked USER gets empty history & zero overview stats
                    val unlinkedHistory =
                        MiruJson.decodeFromString<HistoryListResponse>(
                            client
                                .get("/api/v1/history") {
                                    cookie(SESSION_COOKIE_NAME, unlinkedLogin.signedToken)
                                }.bodyAsText(),
                        )
                    unlinkedHistory.totalCount shouldBe 0L
                    unlinkedHistory.items.shouldBeEmpty()

                    val unlinkedOverview =
                        MiruJson.decodeFromString<OverviewStatsResponse>(
                            client
                                .get("/api/v1/stats/overview?range=all") {
                                    cookie(SESSION_COOKIE_NAME, unlinkedLogin.signedToken)
                                }.bodyAsText(),
                        )
                    unlinkedOverview.totalPlays shouldBe 0L
                    unlinkedOverview.totalWatchDurationSec shouldBe 0L
                    unlinkedOverview.activeUsers shouldBe 0
                    unlinkedOverview.playsPerDay.shouldBeEmpty()
                    unlinkedOverview.topMovies.shouldBeEmpty()
                    unlinkedOverview.topShows.shouldBeEmpty()
                    unlinkedOverview.decisionBreakdown.directPlay shouldBe 0L
                    unlinkedOverview.decisionBreakdown.directStream shouldBe 0L
                    unlinkedOverview.decisionBreakdown.transcode shouldBe 0L
                    unlinkedOverview.decisionBreakdown.directPlayPercent shouldBe 0.0

                    // Unlinked USER gets 403 on other user's filter, history details, and user stats
                    client
                        .get("/api/v1/history?userId=u-alice") {
                            cookie(SESSION_COOKIE_NAME, unlinkedLogin.signedToken)
                        }.status shouldBe HttpStatusCode.Forbidden
                    client
                        .get("/api/v1/history/hist-1") {
                            cookie(SESSION_COOKIE_NAME, unlinkedLogin.signedToken)
                        }.status shouldBe HttpStatusCode.Forbidden
                    client
                        .get("/api/v1/history/does-not-exist") {
                            cookie(SESSION_COOKIE_NAME, unlinkedLogin.signedToken)
                        }.status shouldBe HttpStatusCode.Forbidden
                    client
                        .get("/api/v1/users/u-alice/stats") {
                            cookie(SESSION_COOKIE_NAME, unlinkedLogin.signedToken)
                        }.status shouldBe HttpStatusCode.Forbidden
                }
            }
        }

        test("returns 400 ProblemDetails with field errors for invalid query parameters") {
            createHistoryHarness(authMode = AuthMode.NONE).use { harness ->
                seedUsersAndHistory(harness)
                testApplication {
                    setupApp(harness)

                    val invalidHistoryResp =
                        client.get(
                            "/api/v1/history?page=0&pageSize=500&mediaType=podcast" +
                                "&decision=invalid&from=not-a-date&to=bad-date&sortBy=unknown&sortDir=sideways",
                        )
                    invalidHistoryResp.status shouldBe HttpStatusCode.BadRequest
                    invalidHistoryResp.contentType()?.withoutParameters() shouldBe ContentType.Application.ProblemJson
                    val problem = MiruJson.decodeFromString<ProblemDetails>(invalidHistoryResp.bodyAsText())
                    val errors = problem.errors.shouldNotBeNull()
                    errors shouldContainKey "page"
                    errors shouldContainKey "pageSize"
                    errors shouldContainKey "mediaType"
                    errors shouldContainKey "decision"
                    errors shouldContainKey "from"
                    errors shouldContainKey "to"
                    errors shouldContainKey "sortBy"
                    errors shouldContainKey "sortDir"

                    // Non-integer page/pageSize and from > to
                    val badTypesResp =
                        client.get(
                            "/api/v1/history?page=abc&pageSize=xyz" +
                                "&from=2026-04-15T00:00:00Z&to=2026-04-01T00:00:00Z",
                        )
                    badTypesResp.status shouldBe HttpStatusCode.BadRequest
                    val badTypesErrors = MiruJson.decodeFromString<ProblemDetails>(badTypesResp.bodyAsText()).errors.shouldNotBeNull()
                    badTypesErrors shouldContainKey "page"
                    badTypesErrors shouldContainKey "pageSize"
                    badTypesErrors shouldContainKey "to"

                    // Invalid range on overview and user stats
                    val badOverviewRange = client.get("/api/v1/stats/overview?range=1y")
                    badOverviewRange.status shouldBe HttpStatusCode.BadRequest
                    val badOverviewErrors =
                        MiruJson.decodeFromString<ProblemDetails>(badOverviewRange.bodyAsText()).errors.shouldNotBeNull()
                    badOverviewErrors shouldContainKey "range"

                    val badUserRange = client.get("/api/v1/users/u-alice/stats?range=bad")
                    badUserRange.status shouldBe HttpStatusCode.BadRequest
                    val badUserErrors =
                        MiruJson.decodeFromString<ProblemDetails>(badUserRange.bodyAsText()).errors.shouldNotBeNull()
                    badUserErrors shouldContainKey "range"

                    for (unsupportedRange in listOf("invalid", "90d", "365d", "all")) {
                        val badHeatmapRange = client.get("/api/v1/stats/heatmap?range=$unsupportedRange")
                        badHeatmapRange.status shouldBe HttpStatusCode.BadRequest
                        MiruJson.decodeFromString<ProblemDetails>(badHeatmapRange.bodyAsText()).errors.shouldNotBeNull() shouldContainKey
                            "range"
                    }

                    val badClientsRange = client.get("/api/v1/stats/clients?range=invalid")
                    badClientsRange.status shouldBe HttpStatusCode.BadRequest
                    MiruJson.decodeFromString<ProblemDetails>(badClientsRange.bodyAsText()).errors.shouldNotBeNull() shouldContainKey
                        "range"

                    val badWrappedYear = client.get("/api/v1/stats/wrapped/not-a-year")
                    badWrappedYear.status shouldBe HttpStatusCode.BadRequest
                    MiruJson.decodeFromString<ProblemDetails>(badWrappedYear.bodyAsText()).errors.shouldNotBeNull() shouldContainKey
                        "year"

                    val badMetric = client.get("/api/v1/stats/clients?metric=invalid")
                    badMetric.status shouldBe HttpStatusCode.BadRequest
                    MiruJson.decodeFromString<ProblemDetails>(badMetric.bodyAsText()).errors.shouldNotBeNull() shouldContainKey
                        "metric"
                }
            }
        }

        test("accepts history pages and wrapped years at their limits, and rejects one past them with a 400") {
            createHistoryHarness(authMode = AuthMode.NONE).use { harness ->
                seedUsersAndHistory(harness)
                testApplication {
                    setupApp(harness)

                    suspend fun page(query: String): HistoryListResponse {
                        val response = client.get("/api/v1/history?$query")
                        response.shouldHaveStatus(HttpStatusCode.OK)
                        return MiruJson.decodeFromString<HistoryListResponse>(response.bodyAsText())
                    }

                    val total = page("").totalCount
                    page("pageSize=1").let { it.pageSize shouldBe 1; it.items shouldHaveSize 1 }
                    page("pageSize=100").let { it.pageSize shouldBe 100; it.items.size.toLong() shouldBe total }
                    page("page=1&pageSize=1").page shouldBe 1
                    // The last page whose offset is an Int: empty, but still counted
                    page("page=2147483647&pageSize=1").let { it.items.shouldBeEmpty(); it.totalCount shouldBe total }
                    page("from=2026-04-15T00:00:00Z&to=2026-04-15T00:00:00Z").totalCount shouldBe 0L

                    val rejected =
                        listOf(
                            "pageSize=0" to "pageSize",
                            "pageSize=101" to "pageSize",
                            "pageSize=-1" to "pageSize",
                            "pageSize=2147483648" to "pageSize",
                            "page=0" to "page",
                            "page=-1" to "page",
                            "page=1.5" to "page",
                            "page=2147483648" to "page",
                            "page=2147483647&pageSize=2" to "page",
                            "from=%2B1000000000-01-01T00:00:00Z" to "from",
                            "to=-1000000000-01-01T00:00:00Z" to "to",
                            "from=2026-04-15T00:00:00.001Z&to=2026-04-15T00:00:00Z" to "to",
                        )
                    for ((query, field) in rejected) {
                        client.get("/api/v1/history?$query").shouldBeProblem(field = field)
                    }

                    for (year in listOf(1970, 2100)) {
                        client.get("/api/v1/stats/wrapped/$year").shouldHaveStatus(HttpStatusCode.OK)
                    }
                    for (year in listOf("1969", "2101", "-1", "2026.0", "99999999999")) {
                        client.get("/api/v1/stats/wrapped/$year").shouldBeProblem(field = "year")
                    }
                }
            }
        }

        test("breaks user stats down by library, without a section key for plays whose section is not known") {
            createHistoryHarness().use { harness ->
                seedUsersAndHistory(harness)
                val unknownSection = harness.historyRepo.findById("hist-1").shouldBeRight().shouldNotBeNull()
                for ((id, sectionKey) in listOf("no-section" to null, "blank-section" to " ")) {
                    harness.historyRepo
                        .insert(
                            unknownSection.copy(
                                id = id,
                                media = unknownSection.media.copy(librarySectionKey = sectionKey),
                                externalImportKey = null,
                            ),
                        ).shouldBeRight()
                }
                val admin = MiruPrincipal(accountId = "acc-admin", username = "admin", role = MiruRole.ADMIN)

                val stats =
                    harness.analyticsServices.statsOverview
                        .getUserStats(principal = admin, userId = "u-alice", rangeRaw = "all")
                        .shouldBeRight()
                val unknown = stats.libraryBreakdown.filter { it.librarySectionKey == null }
                unknown.map { it.playCount } shouldContainExactly listOf(2L)
                MiruJson.encodeToString(unknown.single()).contains("librarySectionKey") shouldBe false
                stats.libraryBreakdown.sumOf { it.playCount } shouldBe stats.totalPlays
                stats.decisionBreakdown.total shouldBe stats.totalPlays
            }
        }

        test("leaves heatmap samples outside its days out, whatever the repository returns") {
            createHistoryHarness().use { harness ->
                val dayMs = 86_400_000L
                val firstDayMs = Instant.parse("2026-04-09T00:00:00Z").toEpochMilli()
                val endMs = firstDayMs + 7 * dayMs
                val unfiltered =
                    object : PlaybackHistoryRepository by harness.historyRepo {
                        override suspend fun aggregatePlaysByUtcHour(
                            serverId: String?,
                            userIds: Set<String>?,
                            fromMs: Long?,
                            toMs: Long?,
                        ): Either<MiruError.PersistenceError, List<HourlyPlayBucket>> {
                            val hourMs = 3_600_000L
                            // 2^32 days away is day 0 again when truncated to an Int
                            val outside =
                                listOf(Long.MIN_VALUE, firstDayMs - 1, endMs, firstDayMs + (1L shl 32) * dayMs, Long.MAX_VALUE)
                                    .map { HourlyPlayBucket(Math.floorDiv(it, hourMs), playCount = 1L, watchDurationSec = 999L) }
                            val inside =
                                listOf(
                                    HourlyPlayBucket(firstDayMs / hourMs, playCount = 1L, watchDurationSec = 60L),
                                    HourlyPlayBucket((endMs - 1) / hourMs, playCount = 1L, watchDurationSec = 30L),
                                )
                            return (outside + inside).right()
                        }
                    }
                val service = StatsOverviewService(unfiltered, harness.userRepo, clock = { FIXED_NOW_MS })
                val admin = MiruPrincipal(accountId = "acc-admin", username = "admin", role = MiruRole.ADMIN)

                val heatmap = service.getHeatmapStats(principal = admin, rangeRaw = "7d").shouldBeRight()
                heatmap.totalPlays shouldBe 2L
                heatmap.totalWatchDurationSec shouldBe 90L
                heatmap.cells.filter { it.playCount > 0 }.map { Triple(it.date, it.hour, it.playCount) } shouldContainExactly
                    listOf(Triple("2026-04-09", 0, 1L), Triple("2026-04-15", 23, 1L))
            }
        }

        test("computes heatmap, client breakdowns, user completion/binge/rewatched metrics, and annual wrapped stats with RBAC") {
            createHistoryHarness().use { harness ->
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-strong-password-123").shouldBeRight()
                seedUsersAndHistory(harness)

                // Add a rewatch for Alice on Spirited Away (mov-1) so mostRewatched is populated
                harness.historyRepo
                    .insert(
                        historyMovieRecord(
                            id = "hist-6",
                            userId = "u-alice",
                            ratingKey = "mov-1",
                            title = "Spirited Away",
                            year = 2001,
                            thumbPath = "/library/metadata/mov-1/thumb",
                            watchedDurationSec = 7_500,
                            pausedDurationSec = 0,
                            completionPercent = 100.0,
                            streamTech =
                                StreamTechRecord(
                                    streamDecision = "direct_play",
                                    videoDecision = "directplay",
                                    audioDecision = "directplay",
                                    hwTranscode = false,
                                    videoCodec = "hevc",
                                    audioCodec = "flac",
                                    videoResolution = "1080p",
                                    bandwidthKbps = 12_000,
                                ),
                            player =
                                PlayerRecord(
                                    playerName = "Living Room Apple TV",
                                    playerPlatform = "tvOS",
                                    playerProduct = "Plex for Apple TV",
                                    playerMachineId = "atv-1",
                                ),
                            startedAt = "2026-04-12T18:00:00Z",
                            stoppedAt = "2026-04-12T20:05:00Z",
                        ),
                    ).shouldBeRight()

                val aliceAccount =
                    harness.authService
                        .createAccount(
                            username = "alice-viewer",
                            password = "Alice-strong-password-123",
                            role = MiruRole.USER,
                            linkedMediaUserIds = setOf("u-alice"),
                        ).shouldBeRight()
                val aliceKey =
                    harness.authService
                        .createApiKey(
                            accountId = aliceAccount.account.id,
                            name = "Alice Viewer Key",
                            role = MiruRole.USER,
                        ).shouldBeRight()

                testApplication {
                    setupApp(harness)

                    // 1. Heatmap endpoint (default range = 7d, 30d, RBAC)
                    val heatmapResp =
                        client.get("/api/v1/stats/heatmap") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    heatmapResp.status shouldBe HttpStatusCode.OK
                    val heatmap = MiruJson.decodeFromString<HeatmapStatsResponse>(heatmapResp.bodyAsText())
                    heatmap.range shouldBe "7d"
                    heatmap.totalPlays shouldBe 3L
                    heatmap.cells shouldHaveSize 7 * 24
                    heatmap.cells.first().date shouldBe "2026-04-09"
                    heatmap.cells.last().date shouldBe "2026-04-15"
                    heatmap.maxCellPlays shouldBe 1L
                    heatmap.peakDate shouldBe "2026-04-12"
                    heatmap.peakDayName shouldBe "Sun"
                    heatmap.peakHour shouldBe 20

                    val heatmap30 =
                        MiruJson.decodeFromString<HeatmapStatsResponse>(
                            client
                                .get("/api/v1/stats/heatmap?range=30d") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.bodyAsText(),
                        )
                    heatmap30.range shouldBe "30d"
                    heatmap30.totalPlays shouldBe 4L
                    heatmap30.cells shouldHaveSize 30 * 24

                    val aliceHeatmap =
                        MiruJson.decodeFromString<HeatmapStatsResponse>(
                            client
                                .get("/api/v1/stats/heatmap?range=30d") {
                                    header("X-Api-Key", aliceKey.rawKey)
                                }.bodyAsText(),
                        )
                    aliceHeatmap.totalPlays shouldBe 3L
                    client
                        .get("/api/v1/stats/heatmap?userId=u-bob") {
                            header("X-Api-Key", aliceKey.rawKey)
                        }.status shouldBe HttpStatusCode.Forbidden

                    // 2. Clients & codec breakdown endpoint
                    val clientsResp =
                        client.get("/api/v1/stats/clients?range=90d") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    clientsResp.status shouldBe HttpStatusCode.OK
                    val clients = MiruJson.decodeFromString<ClientStatsResponse>(clientsResp.bodyAsText())
                    clients.range shouldBe "90d"
                    clients.totalPlays shouldBe 5L
                    clients.transcodeOrRemuxPlays shouldBe 2L
                    clients.players.first().name shouldBe "Plex for Apple TV"
                    clients.players.first().playCount shouldBe 2L
                    clients.platforms.first().name shouldBe "tvOS"
                    clients.videoCodecs.first { it.name == "HEVC" }.playCount shouldBe 3L
                    clients.audioCodecs.map { it.name }.toSet() shouldBe setOf("AAC", "FLAC", "Unknown")
                    clients.transcodeReasons.map { it.name to it.playCount } shouldContainExactly
                        listOf("Audio Transcode" to 1L, "Video Transcode" to 1L)

                    val clientsDuration =
                        MiruJson.decodeFromString<ClientStatsResponse>(
                            client
                                .get("/api/v1/stats/clients?range=90d&metric=duration") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.bodyAsText(),
                        )
                    clientsDuration.players.first().name shouldBe "Plex for Apple TV"
                    clientsDuration.players.first().watchDurationSec shouldBe 14_700L
                    clientsDuration.players.first().percent shouldBe 68.53

                    client
                        .get("/api/v1/stats/clients?userId=u-bob") {
                            header("X-Api-Key", aliceKey.rawKey)
                        }.status shouldBe HttpStatusCode.Forbidden

                    // 3. User stats completion, binge streak, and mostRewatched
                    val aliceUserStats =
                        MiruJson.decodeFromString<UserStatsResponse>(
                            client
                                .get("/api/v1/users/u-alice/stats?range=90d") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.bodyAsText(),
                        )
                    aliceUserStats.totalPlays shouldBe 3L
                    aliceUserStats.completedPlays shouldBe 3L
                    aliceUserStats.averageCompletionPercent shouldBe 97.73
                    aliceUserStats.longestBingeStreakDays shouldBe 3
                    aliceUserStats.maxDailyPlays shouldBe 1
                    aliceUserStats.mostRewatched.single().let { item ->
                        item.ratingKey shouldBe "mov-1"
                        item.title shouldBe "Spirited Away"
                        item.playCount shouldBe 2L
                        item.watchDurationSec shouldBe 14_700L
                        item.thumbUrl shouldBe "/api/v1/media/mov-1/thumb?serverId=srv-1"
                    }

                    // 4. Wrapped endpoint
                    val wrappedResp =
                        client.get("/api/v1/stats/wrapped/2026?userId=u-alice") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    wrappedResp.status shouldBe HttpStatusCode.OK
                    val wrapped = MiruJson.decodeFromString<WrappedStatsResponse>(wrappedResp.bodyAsText())
                    wrapped.year shouldBe 2026
                    wrapped.userId shouldBe aliceAccount.account.id
                    wrapped.accountId shouldBe aliceAccount.account.id
                    wrapped.username shouldBe "alice"
                    wrapped.totalPlays shouldBe 3L
                    wrapped.completedPlays shouldBe 3L
                    wrapped.longestBingeStreakDays shouldBe 3
                    wrapped.activeDaysCount shouldBe 3
                    wrapped.uniqueMoviesCount shouldBe 1
                    wrapped.uniqueShowsCount shouldBe 1
                    wrapped.peakMonth shouldBe "Apr"
                    wrapped.mostRewatched.single().ratingKey shouldBe "mov-1"
                    wrapped.playsByMonth shouldHaveSize 12
                    wrapped.playsByMonth.first { it.month == 4 }.playCount shouldBe 3L

                    client
                        .get("/api/v1/stats/wrapped/2026?userId=u-bob") {
                            header("X-Api-Key", aliceKey.rawKey)
                        }.status shouldBe HttpStatusCode.Forbidden
                    client
                        .get("/api/v1/stats/wrapped/2026?userId=u-missing") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.NotFound
                }
            }
        }

        test("exposes stream conversion fields in history details and normalizes blank displayName to null") {
            createHistoryHarness().use { harness ->
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-strong-password-123").shouldBeRight()
                seedUsersAndHistory(harness)
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "u-blank",
                            serverId = "srv-1",
                            externalUserId = "300",
                            username = "blankuser",
                            displayName = "   ",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.historyRepo
                    .insert(
                        historyMovieRecord(
                            id = "hist-conv",
                            userId = "u-blank",
                            ratingKey = "77001",
                            title = "Resonance",
                            year = 2014,
                            thumbPath = "/library/metadata/77000/thumb/1700000200",
                            watchedDurationSec = 200,
                            pausedDurationSec = 0,
                            completionPercent = 95.0,
                            streamTech =
                                StreamTechRecord(
                                    streamDecision = "transcode",
                                    videoDecision = "transcode",
                                    audioDecision = "transcode",
                                    hwTranscode = true,
                                    videoCodec = "hevc",
                                    audioCodec = "truehd",
                                    transcodeVideoCodec = "h264",
                                    transcodeAudioCodec = "aac",
                                    container = "mkv",
                                    transcodeContainer = "mpegts",
                                    subtitleDecision = "burn",
                                    videoResolution = "4k",
                                    bandwidthKbps = 15_000,
                                ),
                            player = PlayerRecord(playerProduct = "Plex Web"),
                            startedAt = "2026-04-14T20:00:00Z",
                            stoppedAt = "2026-04-14T20:05:00Z",
                        ),
                    ).shouldBeRight()

                testApplication {
                    setupApp(harness)
                    val detailResp =
                        client.get("/api/v1/history/hist-conv") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    detailResp.status shouldBe HttpStatusCode.OK
                    val detail = MiruJson.decodeFromString<HistoryDetailResponse>(detailResp.bodyAsText())
                    detail.username shouldBe "blankuser"
                    detail.displayName.shouldBeNull()
                    detail.media.thumbUrl shouldBe "/api/v1/media/77000/thumb?serverId=srv-1&v=f9b8eda1cc76"
                    detail.streamTech.transcodeVideoCodec shouldBe "h264"
                    detail.streamTech.transcodeAudioCodec shouldBe "aac"
                    detail.streamTech.container shouldBe "mkv"
                    detail.streamTech.transcodeContainer shouldBe "mpegts"
                    detail.streamTech.subtitleDecision shouldBe "burn"

                    val userStatsResp =
                        client.get("/api/v1/users/u-blank/stats?range=30d") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    userStatsResp.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<UserStatsResponse>(userStatsResp.bodyAsText()).displayName.shouldBeNull()

                    val wrappedResp =
                        client.get("/api/v1/stats/wrapped/2026?userId=u-blank") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    wrappedResp.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<WrappedStatsResponse>(wrappedResp.bodyAsText()).displayName.shouldBeNull()
                }
            }
        }

        test("includes per-day media and viewer breakdowns sorted by metric and scoped by user access") {
            createHistoryHarness().use { harness ->
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-strong-password-123").shouldBeRight()
                seedUsersAndHistory(harness)

                val aliceAccount =
                    harness.authService
                        .createAccount(
                            username = "alice-daily",
                            password = "Alice-strong-password-123",
                            role = MiruRole.USER,
                            linkedMediaUserIds = setOf("u-alice"),
                        ).shouldBeRight()
                val aliceLogin = harness.authService.login("alice-daily", "Alice-strong-password-123").shouldBeRight()
                aliceAccount.account.id.shouldNotBeNull()

                val extraRecords =
                    listOf(
                        historyEpisodeRecord(
                            id = "hist-day-frieren-2",
                            userId = "u-alice",
                            ratingKey = "ep-1b",
                            title = "Killing the Aura",
                            grandparentTitle = "Frieren",
                            year = 2023,
                            thumbPath = "/library/metadata/ep-1b/thumb",
                            librarySectionKey = "sec-anime",
                            durationMs = 4_200_000L,
                            viewOffsetMs = 4_100_000L,
                            watchedDurationSec = 4_100,
                            pausedDurationSec = 0,
                            completionPercent = 97.6,
                            streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                            player = PlayerRecord(playerName = "Apple TV", playerPlatform = "tvOS"),
                            startedAt = "2026-04-14T20:00:00Z",
                            stoppedAt = "2026-04-14T21:10:00Z",
                        ),
                        historyMovieRecord(
                            id = "hist-day-short-1",
                            userId = "u-bob",
                            ratingKey = "mov-short",
                            title = "Short Clip",
                            year = 2024,
                            thumbPath = null,
                            watchedDurationSec = 100,
                            pausedDurationSec = 0,
                            completionPercent = 100.0,
                            streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                            player = PlayerRecord(playerName = "Pixel", playerPlatform = "Android"),
                            startedAt = "2026-04-14T08:00:00Z",
                            stoppedAt = "2026-04-14T08:02:00Z",
                        ),
                        historyMovieRecord(
                            id = "hist-day-short-2",
                            userId = "u-bob",
                            ratingKey = "mov-short",
                            title = "Short Clip",
                            year = 2024,
                            thumbPath = null,
                            watchedDurationSec = 100,
                            pausedDurationSec = 0,
                            completionPercent = 100.0,
                            streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                            player = PlayerRecord(playerName = "Pixel", playerPlatform = "Android"),
                            startedAt = "2026-04-14T09:00:00Z",
                            stoppedAt = "2026-04-14T09:02:00Z",
                        ),
                        historyMovieRecord(
                            id = "hist-day-short-3",
                            userId = "u-bob",
                            ratingKey = "mov-short",
                            title = "Short Clip",
                            year = 2024,
                            thumbPath = null,
                            watchedDurationSec = 100,
                            pausedDurationSec = 0,
                            completionPercent = 100.0,
                            streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                            player = PlayerRecord(playerName = "Pixel", playerPlatform = "Android"),
                            startedAt = "2026-04-14T10:00:00Z",
                            stoppedAt = "2026-04-14T10:02:00Z",
                        ),
                        historyMovieRecord(
                            id = "hist-day-long-1",
                            userId = "u-bob",
                            ratingKey = "mov-long",
                            title = "Long Epic",
                            year = 2020,
                            thumbPath = null,
                            watchedDurationSec = 5_000,
                            pausedDurationSec = 0,
                            completionPercent = 90.0,
                            streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                            player = PlayerRecord(playerName = "Pixel", playerPlatform = "Android"),
                            startedAt = "2026-04-14T11:00:00Z",
                            stoppedAt = "2026-04-14T12:25:00Z",
                        ),
                    )
                extraRecords.forEach { harness.historyRepo.insert(it).shouldBeRight() }

                testApplication {
                    setupApp(harness)

                    // Default /overview omits inline daily media (lazy single-day endpoint serves tooltips)
                    val defaultOverview =
                        MiruJson.decodeFromString<OverviewStatsResponse>(
                            client
                                .get("/api/v1/stats/overview?range=7d&metric=plays") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.bodyAsText(),
                        )
                    val defaultApril14 = defaultOverview.playsPerDay.first { it.date == "2026-04-14" }
                    defaultApril14.playCount shouldBe 6L
                    defaultApril14.watchDurationSec shouldBe 10_800L
                    defaultApril14.media.shouldBeEmpty()
                    defaultApril14.users.map { (it.displayName ?: it.username) to it.playCount } shouldContainExactly
                        listOf("Bob" to 4L, "Alice" to 2L)

                    val playsOverview =
                        MiruJson.decodeFromString<OverviewStatsResponse>(
                            client
                                .get("/api/v1/stats/overview?range=7d&metric=plays&includeDailyMedia=true") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.bodyAsText(),
                        )
                    val april14Plays = playsOverview.playsPerDay.first { it.date == "2026-04-14" }
                    april14Plays.playCount shouldBe 6L
                    april14Plays.watchDurationSec shouldBe 10_800L
                    april14Plays.media.map { it.title to it.playCount } shouldContainExactly
                        listOf("Short Clip" to 3L, "Frieren" to 2L, "Long Epic" to 1L)
                    april14Plays.media.first { it.title == "Frieren" }.let { frieren ->
                        frieren.mediaType shouldBe "show"
                        frieren.users shouldContainExactly listOf("Alice")
                    }
                    april14Plays.users.map { (it.displayName ?: it.username) to it.playCount } shouldContainExactly
                        listOf("Bob" to 4L, "Alice" to 2L)

                    val lazyOverviewPlays =
                        MiruJson.decodeFromString<DailyMediaResponse>(
                            client
                                .get("/api/v1/stats/overview/daily-media?date=2026-04-14&metric=plays") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    lazyOverviewPlays.date shouldBe "2026-04-14"
                    lazyOverviewPlays.timeZone shouldBe "UTC"
                    lazyOverviewPlays.metric shouldBe "plays"
                    lazyOverviewPlays.media shouldBe april14Plays.media

                    val durationOverview =
                        MiruJson.decodeFromString<OverviewStatsResponse>(
                            client
                                .get("/api/v1/stats/overview?range=7d&metric=duration&includeDailyMedia=true") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.bodyAsText(),
                        )
                    val april14Duration = durationOverview.playsPerDay.first { it.date == "2026-04-14" }
                    april14Duration.media.map { it.title to it.watchDurationSec } shouldContainExactly
                        listOf("Frieren" to 5_500L, "Long Epic" to 5_000L, "Short Clip" to 300L)
                    april14Duration.users.map { (it.displayName ?: it.username) to it.watchDurationSec } shouldContainExactly
                        listOf("Alice" to 5_500L, "Bob" to 5_300L)

                    val lazyOverviewDuration =
                        MiruJson.decodeFromString<DailyMediaResponse>(
                            client
                                .get("/api/v1/stats/overview/daily-media?date=2026-04-14&metric=duration") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    lazyOverviewDuration.media shouldBe april14Duration.media

                    val scopedOverview =
                        MiruJson.decodeFromString<OverviewStatsResponse>(
                            client
                                .get("/api/v1/stats/overview?range=7d&includeDailyMedia=true") {
                                    cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                                }.bodyAsText(),
                        )
                    val scopedApril14 = scopedOverview.playsPerDay.first { it.date == "2026-04-14" }
                    scopedApril14.playCount shouldBe 2L
                    scopedApril14.media.map { it.title } shouldContainExactly listOf("Frieren")
                    scopedApril14.users.map { it.userId } shouldContainExactly listOf(aliceAccount.account.id)

                    val lazyScopedOverview =
                        MiruJson.decodeFromString<DailyMediaResponse>(
                            client
                                .get("/api/v1/stats/overview/daily-media?date=2026-04-14") {
                                    cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    lazyScopedOverview.media shouldBe scopedApril14.media

                    val bobStatsDefault =
                        MiruJson.decodeFromString<UserStatsResponse>(
                            client
                                .get("/api/v1/users/u-bob/stats?range=7d") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.bodyAsText(),
                        )
                    bobStatsDefault.playsPerDay.first { it.date == "2026-04-14" }.media.shouldBeEmpty()

                    val bobStats =
                        MiruJson.decodeFromString<UserStatsResponse>(
                            client
                                .get("/api/v1/users/u-bob/stats?range=7d&includeDailyMedia=true") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.bodyAsText(),
                        )
                    val bobApril14 = bobStats.playsPerDay.first { it.date == "2026-04-14" }
                    bobApril14.playCount shouldBe 4L
                    bobApril14.media.map { it.title to it.playCount } shouldContainExactly
                        listOf("Short Clip" to 3L, "Long Epic" to 1L)
                    bobApril14.users.map { it.displayName } shouldContainExactly listOf("Bob")

                    val lazyBobMedia =
                        MiruJson.decodeFromString<DailyMediaResponse>(
                            client
                                .get("/api/v1/stats/users/u-bob/daily-media?date=2026-04-14") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    lazyBobMedia.media shouldBe bobApril14.media
                }
            }
        }

        test(
            "aggregates history, overview, user stats, heatmap, clients, and wrapped " +
                "across linked server profiles and narrows by serverId",
        ) {
            createHistoryHarness().use { harness ->
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-strong-password-123").shouldBeRight()
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-plex",
                            name = "Home Plex",
                            serverType = "PLEX",
                            machineId = "mach-plex",
                            baseUrl = "http://plex.local:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-jf",
                            name = "Studio Jellyfin",
                            serverType = "JELLYFIN",
                            machineId = "mach-jf",
                            baseUrl = "http://jf.local:8096",
                            createdAtMs = 2_000L,
                            updatedAtMs = 2_000L,
                        ),
                    ).shouldBeRight()

                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "u-plex-elena",
                            serverId = "srv-plex",
                            externalUserId = "10",
                            username = "elena",
                            displayName = "Elena",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "u-jf-elena",
                            serverId = "srv-jf",
                            externalUserId = "jf-10",
                            username = "elena_jf",
                            displayName = "Elena JF",
                            createdAtMs = 2_000L,
                            updatedAtMs = 2_000L,
                        ),
                    ).shouldBeRight()
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "u-plex-bob",
                            serverId = "srv-plex",
                            externalUserId = "20",
                            username = "bob",
                            displayName = "Bob",
                            createdAtMs = 1_500L,
                            updatedAtMs = 1_500L,
                        ),
                    ).shouldBeRight()

                val elenaAccount =
                    harness.authService
                        .createAccount(
                            username = "elena-miru",
                            password = "Elena-strong-password-123",
                            role = MiruRole.USER,
                            linkedMediaUserIds = setOf("u-plex-elena", "u-jf-elena"),
                        ).shouldBeRight()
                val elenaLogin = harness.authService.login("elena-miru", "Elena-strong-password-123").shouldBeRight()

                // Day 1 (Apr 12): Plex play; Day 2 (Apr 13): Jellyfin play; Day 3 (Apr 14): Plex + Jellyfin plays -> 3-day binge streak!
                val appleTvPlayer =
                    PlayerRecord(
                        playerName = "Apple TV",
                        playerPlatform = "tvOS",
                        playerProduct = "Plex for Apple TV",
                        playerMachineId = "atv-elena",
                        ipAddress = "10.0.0.10",
                        location = "lan",
                    )
                val jfWebPlayer =
                    PlayerRecord(
                        playerName = "Jellyfin Web",
                        playerPlatform = "Web",
                        playerProduct = "Jellyfin Web",
                        playerMachineId = "jf-elena",
                        ipAddress = "10.0.0.11",
                        location = "lan",
                    )
                val records =
                    listOf(
                        historyMovieRecord(
                            id = "m-plex-1",
                            userId = "u-plex-elena",
                            ratingKey = "mov-1",
                            title = "Spirited Away",
                            year = 2001,
                            thumbPath = null,
                            watchedDurationSec = 1_000,
                            pausedDurationSec = 0,
                            completionPercent = 95.0,
                            streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                            player = appleTvPlayer,
                            startedAt = "2026-04-12T18:00:00Z",
                            stoppedAt = "2026-04-12T18:20:00Z",
                            durationMs = 1_000_000L,
                        ).copy(serverId = "srv-plex"),
                        historyMovieRecord(
                            id = "m-jf-1",
                            userId = "u-jf-elena",
                            ratingKey = "mov-1",
                            title = "Spirited Away",
                            year = 2001,
                            thumbPath = null,
                            watchedDurationSec = 2_000,
                            pausedDurationSec = 0,
                            completionPercent = 95.0,
                            streamTech = StreamTechRecord(streamDecision = "transcode", hwTranscode = true),
                            player = jfWebPlayer,
                            startedAt = "2026-04-13T18:00:00Z",
                            stoppedAt = "2026-04-13T18:40:00Z",
                            durationMs = 2_000_000L,
                        ).copy(serverId = "srv-jf"),
                        historyMovieRecord(
                            id = "m-plex-2",
                            userId = "u-plex-elena",
                            ratingKey = "mov-2",
                            title = "Arrival",
                            year = 2016,
                            thumbPath = null,
                            watchedDurationSec = 1_500,
                            pausedDurationSec = 0,
                            completionPercent = 95.0,
                            streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                            player = appleTvPlayer,
                            startedAt = "2026-04-14T18:00:00Z",
                            stoppedAt = "2026-04-14T18:30:00Z",
                        ).copy(serverId = "srv-plex"),
                        historyMovieRecord(
                            id = "m-jf-2",
                            userId = "u-jf-elena",
                            ratingKey = "mov-3",
                            title = "Dune",
                            year = 2021,
                            thumbPath = null,
                            watchedDurationSec = 2_500,
                            pausedDurationSec = 0,
                            completionPercent = 95.0,
                            streamTech = StreamTechRecord(streamDecision = "direct_stream", hwTranscode = false),
                            player = jfWebPlayer,
                            startedAt = "2026-04-14T20:00:00Z",
                            stoppedAt = "2026-04-14T20:45:00Z",
                        ).copy(serverId = "srv-jf"),
                        historyMovieRecord(
                            id = "m-bob-1",
                            userId = "u-plex-bob",
                            ratingKey = "mov-9",
                            title = "Akira",
                            year = 1988,
                            thumbPath = null,
                            watchedDurationSec = 500,
                            pausedDurationSec = 0,
                            completionPercent = 95.0,
                            streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                            player =
                                PlayerRecord(
                                    playerName = "Plex Web",
                                    playerPlatform = "Web",
                                    playerProduct = "Plex Web",
                                    playerMachineId = "pw-bob",
                                    ipAddress = "10.0.0.12",
                                    location = "lan",
                                ),
                            startedAt = "2026-04-14T21:00:00Z",
                            stoppedAt = "2026-04-14T21:10:00Z",
                        ).copy(serverId = "srv-plex"),
                    )
                records.forEach { harness.historyRepo.insert(it).shouldBeRight() }

                testApplication {
                    setupApp(harness)

                    // 1. Overview deduplicates Elena across Plex & Jellyfin (activeUsers = 2: Elena + Bob)
                    val overview =
                        MiruJson.decodeFromString<OverviewStatsResponse>(
                            client.get("/api/v1/stats/overview?range=7d") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    overview.activeUsers shouldBe 2
                    overview.totalPlays shouldBe 5L
                    val apr14 = overview.playsPerDay.first { it.date == "2026-04-14" }
                    apr14.users.map { Triple(it.userId, it.playCount, it.watchDurationSec) } shouldContainExactly
                        listOf(
                            Triple(elenaAccount.account.id, 2L, 4_000L),
                            Triple("u-plex-bob", 1L, 500L),
                        )

                    // 2. History filters across all linked profiles by accountId or linked users.id, and intersects with serverId
                    val historyByAccount =
                        MiruJson.decodeFromString<HistoryListResponse>(
                            client.get("/api/v1/history?userId=${elenaAccount.account.id}") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    historyByAccount.totalCount shouldBe 4L
                    historyByAccount.items.map { it.serverId }.toSet() shouldBe setOf("srv-plex", "srv-jf")

                    val historyByPlexId =
                        MiruJson.decodeFromString<HistoryListResponse>(
                            client.get("/api/v1/history?userId=u-plex-elena") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    historyByPlexId.totalCount shouldBe 4L

                    val historyJfOnly =
                        MiruJson.decodeFromString<HistoryListResponse>(
                            client.get("/api/v1/history?userId=${elenaAccount.account.id}&serverId=srv-jf") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    historyJfOnly.totalCount shouldBe 2L
                    historyJfOnly.items.all { it.serverId == "srv-jf" } shouldBe true

                    // 3. /api/v1/users/{id}/stats aggregates binge streak (3d), maxDailyPlays (2),
                    //    and narrows by serverId
                    val elenaStats =
                        MiruJson.decodeFromString<UserStatsResponse>(
                            client.get("/api/v1/users/${elenaAccount.account.id}/stats?range=7d") {
                                cookie(SESSION_COOKIE_NAME, elenaLogin.signedToken)
                            }.bodyAsText(),
                        )
                    elenaStats.userId shouldBe elenaAccount.account.id
                    elenaStats.totalPlays shouldBe 4L
                    elenaStats.totalWatchDurationSec shouldBe 7_000L
                    elenaStats.longestBingeStreakDays shouldBe 3
                    elenaStats.maxDailyPlays shouldBe 2
                    elenaStats.mostRewatched.single().let { rewatched ->
                        rewatched.ratingKey shouldBe "mov-1"
                        rewatched.playCount shouldBe 2L
                    }

                    val elenaPlexStats =
                        MiruJson.decodeFromString<UserStatsResponse>(
                            client.get("/api/v1/users/${elenaAccount.account.id}/stats?range=7d&serverId=srv-plex") {
                                cookie(SESSION_COOKIE_NAME, elenaLogin.signedToken)
                            }.bodyAsText(),
                        )
                    elenaPlexStats.userId shouldBe "u-plex-elena"
                    elenaPlexStats.totalPlays shouldBe 2L
                    elenaPlexStats.totalWatchDurationSec shouldBe 2_500L

                    // 4. Heatmap, clients, and wrapped aggregate across linked profiles for canonical accountId or linked users.id
                    val heatmap =
                        MiruJson.decodeFromString<HeatmapStatsResponse>(
                            client.get("/api/v1/stats/heatmap?range=7d&userId=u-jf-elena") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    heatmap.totalPlays shouldBe 4L
                    heatmap.totalWatchDurationSec shouldBe 7_000L

                    val clients =
                        MiruJson.decodeFromString<ClientStatsResponse>(
                            client.get("/api/v1/stats/clients?range=7d&userId=${elenaAccount.account.id}") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    clients.totalPlays shouldBe 4L
                    clients.players.map { it.name to it.playCount } shouldContainExactly
                        listOf("Jellyfin Web" to 2L, "Plex for Apple TV" to 2L)

                    val wrappedBody =
                        client.get("/api/v1/stats/wrapped/2026?userId=${elenaAccount.account.id}") {
                            cookie(SESSION_COOKIE_NAME, elenaLogin.signedToken)
                        }.bodyAsText()
                    wrappedBody.contains("uniqueViewers") shouldBe false
                    wrappedBody.contains("uniqueRewatchers") shouldBe false
                    val wrapped = MiruJson.decodeFromString<WrappedStatsResponse>(wrappedBody)
                    wrapped.userId shouldBe elenaAccount.account.id
                    wrapped.totalPlays shouldBe 4L
                    wrapped.totalWatchDurationSec shouldBe 7_000L
                    wrapped.longestBingeStreakDays shouldBe 3
                    wrapped.topMoviesRankingMode shouldBe "watches"
                    wrapped.topMovies.all { it.uniqueViewers == null } shouldBe true
                    wrapped.mostRewatched.single().let { rewatched ->
                        rewatched.completedPlayCount shouldBe 2L
                        rewatched.rewatchCount shouldBe 1L
                        rewatched.uniqueRewatchers shouldBe null
                    }

                    // 5. Fail-closed USER RBAC blocks accessing Bob by media user ID
                    client.get("/api/v1/users/u-plex-bob/stats") {
                        cookie(SESSION_COOKIE_NAME, elenaLogin.signedToken)
                    }.status shouldBe HttpStatusCode.Forbidden
                }
            }
        }

        test("resolves human-readable library section titles in user stats breakdown across colliding server section keys") {
            createHistoryHarness().use { harness ->
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-password-123").shouldBeRight()
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-plex",
                            name = "Home Plex",
                            serverType = "PLEX",
                            machineId = "m-plex-lib",
                            baseUrl = "http://plex.local:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-jf",
                            name = "Studio Jellyfin",
                            serverType = "JELLYFIN",
                            machineId = "m-jf-lib",
                            baseUrl = "http://jellyfin.local:8096",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.libraryRepo
                    .upsertSection(
                        LibrarySectionRecord(
                            serverId = "srv-plex",
                            sectionKey = "1",
                            title = "Movies",
                            sectionType = "movie",
                            itemCount = 10,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.libraryRepo
                    .upsertSection(
                        LibrarySectionRecord(
                            serverId = "srv-jf",
                            sectionKey = "1",
                            title = "Anime",
                            sectionType = "show",
                            itemCount = 20,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "u-plex-1",
                            serverId = "srv-plex",
                            externalUserId = "p-1",
                            username = "maya",
                            displayName = "Maya",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "u-jf-1",
                            serverId = "srv-jf",
                            externalUserId = "j-1",
                            username = "maya_jf",
                            displayName = "Maya",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                val mayaAcc =
                    harness.authService
                        .createAccount(
                            username = "maya",
                            password = "Maya-password-123",
                            role = MiruRole.USER,
                            linkedMediaUserIds = setOf("u-plex-1", "u-jf-1"),
                        ).shouldBeRight()

                val recentMs = FIXED_NOW_MS - 3_600_000L
                harness.historyRepo
                    .insert(
                        PlaybackHistoryRecord(
                            id = "h-lib-1",
                            serverId = "srv-plex",
                            userId = "u-plex-1",
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "rk-m1",
                                    mediaType = "movie",
                                    title = "Spirited Away",
                                    librarySectionKey = "1",
                                    durationMs = 7_200_000L,
                                ),
                            viewOffsetMs = 7_200_000L,
                            watchedDurationSec = 7_200,
                            pausedDurationSec = 0,
                            completionPercent = 100.0,
                            isWatched = true,
                            streamTech = StreamTechRecord(streamDecision = "direct_play"),
                            player = PlayerRecord(playerName = "Apple TV", playerPlatform = "tvOS"),
                            startedAtMs = recentMs - 7_200_000L,
                            stoppedAtMs = recentMs,
                        ),
                    ).shouldBeRight()
                harness.historyRepo
                    .insert(
                        PlaybackHistoryRecord(
                            id = "h-lib-2",
                            serverId = "srv-jf",
                            userId = "u-jf-1",
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "rk-a1",
                                    mediaType = "episode",
                                    title = "Ep 1",
                                    grandparentTitle = "Frieren",
                                    librarySectionKey = "1",
                                    durationMs = 1_440_000L,
                                ),
                            viewOffsetMs = 1_440_000L,
                            watchedDurationSec = 1_440,
                            pausedDurationSec = 0,
                            completionPercent = 100.0,
                            isWatched = true,
                            streamTech = StreamTechRecord(streamDecision = "direct_stream"),
                            player = PlayerRecord(playerName = "Jellyfin Web", playerPlatform = "Web"),
                            startedAtMs = recentMs - 1_440_000L,
                            stoppedAtMs = recentMs + 1_000L,
                        ),
                    ).shouldBeRight()

                testApplication {
                    setupApp(harness)
                    val stats =
                        MiruJson.decodeFromString<UserStatsResponse>(
                            client.get("/api/v1/users/${mayaAcc.account.id}/stats?range=7d") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    stats.libraryBreakdown.map { it.librarySectionKey to it.librarySectionTitle } shouldContainExactly
                        listOf("1" to "Movies", "1" to "Anime")
                }
            }
        }

        test("populates mediaAvailable hints across history, overview, user stats, and wrapped only after deep library sync") {
            createHistoryHarness().use { harness ->
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-strong-password-123").shouldBeRight()
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-plex",
                            name = "Main Plex",
                            serverType = "PLEX",
                            machineId = "mach-avail-1",
                            baseUrl = "http://plex:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "u-1",
                            serverId = "srv-plex",
                            externalUserId = "101",
                            username = "alice",
                            displayName = "Alice",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                val recentMs = FIXED_NOW_MS - 3_600_000L
                listOf(
                    PlaybackHistoryRecord(
                        id = "h-av-1",
                        serverId = "srv-plex",
                        userId = "u-1",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "mov-present",
                                mediaType = "movie",
                                title = "Present Movie",
                                librarySectionKey = "1",
                                durationMs = 5_000_000L,
                            ),
                        viewOffsetMs = 5_000_000L,
                        watchedDurationSec = 5_000,
                        pausedDurationSec = 0,
                        completionPercent = 100.0,
                        isWatched = true,
                        streamTech = StreamTechRecord(streamDecision = "direct_play"),
                        player = PlayerRecord(playerName = "Apple TV", playerPlatform = "tvOS"),
                        startedAtMs = recentMs - 5_000_000L,
                        stoppedAtMs = recentMs,
                    ),
                    PlaybackHistoryRecord(
                        id = "h-av-2",
                        serverId = "srv-plex",
                        userId = "u-1",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "mov-deleted",
                                mediaType = "movie",
                                title = "Deleted Movie",
                                librarySectionKey = "1",
                                durationMs = 5_000_000L,
                            ),
                        viewOffsetMs = 5_000_000L,
                        watchedDurationSec = 5_000,
                        pausedDurationSec = 0,
                        completionPercent = 100.0,
                        isWatched = true,
                        streamTech = StreamTechRecord(streamDecision = "direct_play"),
                        player = PlayerRecord(playerName = "Apple TV", playerPlatform = "tvOS"),
                        startedAtMs = recentMs - 10_000_000L,
                        stoppedAtMs = recentMs - 60_000L,
                    ),
                    PlaybackHistoryRecord(
                        id = "h-av-3",
                        serverId = "srv-plex",
                        userId = "u-1",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "mov-deleted",
                                mediaType = "movie",
                                title = "Deleted Movie",
                                librarySectionKey = "1",
                                durationMs = 5_000_000L,
                            ),
                        viewOffsetMs = 5_000_000L,
                        watchedDurationSec = 4_000,
                        pausedDurationSec = 0,
                        completionPercent = 90.0,
                        isWatched = true,
                        streamTech = StreamTechRecord(streamDecision = "direct_play"),
                        player = PlayerRecord(playerName = "Apple TV", playerPlatform = "tvOS"),
                        startedAtMs = recentMs - 20_000_000L,
                        stoppedAtMs = recentMs - 120_000L,
                    ),
                    PlaybackHistoryRecord(
                        id = "h-av-4",
                        serverId = "srv-plex",
                        userId = "u-1",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "ep-present",
                                mediaType = "episode",
                                title = "Pilot",
                                grandparentTitle = "Present Show",
                                librarySectionKey = "2",
                                durationMs = 2_400_000L,
                            ),
                        viewOffsetMs = 2_400_000L,
                        watchedDurationSec = 2_400,
                        pausedDurationSec = 0,
                        completionPercent = 100.0,
                        isWatched = true,
                        streamTech = StreamTechRecord(streamDecision = "direct_play"),
                        player = PlayerRecord(playerName = "Apple TV", playerPlatform = "tvOS"),
                        startedAtMs = recentMs - 30_000_000L,
                        stoppedAtMs = recentMs - 180_000L,
                    ),
                ).forEach { harness.historyRepo.insert(it).shouldBeRight() }

                testApplication {
                    setupApp(harness)

                    // Before deep sync, mediaAvailable must be null (unknown), never false
                    val unsyncedHistory =
                        MiruJson.decodeFromString<HistoryListResponse>(
                            client.get("/api/v1/history") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    unsyncedHistory.items.forEach { it.mediaAvailable.shouldBeNull() }

                    // Complete deep sync for both sections; only mov-present and ep-present remain cached
                    harness.libraryRepo
                        .upsertSection(
                            LibrarySectionRecord(
                                serverId = "srv-plex",
                                sectionKey = "1",
                                title = "Movies",
                                sectionType = "movie",
                                lastSyncedAtMs = FIXED_NOW_MS,
                                updatedAtMs = FIXED_NOW_MS,
                            ),
                        ).shouldBeRight()
                    harness.libraryRepo
                        .upsertSection(
                            LibrarySectionRecord(
                                serverId = "srv-plex",
                                sectionKey = "2",
                                title = "TV Shows",
                                sectionType = "show",
                                lastSyncedAtMs = FIXED_NOW_MS,
                                updatedAtMs = FIXED_NOW_MS,
                            ),
                        ).shouldBeRight()
                    harness.libraryRepo
                        .insertSnapshot(
                            LibrarySnapshotRecord(
                                id = "snap-1",
                                serverId = "srv-plex",
                                sectionKey = "1",
                                capturedAtMs = FIXED_NOW_MS,
                                itemCount = 1,
                                childCount = 0,
                                leafCount = 1,
                                totalSizeBytes = 1_000L,
                                totalDurationMs = 5_000_000L,
                            ),
                        ).shouldBeRight()
                    harness.libraryRepo
                        .insertSnapshot(
                            LibrarySnapshotRecord(
                                id = "snap-2",
                                serverId = "srv-plex",
                                sectionKey = "2",
                                capturedAtMs = FIXED_NOW_MS,
                                itemCount = 1,
                                childCount = 1,
                                leafCount = 1,
                                totalSizeBytes = 1_000L,
                                totalDurationMs = 2_400_000L,
                            ),
                        ).shouldBeRight()
                    harness.libraryRepo
                        .upsertMediaItems(
                            listOf(
                                MediaItemCacheRecord(
                                    serverId = "srv-plex",
                                    ratingKey = "mov-present",
                                    sectionKey = "1",
                                    mediaType = "movie",
                                    title = "Present Movie",
                                    addedAtMs = 1_000L,
                                    updatedAtMs = FIXED_NOW_MS,
                                ),
                                MediaItemCacheRecord(
                                    serverId = "srv-plex",
                                    ratingKey = "ep-present",
                                    sectionKey = "2",
                                    mediaType = "episode",
                                    title = "Pilot",
                                    grandparentTitle = "Present Show",
                                    grandparentRatingKey = "show-present",
                                    addedAtMs = 1_000L,
                                    updatedAtMs = FIXED_NOW_MS,
                                ),
                            ),
                        ).shouldBeRight()

                    val syncedHistory =
                        MiruJson.decodeFromString<HistoryListResponse>(
                            client.get("/api/v1/history") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    syncedHistory.items.associate { it.id to it.mediaAvailable } shouldBe
                        mapOf("h-av-1" to true, "h-av-2" to false, "h-av-3" to false, "h-av-4" to true)

                    val deletedDetail =
                        MiruJson.decodeFromString<HistoryDetailResponse>(
                            client.get("/api/v1/history/h-av-2") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    deletedDetail.media.mediaAvailable shouldBe false

                    val overview =
                        MiruJson.decodeFromString<OverviewStatsResponse>(
                            client.get("/api/v1/stats/overview?range=7d") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    overview.topMovies.associate { it.ratingKey to it.mediaAvailable } shouldBe
                        mapOf("mov-deleted" to false, "mov-present" to true)
                    overview.topShows.associate { it.ratingKey to it.mediaAvailable } shouldBe
                        mapOf("show-present" to true)
                    overview.playsPerDay.all { it.media.isEmpty() } shouldBe true

                    val lazyDayMedia =
                        overview.playsPerDay
                            .flatMap { day ->
                                MiruJson.decodeFromString<DailyMediaResponse>(
                                    client.get("/api/v1/stats/overview/daily-media?date=${day.date}") {
                                        cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                    }.bodyAsText(),
                                ).media
                            }.associate { it.ratingKey to it.mediaAvailable }
                    lazyDayMedia shouldBe
                        mapOf("mov-deleted" to false, "mov-present" to true, "show-present" to true)

                    val userStats =
                        MiruJson.decodeFromString<UserStatsResponse>(
                            client.get("/api/v1/users/u-1/stats?range=7d") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    userStats.mostRewatched.associate { it.ratingKey to it.mediaAvailable } shouldBe
                        mapOf("mov-deleted" to false)

                    val wrapped =
                        MiruJson.decodeFromString<WrappedStatsResponse>(
                            client.get("/api/v1/stats/wrapped/2026") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    wrapped.topMovies.associate { it.ratingKey to it.mediaAvailable } shouldBe
                        mapOf("mov-deleted" to false, "mov-present" to true)
                    wrapped.mostRewatched.associate { it.ratingKey to it.mediaAvailable } shouldBe
                        mapOf("mov-deleted" to false)
                }
            }
        }

        test("decouples Wrapped Top Movies and Most Rewatched from duration metric and unifies Plezy OS platforms") {
            createHistoryHarness().use { harness ->
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-strong-password-123").shouldBeRight()
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-1",
                            name = "Plex",
                            serverType = "PLEX",
                            machineId = "mach-1",
                            baseUrl = "http://plex.local:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "u-1",
                            serverId = "srv-1",
                            externalUserId = "101",
                            username = "alice",
                            displayName = "Alice",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                // Short rewatched movie: 3 plays * 1,800s = 5,400s total (wins by PLAYS)
                for (i in 1..3) {
                    harness.historyRepo
                        .insert(
                            historyMovieRecord(
                                id = "h-short-$i",
                                userId = "u-1",
                                ratingKey = "mov-short",
                                title = "Short Classic",
                                year = 2001,
                                thumbPath = "/library/metadata/mov-short/thumb",
                                watchedDurationSec = 1_800,
                                pausedDurationSec = 0,
                                completionPercent = 95.0,
                                streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                                player = PlayerRecord(playerName = "Alice's iPhone", playerPlatform = "Flutter", playerProduct = "Plezy"),
                                startedAt = "2026-04-0${i}T18:00:00Z",
                                stoppedAt = "2026-04-0${i}T18:30:00Z",
                                durationMs = 1_800_000L,
                            ),
                        ).shouldBeRight()
                }
                // Long 1-play epic: 1 play * 12,000s (wins by DURATION, loses by PLAYS)
                harness.historyRepo
                    .insert(
                        historyMovieRecord(
                            id = "h-epic-1",
                            userId = "u-1",
                            ratingKey = "mov-epic",
                            title = "Three Hour Epic",
                            year = 2023,
                            thumbPath = "/library/metadata/mov-epic/thumb",
                            watchedDurationSec = 12_000,
                            pausedDurationSec = 0,
                            completionPercent = 98.0,
                            streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                            player = PlayerRecord(playerName = "Alice's iPhone", playerPlatform = "iOS", playerProduct = "Plex for iOS"),
                            startedAt = "2026-04-05T18:00:00Z",
                            stoppedAt = "2026-04-05T21:20:00Z",
                        ),
                    ).shouldBeRight()
                // Long rewatched movie: 2 plays * 7,000s = 14,000s total (fewer plays than mov-short, longer total duration)
                for (i in 1..2) {
                    harness.historyRepo
                        .insert(
                            historyMovieRecord(
                                id = "h-rewatch-$i",
                                userId = "u-1",
                                ratingKey = "mov-rewatch",
                                title = "Long Rewatch",
                                year = 2022,
                                thumbPath = "/library/metadata/mov-rewatch/thumb",
                                watchedDurationSec = 7_000,
                                pausedDurationSec = 0,
                                completionPercent = 96.0,
                                streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                                player = PlayerRecord(playerName = "MacBook Pro", playerPlatform = "Flutter", playerProduct = "Plezy"),
                                startedAt = "2026-04-0${5 + i}T18:00:00Z",
                                stoppedAt = "2026-04-0${5 + i}T19:56:40Z",
                            ),
                        ).shouldBeRight()
                }
                // Show A: 3 short episodes (3 plays * 600s = 1,800s) -> wins by PLAYS
                for (i in 1..3) {
                    harness.historyRepo
                        .insert(
                            historyEpisodeRecord(
                                id = "h-show-a-$i",
                                userId = "u-1",
                                ratingKey = "ep-a-$i",
                                title = "Short Ep $i",
                                grandparentTitle = "Sitcom",
                                year = 2024,
                                thumbPath = "/library/metadata/ep-a-$i/thumb",
                                librarySectionKey = "sec-tv",
                                durationMs = 600_000L,
                                viewOffsetMs = 600_000L,
                                watchedDurationSec = 600,
                                pausedDurationSec = 0,
                                completionPercent = 100.0,
                                streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                                player = PlayerRecord(playerName = "MacBook Pro", playerPlatform = "macOS", playerProduct = "Plex for Mac"),
                                startedAt = "2026-04-08T1${i}:00:00Z",
                                stoppedAt = "2026-04-08T1${i}:10:00Z",
                            ),
                        ).shouldBeRight()
                }
                // Show B: 2 long episodes (2 plays * 3,600s = 7,200s) -> wins by DURATION
                for (i in 1..2) {
                    harness.historyRepo
                        .insert(
                            historyEpisodeRecord(
                                id = "h-show-b-$i",
                                userId = "u-1",
                                ratingKey = "ep-b-$i",
                                title = "Drama Ep $i",
                                grandparentTitle = "Prestige Drama",
                                year = 2025,
                                thumbPath = "/library/metadata/ep-b-$i/thumb",
                                librarySectionKey = "sec-tv",
                                durationMs = 3_600_000L,
                                viewOffsetMs = 3_600_000L,
                                watchedDurationSec = 3_600,
                                pausedDurationSec = 0,
                                completionPercent = 100.0,
                                streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                                player = PlayerRecord(playerName = "MacBook Pro", playerPlatform = "macOS", playerProduct = "Plex for Mac"),
                                startedAt = "2026-04-09T1${i}:00:00Z",
                                stoppedAt = "2026-04-09T1${i}:59:00Z",
                            ),
                        ).shouldBeRight()
                }

                testApplication {
                    setupApp(harness)

                    // Wrapped with metric=duration: Top Movies & Most Rewatched stay ranked by PLAYS; Top Shows ranks by DURATION!
                    val wrappedDuration =
                        MiruJson.decodeFromString<WrappedStatsResponse>(
                            client.get("/api/v1/stats/wrapped/2026?metric=duration") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    wrappedDuration.topMovies.map { it.ratingKey } shouldContainExactly listOf("mov-short", "mov-rewatch", "mov-epic")
                    wrappedDuration.mostRewatched.map { it.ratingKey } shouldContainExactly listOf("mov-short", "mov-rewatch")
                    wrappedDuration.topShows.map { it.title } shouldContainExactly listOf("Prestige Drama", "Sitcom")
                    wrappedDuration.topPlatforms.map { it.platform }.toSet() shouldBe setOf("iOS", "macOS")

                    // Wrapped with metric=plays: Top Shows also ranks by PLAYS
                    val wrappedPlays =
                        MiruJson.decodeFromString<WrappedStatsResponse>(
                            client.get("/api/v1/stats/wrapped/2026?metric=plays") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    wrappedPlays.topShows.map { it.title } shouldContainExactly listOf("Sitcom", "Prestige Drama")
                    wrappedPlays.topMovies.map { it.ratingKey } shouldContainExactly listOf("mov-short", "mov-rewatch", "mov-epic")

                    // Overview & UserStats with metric=duration keep ranking topMovies by DURATION
                    val overviewDuration =
                        MiruJson.decodeFromString<OverviewStatsResponse>(
                            client.get("/api/v1/stats/overview?range=all&metric=duration") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    overviewDuration.topMovies.map { it.ratingKey } shouldContainExactly listOf("mov-rewatch", "mov-epic", "mov-short")

                    val userStatsDuration =
                        MiruJson.decodeFromString<UserStatsResponse>(
                            client.get("/api/v1/users/u-1/stats?range=all&metric=duration") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    userStatsDuration.topMovies.map { it.ratingKey } shouldContainExactly listOf("mov-rewatch", "mov-epic", "mov-short")
                    userStatsDuration.topPlayerPlatforms.map { Triple(it.player, it.platform, it.playCount) } shouldContainExactly
                        listOf(
                            Triple("Plezy", "macOS", 2L),
                            Triple("Plex for iOS", "iOS", 1L),
                            Triple("Plex for Mac", "macOS", 5L),
                            Triple("Plezy", "iOS", 3L),
                        )

                    // Clients endpoint unifies Flutter + OS-hinting playerName onto real OS platforms
                    val clientStats =
                        MiruJson.decodeFromString<ClientStatsResponse>(
                            client.get("/api/v1/stats/clients?range=all") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    clientStats.platforms.map { it.name to it.playCount } shouldContainExactly
                        listOf("macOS" to 7L, "iOS" to 4L)

                    // History list & detail DTOs normalize legacy Flutter/Android TV platform labels consistently
                    val historyList =
                        MiruJson.decodeFromString<HistoryListResponse>(
                            client.get("/api/v1/history?pageSize=25") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    historyList.items.first { it.id == "h-short-1" }.playerPlatform shouldBe "iOS"
                    historyList.items.first { it.id == "h-rewatch-1" }.playerPlatform shouldBe "macOS"

                    val detail =
                        MiruJson.decodeFromString<HistoryDetailResponse>(
                            client.get("/api/v1/history/h-short-1") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    detail.player.playerPlatform shouldBe "iOS"
                }
            }
        }

        test("distinguishes Android TV from Android across history list, play detail, and client stats") {
            createHistoryHarness().use { harness ->
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-strong-password-123").shouldBeRight()
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-1",
                            name = "Main Plex",
                            serverType = "PLEX",
                            machineId = "mach-atv-1",
                            baseUrl = "http://plex:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "u-1",
                            serverId = "srv-1",
                            externalUserId = "ext-1",
                            username = "alice",
                            displayName = "Alice",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.historyRepo
                    .insert(
                        historyMovieRecord(
                            id = "h-atv-1",
                            userId = "u-1",
                            ratingKey = "mov-atv",
                            title = "Dune",
                            year = 2021,
                            thumbPath = null,
                            watchedDurationSec = 5_400,
                            pausedDurationSec = 0,
                            completionPercent = 98.0,
                            streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                            player =
                                PlayerRecord(
                                    playerName = "SHIELD Android TV",
                                    playerPlatform = "Android",
                                    playerProduct = "Plex for Android (TV)",
                                ),
                            startedAt = "2026-04-01T20:00:00Z",
                            stoppedAt = "2026-04-01T21:30:00Z",
                        ),
                    ).shouldBeRight()
                harness.historyRepo
                    .insert(
                        historyMovieRecord(
                            id = "h-phone-1",
                            userId = "u-1",
                            ratingKey = "mov-phone",
                            title = "Arrival",
                            year = 2016,
                            thumbPath = null,
                            watchedDurationSec = 3_600,
                            pausedDurationSec = 0,
                            completionPercent = 95.0,
                            streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                            player =
                                PlayerRecord(
                                    playerName = "Pixel 9",
                                    playerPlatform = "Android",
                                    playerProduct = "Plex for Android (Mobile)",
                                ),
                            startedAt = "2026-04-02T20:00:00Z",
                            stoppedAt = "2026-04-02T21:00:00Z",
                        ),
                    ).shouldBeRight()

                testApplication {
                    setupApp(harness)

                    val clientStats =
                        MiruJson.decodeFromString<ClientStatsResponse>(
                            client.get("/api/v1/stats/clients?range=all") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    clientStats.platforms.map { it.name to it.playCount } shouldContainExactly
                        listOf("Android TV" to 1L, "Android" to 1L)

                    val historyList =
                        MiruJson.decodeFromString<HistoryListResponse>(
                            client.get("/api/v1/history?pageSize=25") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    historyList.items.first { it.id == "h-atv-1" }.playerPlatform shouldBe "Android TV"
                    historyList.items.first { it.id == "h-phone-1" }.playerPlatform shouldBe "Android"

                    val atvDetail =
                        MiruJson.decodeFromString<HistoryDetailResponse>(
                            client.get("/api/v1/history/h-atv-1") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    atvDetail.player.playerPlatform shouldBe "Android TV"
                }
            }
        }

        test("computes Personal Wrapped highlights, validates tz, isolates cache by tz, and omits highlights on server-wide Wrapped") {
            createHistoryHarness().use { harness ->
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-strong-password-123").shouldBeRight()
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-plex",
                            name = "Main Plex",
                            serverType = "PLEX",
                            machineId = "mach-hl-1",
                            baseUrl = "http://plex:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "u-alice",
                            serverId = "srv-plex",
                            externalUserId = "ext-alice",
                            username = "alice",
                            displayName = "Alice",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                val hourMs = 3_600_000L
                val dayMs = 86_400_000L
                // Movie 1: watched 5h after library arrival on 2026-07-09 (legit instant watch), finished at 06:30Z (02:30 EDT)
                val mov1Start = Instant.parse("2026-07-10T04:30:00Z").toEpochMilli()
                val mov1Stop = Instant.parse("2026-07-10T06:30:00Z").toEpochMilli()
                val mov1Added = Instant.parse("2026-07-09T23:30:00Z").toEpochMilli()
                // Movie 2: watched 6h later (forms 2-movie marathon with Movie 1), added on a bulk-imported migration day (>20 movies)
                val mov2Start = mov1Stop + 4L * hourMs
                val mov2Stop = mov2Start + 2L * hourMs
                val bulkDayAdded = mov2Start - 1L * hourMs
                // Movie 3: older 1990s backlog movie (gives >= 3 dated movies for favoriteDecade)
                val mov3Start = Instant.parse("2026-04-01T18:00:00Z").toEpochMilli()
                val mov3Stop = mov3Start + 3L * hourMs

                listOf(
                    PlaybackHistoryRecord(
                        id = "hl-1",
                        serverId = "srv-plex",
                        userId = "u-alice",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "mov-instant",
                                mediaType = "movie",
                                title = "Anticipated Sci-Fi",
                                year = 1999,
                                thumbPath = "/library/metadata/mov-instant/thumb/1",
                                librarySectionKey = "1",
                                durationMs = 7_200_000L,
                            ),
                        viewOffsetMs = 7_200_000L,
                        watchedDurationSec = 7_200,
                        pausedDurationSec = 0,
                        completionPercent = 100.0,
                        isWatched = true,
                        streamTech = StreamTechRecord(streamDecision = "direct_play"),
                        player = PlayerRecord(playerName = "Apple TV", playerPlatform = "tvOS"),
                        startedAtMs = mov1Start,
                        stoppedAtMs = mov1Stop,
                    ),
                    PlaybackHistoryRecord(
                        id = "hl-2",
                        serverId = "srv-plex",
                        userId = "u-alice",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "mov-bulk",
                                mediaType = "movie",
                                title = "Migrated Classic",
                                year = 1995,
                                librarySectionKey = "1",
                                durationMs = 7_200_000L,
                            ),
                        viewOffsetMs = 7_200_000L,
                        watchedDurationSec = 7_200,
                        pausedDurationSec = 0,
                        completionPercent = 98.0,
                        isWatched = true,
                        streamTech = StreamTechRecord(streamDecision = "direct_play"),
                        player = PlayerRecord(playerName = "Apple TV", playerPlatform = "tvOS"),
                        startedAtMs = mov2Start,
                        stoppedAtMs = mov2Stop,
                    ),
                    PlaybackHistoryRecord(
                        id = "hl-3",
                        serverId = "srv-plex",
                        userId = "u-alice",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "mov-epic",
                                mediaType = "movie",
                                title = "Three Hour Epic",
                                year = 2024,
                                librarySectionKey = "1",
                                durationMs = 10_800_000L,
                            ),
                        viewOffsetMs = 10_800_000L,
                        watchedDurationSec = 10_800,
                        pausedDurationSec = 60,
                        completionPercent = 99.0,
                        isWatched = true,
                        streamTech = StreamTechRecord(streamDecision = "direct_play"),
                        player = PlayerRecord(playerName = "Apple TV", playerPlatform = "tvOS"),
                        startedAtMs = mov3Start,
                        stoppedAtMs = mov3Stop,
                    ),
                ).forEach { harness.historyRepo.insert(it).shouldBeRight() }

                // Seed library section + media_items_cache: mov-instant on normal day; 21 movies on bulkDayAdded!
                harness.libraryRepo
                    .upsertSection(
                        LibrarySectionRecord(
                            serverId = "srv-plex",
                            sectionKey = "1",
                            title = "Movies",
                            sectionType = "movie",
                            itemCount = 23,
                            lastSyncedAtMs = FIXED_NOW_MS,
                            updatedAtMs = FIXED_NOW_MS,
                        ),
                    ).shouldBeRight()
                val cacheItems =
                    buildList {
                        add(
                            MediaItemCacheRecord(
                                serverId = "srv-plex",
                                ratingKey = "mov-instant",
                                sectionKey = "1",
                                mediaType = "movie",
                                title = "Anticipated Sci-Fi",
                                addedAtMs = mov1Added,
                                updatedAtMs = FIXED_NOW_MS,
                            ),
                        )
                        add(
                            MediaItemCacheRecord(
                                serverId = "srv-plex",
                                ratingKey = "mov-bulk",
                                sectionKey = "1",
                                mediaType = "movie",
                                title = "Migrated Classic",
                                addedAtMs = bulkDayAdded,
                                updatedAtMs = FIXED_NOW_MS,
                            ),
                        )
                        // 20 additional movies added on the same UTC day -> total 21 > 20 triggers bulk-import guard
                        for (i in 1..20) {
                            add(
                                MediaItemCacheRecord(
                                    serverId = "srv-plex",
                                    ratingKey = "bulk-extra-$i",
                                    sectionKey = "1",
                                    mediaType = "movie",
                                    title = "Migrated Filler $i",
                                    addedAtMs = bulkDayAdded + i * 1_000L,
                                    updatedAtMs = FIXED_NOW_MS,
                                ),
                            )
                        }
                        add(
                            MediaItemCacheRecord(
                                serverId = "srv-plex",
                                ratingKey = "mov-epic",
                                sectionKey = "1",
                                mediaType = "movie",
                                title = "Three Hour Epic",
                                addedAtMs = mov3Start - 200L * dayMs,
                                updatedAtMs = FIXED_NOW_MS,
                            ),
                        )
                    }
                harness.libraryRepo.upsertMediaItems(cacheItems).shouldBeRight()

                testApplication {
                    setupApp(harness)

                    // 1. Invalid tz -> 400 Problem Details
                    client
                        .get("/api/v1/stats/wrapped/2026?userId=u-alice&tz=Mars/Olympus") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.shouldBeProblem(field = "tz")

                    // 2. Server-wide Wrapped (no userId) -> highlights strictly omitted
                    val serverWide =
                        MiruJson.decodeFromString<WrappedStatsResponse>(
                            client.get("/api/v1/stats/wrapped/2026?tz=America/New_York") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    serverWide.highlights.shouldBeNull()

                    // 3. Personal Wrapped without ?tz= -> highlights populated, nightOwl strictly omitted
                    val personalNoTz =
                        MiruJson.decodeFromString<WrappedStatsResponse>(
                            client.get("/api/v1/stats/wrapped/2026?userId=u-alice") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    personalNoTz.topMoviesRankingMode shouldBe "longest"
                    val hlNoTz = personalNoTz.highlights.shouldNotBeNull()
                    hlNoTz.standoutPick.shouldNotBeNull().let { pick ->
                        pick.ratingKey shouldBe "mov-instant"
                        pick.reasonCode shouldBe "instant_watch"
                        pick.mediaAvailable shouldBe true
                    }
                    // mov-bulk was 1h after arrival but disqualified by bulk-import guard (>20 movies same day)!
                    hlNoTz.instantWatch.shouldNotBeNull().ratingKey shouldBe "mov-instant"
                    hlNoTz.longestUnbroken.shouldNotBeNull().ratingKey shouldBe "mov-epic"
                    hlNoTz.movieMarathon.shouldNotBeNull().let { marathon ->
                        marathon.movieCount shouldBe 2
                        marathon.titles shouldContainExactly listOf("Anticipated Sci-Fi", "Migrated Classic")
                    }
                    hlNoTz.favoriteDecade.shouldNotBeNull().let { decade ->
                        decade.label shouldBe "1990s"
                        decade.movieCount shouldBe 2
                        decade.oldestYear shouldBe 1995
                        decade.newestYear shouldBe 2024
                    }
                    hlNoTz.nightOwl.shouldBeNull()

                    // 4. Personal Wrapped WITH ?tz=America/New_York -> cache isolated & nightOwl populated!
                    val personalNy =
                        MiruJson.decodeFromString<WrappedStatsResponse>(
                            client.get("/api/v1/stats/wrapped/2026?userId=u-alice&tz=America/New_York") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    val nightOwl = personalNy.highlights.shouldNotBeNull().nightOwl.shouldNotBeNull()
                    nightOwl.ratingKey shouldBe "mov-instant"
                    nightOwl.localTime shouldBe "02:30"
                    nightOwl.timeZone shouldBe "America/New_York"
                    nightOwl.mediaAvailable shouldBe true

                    // 5. Personal Wrapped WITH ?tz=UTC -> cache isolated (06:30Z is not in 00:00..04:00 UTC)
                    val personalUtc =
                        MiruJson.decodeFromString<WrappedStatsResponse>(
                            client.get("/api/v1/stats/wrapped/2026?userId=u-alice&tz=UTC") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    personalUtc.highlights.shouldNotBeNull().nightOwl.shouldBeNull()

                    // 6. Caller's saved user_preferences.timeZone acts as fallback when ?tz= is omitted
                    val aliceAccount =
                        harness.authService
                            .createAccount(
                                username = "alice",
                                password = "Alice-password-123",
                                role = MiruRole.USER,
                                linkedMediaUserIds = setOf("u-alice"),
                            ).shouldBeRight()
                    val aliceLogin = harness.authService.login("alice", "Alice-password-123").shouldBeRight()

                    // Without saved timezone and without ?tz= -> nightOwl omitted
                    val aliceUnset =
                        MiruJson.decodeFromString<WrappedStatsResponse>(
                            client.get("/api/v1/stats/wrapped/2026") {
                                cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                            }.bodyAsText(),
                        )
                    aliceUnset.highlights.shouldNotBeNull().nightOwl.shouldBeNull()

                    // Save America/New_York in profile preferences -> fallback computes nightOwl (02:30)
                    val setPrefResp =
                        client.put("/api/v1/auth/me/preferences") {
                            cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody("""{"timeZone":"America/New_York"}""")
                        }
                    setPrefResp.status shouldBe HttpStatusCode.OK

                    val aliceFallback =
                        MiruJson.decodeFromString<WrappedStatsResponse>(
                            client.get("/api/v1/stats/wrapped/2026") {
                                cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                            }.bodyAsText(),
                        )
                    aliceFallback.highlights.shouldNotBeNull().nightOwl.shouldNotBeNull().let { no ->
                        no.ratingKey shouldBe "mov-instant"
                        no.localTime shouldBe "02:30"
                        no.timeZone shouldBe "America/New_York"
                    }

                    // Explicit ?tz=UTC overrides saved preference
                    val aliceOverride =
                        MiruJson.decodeFromString<WrappedStatsResponse>(
                            client.get("/api/v1/stats/wrapped/2026?tz=UTC") {
                                cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                            }.bodyAsText(),
                        )
                    aliceOverride.highlights.shouldNotBeNull().nightOwl.shouldBeNull()

                    // Clearing preference via "" restores unset behavior (and bypasses cached NY entry)
                    val clearPrefResp =
                        client.put("/api/v1/auth/me/preferences") {
                            cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody("""{"timeZone":""}""")
                        }
                    clearPrefResp.status shouldBe HttpStatusCode.OK

                    val aliceCleared =
                        MiruJson.decodeFromString<WrappedStatsResponse>(
                            client.get("/api/v1/stats/wrapped/2026") {
                                cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                            }.bodyAsText(),
                        )
                    aliceCleared.highlights.shouldNotBeNull().nightOwl.shouldBeNull()

                    // Admin's own saved preference does NOT apply when inspecting another user (?userId=u-alice)
                    val adminPrefResp =
                        client.put("/api/v1/auth/me/preferences") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody("""{"timeZone":"America/New_York"}""")
                        }
                    adminPrefResp.status shouldBe HttpStatusCode.OK

                    val adminViewingAlice =
                        MiruJson.decodeFromString<WrappedStatsResponse>(
                            client.get("/api/v1/stats/wrapped/2026?userId=${aliceAccount.account.id}") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    adminViewingAlice.highlights.shouldNotBeNull().nightOwl.shouldBeNull()
                }
            }
        }

        test("timezone-aware heatmap, daily activity, and wrapped year boundary respect ?tz= and saved preferences") {
            val nowMs = Instant.parse("2026-11-21T12:00:00Z").toEpochMilli()
            createHistoryHarness(clock = { nowMs }).use { harness ->
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-strong-password-123").shouldBeRight()
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-plex",
                            name = "Main Plex",
                            serverType = "PLEX",
                            machineId = "mach-tz-1",
                            baseUrl = "http://plex:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "u-alice",
                            serverId = "srv-plex",
                            externalUserId = "ext-alice",
                            username = "alice",
                            displayName = "Alice",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                val aliceAccount =
                    harness.authService
                        .createAccount(
                            username = "alice",
                            password = "Alice-strong-password-123",
                            role = MiruRole.USER,
                            linkedMediaUserIds = setOf("u-alice"),
                        ).shouldBeRight()
                val aliceLogin = harness.authService.login("alice", "Alice-strong-password-123").shouldBeRight()

                fun playRecord(
                    id: String,
                    ratingKey: String,
                    title: String,
                    watchedSec: Int,
                    stoppedAtMs: Long,
                ): PlaybackHistoryRecord =
                    PlaybackHistoryRecord(
                        id = id,
                        serverId = "srv-plex",
                        userId = "u-alice",
                        media =
                            MediaMetadataRecord(
                                ratingKey = ratingKey,
                                mediaType = "movie",
                                title = title,
                                year = 2024,
                                librarySectionKey = "1",
                                durationMs = watchedSec * 1_000L,
                            ),
                        viewOffsetMs = watchedSec * 1_000L,
                        watchedDurationSec = watchedSec,
                        pausedDurationSec = 0,
                        completionPercent = 100.0,
                        isWatched = true,
                        streamTech = StreamTechRecord(streamDecision = "direct_play"),
                        player = PlayerRecord(playerName = "Apple TV", playerPlatform = "tvOS"),
                        startedAtMs = stoppedAtMs - watchedSec * 1_000L,
                        stoppedAtMs = stoppedAtMs,
                    )

                // Play at 2026-11-20 23:15 UTC:
                // - UTC:            2026-11-20 23:00 (Fri)
                // - Europe/Berlin:  2026-11-21 00:15 (Sat, GMT+1)
                // - Asia/Kolkata:   2026-11-21 04:45 (Sat, GMT+5:30 fractional offset)
                val lateNightPlayMs = Instant.parse("2026-11-20T23:15:00Z").toEpochMilli()
                harness.historyRepo
                    .insert(playRecord("tz-h1", "m-late", "Midnight Express", 3_600, lateNightPlayMs))
                    .shouldBeRight()

                // Play at 2024-12-31 16:30 UTC:
                // - UTC:        2024-12-31 (Dec 2024)
                // - Asia/Tokyo: 2025-01-01 01:30 (Jan 2025!)
                val nye2025JstMs = Instant.parse("2024-12-31T16:30:00Z").toEpochMilli()
                harness.historyRepo
                    .insert(playRecord("tz-nye-2025", "m-nye-2025", "New Year Tokyo", 4_200, nye2025JstMs))
                    .shouldBeRight()

                // Play at 2025-06-15 12:00 UTC (mid-2025 in both UTC and Asia/Tokyo)
                val mid2025Ms = Instant.parse("2025-06-15T12:00:00Z").toEpochMilli()
                harness.historyRepo
                    .insert(playRecord("tz-mid-2025", "m-mid-2025", "Summer Feature", 3_000, mid2025Ms))
                    .shouldBeRight()

                // Play at 2025-12-31 16:30 UTC:
                // - UTC:        2025-12-31 (Dec 2025)
                // - Asia/Tokyo: 2026-01-01 01:30 (Jan 2026 -> excluded from 2025 JST!)
                val nye2026JstMs = Instant.parse("2025-12-31T16:30:00Z").toEpochMilli()
                harness.historyRepo
                    .insert(playRecord("tz-nye-2026", "m-nye-2026", "Next Year Tokyo", 3_000, nye2026JstMs))
                    .shouldBeRight()

                testApplication {
                    setupApp(harness)

                    // 1. Invalid ?tz= (unknown or fixed offset) returns 400 Problem Details on heatmap, overview, and user stats
                    for (badTz in listOf("Not/AZone", "+00:00:01", "UTC+2")) {
                        client
                            .get("/api/v1/stats/heatmap") {
                                parameter("tz", badTz)
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.shouldBeProblem(field = "tz")
                        client
                            .get("/api/v1/stats/overview") {
                                parameter("tz", badTz)
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.shouldBeProblem(field = "tz")
                        client
                            .get("/api/v1/users/u-alice/stats") {
                                parameter("tz", badTz)
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.shouldBeProblem(field = "tz")
                    }

                    // 2. Heatmap shifts peak from 2026-11-20 23:00 UTC to 2026-11-21 00:00 Europe/Berlin with exact UTC bounds
                    val utcHeat =
                        MiruJson.decodeFromString<HeatmapStatsResponse>(
                            client.get("/api/v1/stats/heatmap?range=7d&tz=UTC") {
                                cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                            }.bodyAsText(),
                        )
                    utcHeat.timeZone shouldBe "UTC"
                    utcHeat.peakDate shouldBe "2026-11-20"
                    utcHeat.peakDayName shouldBe "Fri"
                    utcHeat.peakHour shouldBe 23

                    val berlinHeat =
                        MiruJson.decodeFromString<HeatmapStatsResponse>(
                            client.get("/api/v1/stats/heatmap?range=7d&tz=Europe/Berlin") {
                                cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                            }.bodyAsText(),
                        )
                    berlinHeat.timeZone shouldBe "Europe/Berlin"
                    berlinHeat.peakDate shouldBe "2026-11-21"
                    berlinHeat.peakDayName shouldBe "Sat"
                    berlinHeat.peakHour shouldBe 0
                    val berlinPeakCell = berlinHeat.cells.first { it.date == "2026-11-21" && it.hour == 0 }
                    berlinPeakCell.playCount shouldBe 1L
                    berlinPeakCell.fromMs shouldBe Instant.parse("2026-11-20T23:00:00Z").toEpochMilli()
                    berlinPeakCell.toMs shouldBe Instant.parse("2026-11-20T23:59:59.999Z").toEpochMilli()

                    // 3. Fractional-hour timezone (Asia/Kolkata +05:30) buckets via sample fallback accurately
                    val kolkataHeat =
                        MiruJson.decodeFromString<HeatmapStatsResponse>(
                            client.get("/api/v1/stats/heatmap?range=7d&tz=Asia/Kolkata") {
                                cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                            }.bodyAsText(),
                        )
                    kolkataHeat.timeZone shouldBe "Asia/Kolkata"
                    kolkataHeat.peakDate shouldBe "2026-11-21"
                    kolkataHeat.peakHour shouldBe 4
                    val kolkataPeakCell = kolkataHeat.cells.first { it.date == "2026-11-21" && it.hour == 4 }
                    kolkataPeakCell.playCount shouldBe 1L
                    kolkataPeakCell.fromMs shouldBe Instant.parse("2026-11-20T22:30:00Z").toEpochMilli()
                    kolkataPeakCell.toMs shouldBe Instant.parse("2026-11-20T23:29:59.999Z").toEpochMilli()

                    // 4. Overview & User Stats Daily Activity shift 23:15 UTC play onto 2026-11-21 in Europe/Berlin (short & all ranges)
                    val overviewUtc =
                        MiruJson.decodeFromString<OverviewStatsResponse>(
                            client.get("/api/v1/stats/overview?range=7d&tz=UTC") {
                                cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                            }.bodyAsText(),
                        )
                    overviewUtc.timeZone shouldBe "UTC"
                    overviewUtc.playsPerDay.map { it.date } shouldContainExactly listOf("2026-11-20")

                    val overviewBerlin =
                        MiruJson.decodeFromString<OverviewStatsResponse>(
                            client.get("/api/v1/stats/overview?range=7d&tz=Europe/Berlin") {
                                cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                            }.bodyAsText(),
                        )
                    overviewBerlin.timeZone shouldBe "Europe/Berlin"
                    overviewBerlin.playsPerDay.map { it.date } shouldContainExactly listOf("2026-11-21")
                    overviewBerlin.playsPerDay.single().media.shouldBeEmpty()

                    val berlinDailyMedia =
                        MiruJson.decodeFromString<DailyMediaResponse>(
                            client.get("/api/v1/stats/overview/daily-media?date=2026-11-21&tz=Europe/Berlin") {
                                cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                            }.bodyAsText(),
                        )
                    berlinDailyMedia.timeZone shouldBe "Europe/Berlin"
                    berlinDailyMedia.media.map { it.title } shouldContainExactly listOf("Midnight Express")

                    val utcNov21DailyMedia =
                        MiruJson.decodeFromString<DailyMediaResponse>(
                            client.get("/api/v1/stats/overview/daily-media?date=2026-11-21&tz=UTC") {
                                cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                            }.bodyAsText(),
                        )
                    utcNov21DailyMedia.media.shouldBeEmpty()

                    val overviewBerlinAll =
                        MiruJson.decodeFromString<OverviewStatsResponse>(
                            client.get("/api/v1/stats/overview?range=all&tz=Asia/Tokyo") {
                                cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                            }.bodyAsText(),
                        )
                    overviewBerlinAll.timeZone shouldBe "Asia/Tokyo"
                    overviewBerlinAll.granularity shouldBe "month"
                    overviewBerlinAll.playsPerDay.map { it.date to it.endDate } shouldContainExactly
                        listOf(
                            "2025-01-01" to "2025-01-31",
                            "2025-06-01" to "2025-06-30",
                            "2026-01-01" to "2026-01-31",
                            "2026-11-01" to "2026-11-30",
                        )

                    val overviewTokyoAllDaily =
                        MiruJson.decodeFromString<OverviewStatsResponse>(
                            client.get("/api/v1/stats/overview?range=all&tz=Asia/Tokyo&granularity=day") {
                                cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                            }.bodyAsText(),
                        )
                    overviewTokyoAllDaily.granularity shouldBe "day"
                    overviewTokyoAllDaily.playsPerDay.map { it.date } shouldContainExactly
                        listOf("2025-01-01", "2025-06-15", "2026-01-01", "2026-11-21")

                    val userStatsBerlin =
                        MiruJson.decodeFromString<UserStatsResponse>(
                            client.get("/api/v1/users/${aliceAccount.account.id}/stats?range=7d&tz=Europe/Berlin") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    userStatsBerlin.timeZone shouldBe "Europe/Berlin"
                    userStatsBerlin.granularity shouldBe "day"
                    userStatsBerlin.playsPerDay.map { it.date } shouldContainExactly listOf("2026-11-21")

                    val userStatsTokyoAll =
                        MiruJson.decodeFromString<UserStatsResponse>(
                            client.get("/api/v1/users/${aliceAccount.account.id}/stats?range=all&tz=Asia/Tokyo") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    userStatsTokyoAll.timeZone shouldBe "Asia/Tokyo"
                    userStatsTokyoAll.granularity shouldBe "month"
                    userStatsTokyoAll.playsPerDay.map { it.date to it.endDate } shouldContainExactly
                        listOf(
                            "2025-01-01" to "2025-01-31",
                            "2025-06-01" to "2025-06-30",
                            "2026-01-01" to "2026-01-31",
                            "2026-11-01" to "2026-11-30",
                        )

                    val userStatsTokyoAllDaily =
                        MiruJson.decodeFromString<UserStatsResponse>(
                            client.get("/api/v1/users/${aliceAccount.account.id}/stats?range=all&tz=Asia/Tokyo&granularity=day") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    userStatsTokyoAllDaily.granularity shouldBe "day"
                    userStatsTokyoAllDaily.playsPerDay.map { it.date } shouldContainExactly
                        listOf("2025-01-01", "2025-06-15", "2026-01-01", "2026-11-21")

                    // 5. Saved user_preferences.timeZone acts as fallback when ?tz= is omitted on heatmap & overview
                    client
                        .put("/api/v1/auth/me/preferences") {
                            cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                            contentType(ContentType.Application.Json)
                            setBody("""{"timeZone":"Europe/Berlin"}""")
                        }.status shouldBe HttpStatusCode.OK

                    val savedHeat =
                        MiruJson.decodeFromString<HeatmapStatsResponse>(
                            client.get("/api/v1/stats/heatmap?range=7d") {
                                cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                            }.bodyAsText(),
                        )
                    savedHeat.timeZone shouldBe "Europe/Berlin"
                    savedHeat.peakDate shouldBe "2026-11-21"
                    savedHeat.peakHour shouldBe 0

                    val savedOverview =
                        MiruJson.decodeFromString<OverviewStatsResponse>(
                            client.get("/api/v1/stats/overview?range=7d") {
                                cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                            }.bodyAsText(),
                        )
                    savedOverview.timeZone shouldBe "Europe/Berlin"
                    savedOverview.playsPerDay.map { it.date } shouldContainExactly listOf("2026-11-21")

                    // 6. Wrapped year boundary & monthly cadence in Asia/Tokyo vs UTC (personal & server-wide)
                    val wrappedUtc =
                        MiruJson.decodeFromString<WrappedStatsResponse>(
                            client.get("/api/v1/stats/wrapped/2025?tz=UTC") {
                                cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                            }.bodyAsText(),
                        )
                    wrappedUtc.timeZone shouldBe "UTC"
                    wrappedUtc.totalPlays shouldBe 2L // tz-mid-2025 (Jun 2025) + tz-nye-2026 (Dec 31 2025 UTC)
                    wrappedUtc.playsByMonth.first { it.month == 1 }.playCount shouldBe 0L
                    wrappedUtc.playsByMonth.first { it.month == 6 }.playCount shouldBe 1L
                    wrappedUtc.playsByMonth.first { it.month == 12 }.playCount shouldBe 1L

                    val wrappedTokyo =
                        MiruJson.decodeFromString<WrappedStatsResponse>(
                            client.get("/api/v1/stats/wrapped/2025?tz=Asia/Tokyo") {
                                cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                            }.bodyAsText(),
                        )
                    wrappedTokyo.timeZone shouldBe "Asia/Tokyo"
                    wrappedTokyo.totalPlays shouldBe 2L // tz-nye-2025 (Jan 1 2025 JST) + tz-mid-2025 (Jun 15 2025 JST)
                    wrappedTokyo.playsByMonth.first { it.month == 1 }.playCount shouldBe 1L
                    wrappedTokyo.playsByMonth.first { it.month == 6 }.playCount shouldBe 1L
                    wrappedTokyo.playsByMonth.first { it.month == 12 }.playCount shouldBe 0L

                    // Server-wide Wrapped with ?tz=Asia/Tokyo uses the same Tokyo year boundary and local monthly cadence
                    val serverWideTokyo =
                        MiruJson.decodeFromString<WrappedStatsResponse>(
                            client.get("/api/v1/stats/wrapped/2025?tz=Asia/Tokyo") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    serverWideTokyo.timeZone shouldBe "Asia/Tokyo"
                    serverWideTokyo.totalPlays shouldBe 2L
                    serverWideTokyo.playsByMonth.first { it.month == 1 }.playCount shouldBe 1L
                    serverWideTokyo.playsByMonth.first { it.month == 6 }.playCount shouldBe 1L
                    serverWideTokyo.playsByMonth.first { it.month == 12 }.playCount shouldBe 0L
                    serverWideTokyo.highlights.shouldBeNull()

                    // 7. History from/to accepts ISO-8601 timestamps with explicit numeric timezone offsets
                    val offsetHistoryRes =
                        client.get("/api/v1/history?from=2026-11-21T00:00:00%2B01:00&to=2026-11-21T00:59:59.999%2B01:00") {
                            cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                        }
                    offsetHistoryRes.status shouldBe HttpStatusCode.OK
                    val offsetHistory = MiruJson.decodeFromString<HistoryListResponse>(offsetHistoryRes.bodyAsText())
                    offsetHistory.totalCount shouldBe 1L
                    offsetHistory.items.map { it.id } shouldContainExactly listOf("tz-h1")
                }
            }
        }

        test("localHourBoundsMs handles normal hours, DST spring-forward gaps, and fall-back overlaps") {
            val berlin = ZoneId.of("Europe/Berlin")
            // 2026-03-29: Europe/Berlin springs forward at 02:00 CET -> 03:00 CEST (02:00 does not exist)
            val springGap =
                app.hononeko.miru.analytics.service.localHourBoundsMs(
                    LocalDate.of(2026, 3, 29),
                    2,
                    berlin,
                )
            springGap.first.shouldBeNull()
            springGap.second.shouldBeNull()

            // 2026-10-25: Europe/Berlin falls back at 03:00 CEST -> 02:00 CET (02:00 happens twice: 00:00Z..01:59:59.999Z)
            val fallOverlap =
                app.hononeko.miru.analytics.service.localHourBoundsMs(
                    LocalDate.of(2026, 10, 25),
                    2,
                    berlin,
                )
            fallOverlap.first shouldBe Instant.parse("2026-10-25T00:00:00Z").toEpochMilli()
            fallOverlap.second shouldBe Instant.parse("2026-10-25T01:59:59.999Z").toEpochMilli()
        }

        test("localHourBoundsMs handles 30m/45m/midnight DST transitions and skipped calendar days accurately") {
            // Use immutable historical 2024 transitions so test assertions stay invariant across tzdata updates.
            // Australia/Lord_Howe: 30-min fall-back on 2024-04-07 (02:00 +11:00 -> 01:30 +10:30 at 2024-04-06T15:00Z)
            val lordHowe = ZoneId.of("Australia/Lord_Howe")
            val lordHoweFall =
                app.hononeko.miru.analytics.service.localHourBoundsMs(
                    LocalDate.of(2024, 4, 7),
                    1,
                    lordHowe,
                )
            lordHoweFall.first shouldBe Instant.parse("2024-04-06T14:00:00Z").toEpochMilli()
            lordHoweFall.second shouldBe Instant.parse("2024-04-06T15:29:59.999Z").toEpochMilli()

            // Australia/Lord_Howe: 30-min spring-forward on 2024-10-06 (02:00 +10:30 -> 02:30 +11:00 at 2024-10-05T15:30Z)
            val lordHoweSpring =
                app.hononeko.miru.analytics.service.localHourBoundsMs(
                    LocalDate.of(2024, 10, 6),
                    2,
                    lordHowe,
                )
            lordHoweSpring.first shouldBe Instant.parse("2024-10-05T15:30:00Z").toEpochMilli()
            lordHoweSpring.second shouldBe Instant.parse("2024-10-05T15:59:59.999Z").toEpochMilli()

            // Pacific/Chatham: spring-forward on 2024-09-29 (02:45 +12:45 -> 03:45 +13:45 at 2024-09-28T14:00Z)
            val chatham = ZoneId.of("Pacific/Chatham")
            val chathamHour2 =
                app.hononeko.miru.analytics.service.localHourBoundsMs(
                    LocalDate.of(2024, 9, 29),
                    2,
                    chatham,
                )
            chathamHour2.first shouldBe Instant.parse("2024-09-28T13:15:00Z").toEpochMilli()
            chathamHour2.second shouldBe Instant.parse("2024-09-28T13:59:59.999Z").toEpochMilli()
            val chathamHour3 =
                app.hononeko.miru.analytics.service.localHourBoundsMs(
                    LocalDate.of(2024, 9, 29),
                    3,
                    chatham,
                )
            chathamHour3.first shouldBe Instant.parse("2024-09-28T14:00:00Z").toEpochMilli()
            chathamHour3.second shouldBe Instant.parse("2024-09-28T14:14:59.999Z").toEpochMilli()

            // America/Havana: midnight spring-forward (2024-03-10 00:00 -> 01:00) and fall-back (2024-11-03 01:00 -> 00:00)
            val havana = ZoneId.of("America/Havana")
            val havanaGap =
                app.hononeko.miru.analytics.service.localHourBoundsMs(
                    LocalDate.of(2024, 3, 10),
                    0,
                    havana,
                )
            havanaGap.first.shouldBeNull()
            havanaGap.second.shouldBeNull()
            val havanaOverlap =
                app.hononeko.miru.analytics.service.localHourBoundsMs(
                    LocalDate.of(2024, 11, 3),
                    0,
                    havana,
                )
            havanaOverlap.first shouldBe Instant.parse("2024-11-03T04:00:00Z").toEpochMilli()
            havanaOverlap.second shouldBe Instant.parse("2024-11-03T05:59:59.999Z").toEpochMilli()

            // America/Santiago: end-of-day fall-back on 2024-04-06 (24:00 -03:00 -> 23:00 -04:00)
            val santiago = ZoneId.of("America/Santiago")
            val santiagoHour23 =
                app.hononeko.miru.analytics.service.localHourBoundsMs(
                    LocalDate.of(2024, 4, 6),
                    23,
                    santiago,
                )
            santiagoHour23.first shouldBe Instant.parse("2024-04-07T02:00:00Z").toEpochMilli()
            santiagoHour23.second shouldBe Instant.parse("2024-04-07T03:59:59.999Z").toEpochMilli()

            // Pacific/Apia: skipped calendar day 2011-12-30 (date line jump)
            val apiaSkipped =
                app.hononeko.miru.analytics.service.localHourBoundsMs(
                    LocalDate.of(2011, 12, 30),
                    12,
                    ZoneId.of("Pacific/Apia"),
                )
            apiaSkipped.first.shouldBeNull()
            apiaSkipped.second.shouldBeNull()
        }

        test("isWholeHourZoneInWindow rejects transitions occurring mid-UTC-hour even between whole-hour offsets") {
            // Antarctica/Casey transitioned from +08:00 to +11:00 at 2020-10-03T16:01:00Z (not aligned to :00 UTC)
            app.hononeko.miru.analytics.service.isWholeHourZoneInWindow(
                zone = ZoneId.of("Antarctica/Casey"),
                fromMs = Instant.parse("2020-10-03T00:00:00Z").toEpochMilli(),
                toMs = Instant.parse("2020-10-04T00:00:00Z").toEpochMilli(),
            ) shouldBe false

            // Europe/Berlin transitions at 01:00:00Z (aligned to :00 UTC with whole-hour offsets)
            app.hononeko.miru.analytics.service.isWholeHourZoneInWindow(
                zone = ZoneId.of("Europe/Berlin"),
                fromMs = Instant.parse("2026-10-24T00:00:00Z").toEpochMilli(),
                toMs = Instant.parse("2026-10-26T00:00:00Z").toEpochMilli(),
            ) shouldBe true

            // Fractional-hour offsets return false
            app.hononeko.miru.analytics.service.isWholeHourZoneInWindow(
                zone = ZoneId.of("Australia/Lord_Howe"),
                fromMs = Instant.parse("2026-04-04T00:00:00Z").toEpochMilli(),
                toMs = Instant.parse("2026-04-06T00:00:00Z").toEpochMilli(),
            ) shouldBe false
        }

        test("resolves stale show episode keys to live show targets across overview, daily media, user stats, and wrapped snapshots") {
            val nowMs = Instant.parse("2026-08-20T12:00:00Z").toEpochMilli()
            createHistoryHarness(clock = { nowMs }).use { harness ->
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-strong-password-123").shouldBeRight()
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-1",
                            name = "Plex",
                            serverType = "PLEX",
                            machineId = "mach-1",
                            baseUrl = "http://plex.local:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "u-1",
                            serverId = "srv-1",
                            externalUserId = "101",
                            username = "alice",
                            displayName = "Alice",
                            createdAtMs = 1_000L,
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
                    .upsertMediaItems(
                        listOf(
                            MediaItemCacheRecord(
                                serverId = "srv-1",
                                ratingKey = "ep-live-mentalist-s01e01",
                                sectionKey = "2",
                                mediaType = "episode",
                                title = "Pilot",
                                grandparentTitle = "The Mentalist",
                                grandparentRatingKey = "show-mentalist",
                                thumbPath = "/library/metadata/show-mentalist/thumb/99",
                                addedAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ),
                    ).shouldBeRight()

                // Historical episode plays recorded with stale/recycled episode ratingKeys
                val aug18Start = Instant.parse("2026-08-18T18:00:00Z").toEpochMilli()
                for (i in 1..3) {
                    val epKey = "ep-stale-$i"
                    val startedAt = aug18Start + (i - 1) * 3_000_000L
                    harness.historyRepo
                        .insert(
                            PlaybackHistoryRecord(
                                id = "h-mentalist-$i",
                                serverId = "srv-1",
                                userId = "u-1",
                                media =
                                    MediaMetadataRecord(
                                        ratingKey = epKey,
                                        mediaType = "episode",
                                        title = "Episode $i",
                                        parentTitle = "Season 1",
                                        grandparentTitle = "The Mentalist",
                                        parentIndex = 1,
                                        mediaIndex = i,
                                        thumbPath = "/library/metadata/$epKey/thumb/1",
                                        librarySectionKey = "2",
                                        durationMs = 2_700_000L,
                                    ),
                                viewOffsetMs = 2_700_000L,
                                watchedDurationSec = 2_700,
                                completionPercent = 100.0,
                                isWatched = true,
                                streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                                player = PlayerRecord(playerName = "Web", playerPlatform = "Web", playerProduct = "Plex Web"),
                                startedAtMs = startedAt,
                                stoppedAtMs = startedAt + 2_700_000L,
                            ),
                        ).shouldBeRight()
                }

                // Seed a stale persisted Wrapped snapshot with busiest_single_day pointing to a stale episode ratingKey
                val staleWrappedPayload =
                    WrappedPatternsSnapshotPayload(
                        patterns =
                            listOf(
                                StoredWrappedPattern(
                                    id = "busiest_single_day:2026-08-18",
                                    kind = "busiest_single_day",
                                    family = "habits",
                                    eyebrow = "Busiest Day",
                                    surpriseScore = 90.0,
                                    headline = "Aug 18 Marathon",
                                    subtitle = "3 episodes of The Mentalist",
                                    metricLabel = "2h 15m",
                                    mediaRef =
                                        StoredWrappedPatternMediaRef(
                                            serverId = "srv-1",
                                            ratingKey = "ep-stale-3",
                                            mediaType = "show",
                                            title = "The Mentalist",
                                            thumbPath = "/library/metadata/ep-stale-3/thumb/1",
                                        ),
                                ),
                            ),
                    )
                harness.wrappedSnapshotRepo
                    .upsert(
                        WrappedSnapshotRecord(
                            viewerScopeKey = "users:u-1",
                            utcYear = 2026,
                            timeZoneId = "",
                            detectorVersion = CURRENT_DETECTOR_VERSION,
                            payloadJson = MiruJson.encodeToString(WrappedPatternsSnapshotPayload.serializer(), staleWrappedPayload),
                            computedAtMs = nowMs - 1_000L,
                            sourcePlayCount = 3L,
                            sourceMaxStoppedAtMs = aug18Start + 8_700_000L,
                        ),
                    ).shouldBeRight()

                testApplication {
                    setupApp(harness)

                    val overview =
                        MiruJson.decodeFromString<OverviewStatsResponse>(
                            client
                                .get("/api/v1/stats/overview?range=7d") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.bodyAsText(),
                        )
                    val overviewShow = overview.topShows.single()
                    overviewShow.ratingKey shouldBe "show-mentalist"
                    overviewShow.serverId shouldBe "srv-1"
                    overviewShow.mediaAvailable shouldBe true
                    overviewShow.thumbUrl shouldBe "/api/v1/media/show-mentalist/thumb?serverId=srv-1"

                    val dailyDayDate = overview.playsPerDay.single().date
                    overview.playsPerDay.single().media.shouldBeEmpty()
                    val dailyShow =
                        MiruJson.decodeFromString<DailyMediaResponse>(
                            client
                                .get("/api/v1/stats/overview/daily-media?date=$dailyDayDate") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.bodyAsText(),
                        ).media.single()
                    dailyShow.ratingKey shouldBe "show-mentalist"
                    dailyShow.serverId shouldBe "srv-1"
                    dailyShow.mediaAvailable shouldBe true

                    val userStats =
                        MiruJson.decodeFromString<UserStatsResponse>(
                            client
                                .get("/api/v1/users/u-1/stats?range=7d") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.bodyAsText(),
                        )
                    val userTopShow = userStats.topShows.single()
                    userTopShow.ratingKey shouldBe "show-mentalist"
                    userTopShow.serverId shouldBe "srv-1"
                    userTopShow.mediaAvailable shouldBe true
                    userTopShow.thumbUrl shouldBe "/api/v1/media/show-mentalist/thumb?serverId=srv-1"

                    val wrapped =
                        MiruJson.decodeFromString<WrappedStatsResponse>(
                            client
                                .get("/api/v1/stats/wrapped/2026?userId=u-1") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.bodyAsText(),
                        )
                    val wrappedShow = wrapped.topShows.single()
                    wrappedShow.ratingKey shouldBe "show-mentalist"
                    wrappedShow.serverId shouldBe "srv-1"
                    wrappedShow.mediaAvailable shouldBe true
                    wrappedShow.thumbUrl shouldBe "/api/v1/media/show-mentalist/thumb?serverId=srv-1"

                    val busiestPattern = wrapped.patterns.shouldNotBeNull().single { it.kind == "busiest_single_day" }
                    val patternRef = busiestPattern.mediaRef.shouldNotBeNull()
                    patternRef.ratingKey shouldBe "show-mentalist"
                    patternRef.serverId shouldBe "srv-1"
                    patternRef.mediaAvailable shouldBe true
                    patternRef.thumbUrl shouldBe "/api/v1/media/show-mentalist/thumb?serverId=srv-1"
                    patternRef.thumbPath.shouldBeNull()
                }
            }
        }

        test("filters /api/v1/history by audio_transcode, groups daily tracks with artist, and resolves re-scanned tracks in Wrapped") {
            val nowMs = Instant.parse("2026-08-20T12:00:00Z").toEpochMilli()
            createHistoryHarness(clock = { nowMs }).use { harness ->
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-strong-password-123").shouldBeRight()
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-1",
                            name = "Main Plex",
                            serverType = "PLEX",
                            machineId = "mach-music-1",
                            baseUrl = "http://plex:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "u-1",
                            serverId = "srv-1",
                            externalUserId = "101",
                            username = "alice",
                            displayName = "Alice",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.libraryRepo
                    .upsertSection(
                        LibrarySectionRecord(
                            serverId = "srv-1",
                            sectionKey = "3",
                            title = "Music",
                            sectionType = "artist",
                            itemCount = 1,
                            childCount = 1,
                            leafCount = 1,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.libraryRepo
                    .insertSnapshot(
                        LibrarySnapshotRecord(
                            id = "snap-music-1",
                            serverId = "srv-1",
                            sectionKey = "3",
                            capturedAtMs = nowMs - 1_000L,
                            itemCount = 1,
                            childCount = 1,
                            leafCount = 1,
                            totalSizeBytes = 20_000_000L,
                            totalDurationMs = 180_000L,
                        ),
                    ).shouldBeRight()
                // Library now has re-scanned ratingKey "trk-feather-live" for Nujabes - Feather
                harness.libraryRepo
                    .upsertMediaItems(
                        listOf(
                            MediaItemCacheRecord(
                                serverId = "srv-1",
                                ratingKey = "trk-feather-live",
                                sectionKey = "3",
                                mediaType = "track",
                                title = "Feather",
                                parentTitle = "Modal Soul",
                                grandparentTitle = "Nujabes",
                                thumbPath = "/library/metadata/trk-feather-live/thumb/1",
                                addedAtMs = nowMs - 50_000L,
                                updatedAtMs = nowMs - 1_000L,
                            ),
                        ),
                    ).shouldBeRight()

                val dayStart = Instant.parse("2026-08-19T14:00:00Z").toEpochMilli()
                listOf(
                    PlaybackHistoryRecord(
                        id = "h-trk-1",
                        serverId = "srv-1",
                        userId = "u-1",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "trk-feather-old-1",
                                mediaType = "track",
                                title = "Feather",
                                parentTitle = "Modal Soul",
                                grandparentTitle = "Nujabes",
                                librarySectionKey = "3",
                                durationMs = 180_000L,
                            ),
                        viewOffsetMs = 180_000L,
                        watchedDurationSec = 180,
                        pausedDurationSec = 0,
                        completionPercent = 100.0,
                        isWatched = true,
                        streamTech =
                            StreamTechRecord(
                                streamDecision = "transcode",
                                audioDecision = "transcode",
                                audioCodec = "flac",
                                transcodeAudioCodec = "aac",
                            ),
                        player = PlayerRecord(playerName = "Plexamp", playerPlatform = "iOS", playerProduct = "Plexamp"),
                        startedAtMs = dayStart,
                        stoppedAtMs = dayStart + 180_000L,
                    ),
                    PlaybackHistoryRecord(
                        id = "h-trk-2",
                        serverId = "srv-1",
                        userId = "u-1",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "trk-feather-old-2",
                                mediaType = "track",
                                title = "  feather ",
                                parentTitle = "Modal Soul",
                                grandparentTitle = "NUJABES",
                                librarySectionKey = "3",
                                durationMs = 180_000L,
                            ),
                        viewOffsetMs = 180_000L,
                        watchedDurationSec = 180,
                        pausedDurationSec = 0,
                        completionPercent = 100.0,
                        isWatched = true,
                        streamTech = StreamTechRecord(streamDecision = "direct_play", audioCodec = "flac"),
                        player = PlayerRecord(playerName = "Plexamp", playerPlatform = "iOS", playerProduct = "Plexamp"),
                        startedAtMs = dayStart + 300_000L,
                        stoppedAtMs = dayStart + 480_000L,
                    ),
                ).forEach { harness.historyRepo.insert(it).shouldBeRight() }

                testApplication {
                    setupApp(harness)

                    val audioTx =
                        MiruJson.decodeFromString<HistoryListResponse>(
                            client
                                .get("/api/v1/history?decision=audio_transcode") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    audioTx.totalCount shouldBe 1L
                    audioTx.items.single().id shouldBe "h-trk-1"

                    val overview =
                        MiruJson.decodeFromString<OverviewStatsResponse>(
                            client
                                .get("/api/v1/stats/overview?range=7d") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.bodyAsText(),
                        )
                    val trackDayDate = overview.playsPerDay.single().date
                    overview.playsPerDay.single().media.shouldBeEmpty()
                    val dailyTrack =
                        MiruJson.decodeFromString<DailyMediaResponse>(
                            client
                                .get("/api/v1/stats/overview/daily-media?date=$trackDayDate") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.bodyAsText(),
                        ).media.single()
                    dailyTrack.mediaType shouldBe "track"
                    dailyTrack.playCount shouldBe 2L
                    dailyTrack.grandparentTitle shouldBe "NUJABES"

                    val wrapped =
                        MiruJson.decodeFromString<WrappedStatsResponse>(
                            client
                                .get("/api/v1/stats/wrapped/2026?userId=u-1") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.bodyAsText(),
                        )
                    val topTrack = wrapped.topTracks.single()
                    topTrack.ratingKey shouldBe "trk-feather-live"
                    topTrack.mediaAvailable shouldBe true
                    topTrack.thumbUrl shouldBe "/api/v1/media/trk-feather-live/thumb?serverId=srv-1"
                    topTrack.playCount shouldBe 2L
                }
            }
        }

        test("GET /api/v1/history/filter-options serves rollup-backed players and platforms with server and RBAC scoping") {
            createHistoryHarness().use { harness ->
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-1",
                            serverType = "plex",
                            name = "Home Plex",
                            machineId = "mach-1",
                            baseUrl = "http://plex.local:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "u-1",
                            serverId = "srv-1",
                            externalUserId = "1",
                            username = "alice",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "u-2",
                            serverId = "srv-1",
                            externalUserId = "2",
                            username = "bob",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-2",
                            serverType = "jellyfin",
                            name = "Studio Jellyfin",
                            machineId = "mach-2",
                            baseUrl = "http://jf.local:8096",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "u-jf-2",
                            serverId = "srv-2",
                            externalUserId = "jf-2",
                            username = "carol",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-password-123").shouldBeRight()
                harness.authService
                    .createAccount(
                        username = "bobuser",
                        password = "Bob-password-123",
                        role = MiruRole.USER,
                        linkedMediaUserIds = setOf("u-2"),
                    ).shouldBeRight()
                val bobLogin = harness.authService.login("bobuser", "Bob-password-123").shouldBeRight()
                harness.authService
                    .createAccount(
                        username = "unlinked",
                        password = "Unlinked-password-123",
                        role = MiruRole.USER,
                        linkedMediaUserIds = emptySet(),
                    ).shouldBeRight()
                val unlinkedLogin = harness.authService.login("unlinked", "Unlinked-password-123").shouldBeRight()

                val appleTv = PlayerRecord(playerName = "Living Room", playerPlatform = "tvOS", playerProduct = "Plex for Apple TV")
                val webChrome = PlayerRecord(playerName = "Browser", playerPlatform = "Chrome", playerProduct = "Plex Web")
                val jfAndroid = PlayerRecord(playerName = "Pixel", playerPlatform = "Android", playerProduct = "Jellyfin Android")
                val unknownPlayer = PlayerRecord(playerName = null, playerPlatform = null, playerProduct = null)

                val directPlay = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false)
                listOf(
                    historyMovieRecord(
                        id = "fo-1",
                        userId = "u-1",
                        ratingKey = "m-1",
                        title = "Dune",
                        year = 2021,
                        thumbPath = null,
                        watchedDurationSec = 1_000,
                        pausedDurationSec = 0,
                        completionPercent = 95.0,
                        streamTech = directPlay,
                        player = appleTv,
                        startedAt = "2026-04-10T18:00:00Z",
                        stoppedAt = "2026-04-10T18:20:00Z",
                    ),
                    historyMovieRecord(
                        id = "fo-2",
                        userId = "u-1",
                        ratingKey = "m-2",
                        title = "Arrival",
                        year = 2016,
                        thumbPath = null,
                        watchedDurationSec = 1_000,
                        pausedDurationSec = 0,
                        completionPercent = 95.0,
                        streamTech = directPlay,
                        player = appleTv,
                        startedAt = "2026-04-11T18:00:00Z",
                        stoppedAt = "2026-04-11T18:20:00Z",
                    ),
                    historyMovieRecord(
                        id = "fo-3",
                        userId = "u-2",
                        ratingKey = "m-3",
                        title = "Akira",
                        year = 1988,
                        thumbPath = null,
                        watchedDurationSec = 900,
                        pausedDurationSec = 0,
                        completionPercent = 95.0,
                        streamTech = directPlay,
                        player = webChrome,
                        startedAt = "2026-04-12T18:00:00Z",
                        stoppedAt = "2026-04-12T18:20:00Z",
                    ),
                    historyMovieRecord(
                        id = "fo-4",
                        userId = "u-1",
                        ratingKey = "m-4",
                        title = "Unknown Play",
                        year = 2020,
                        thumbPath = null,
                        watchedDurationSec = 500,
                        pausedDurationSec = 0,
                        completionPercent = 95.0,
                        streamTech = directPlay,
                        player = unknownPlayer,
                        startedAt = "2026-04-12T19:00:00Z",
                        stoppedAt = "2026-04-12T19:10:00Z",
                    ),
                    historyMovieRecord(
                        id = "fo-5",
                        userId = "u-jf-2",
                        ratingKey = "m-5",
                        title = "Blade Runner",
                        year = 1982,
                        thumbPath = null,
                        watchedDurationSec = 1_200,
                        pausedDurationSec = 0,
                        completionPercent = 95.0,
                        streamTech = directPlay,
                        player = jfAndroid,
                        startedAt = "2026-04-13T18:00:00Z",
                        stoppedAt = "2026-04-13T18:20:00Z",
                    ).copy(serverId = "srv-2"),
                ).forEach { harness.historyRepo.insert(it).shouldBeRight() }

                testApplication {
                    setupApp(harness)

                    client.get("/api/v1/history/filter-options").status shouldBe HttpStatusCode.Unauthorized

                    val allOptions =
                        MiruJson.decodeFromString<HistoryFilterOptionsResponse>(
                            client
                                .get("/api/v1/history/filter-options") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    allOptions.players shouldContainExactly listOf("Plex for Apple TV", "Jellyfin Android", "Plex Web")
                    allOptions.platforms shouldContainExactly listOf("tvOS", "Android", "Chrome")

                    val srv2Options =
                        MiruJson.decodeFromString<HistoryFilterOptionsResponse>(
                            client
                                .get("/api/v1/history/filter-options?serverId=srv-2") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    srv2Options.players shouldContainExactly listOf("Jellyfin Android")
                    srv2Options.platforms shouldContainExactly listOf("Android")

                    val bobOptions =
                        MiruJson.decodeFromString<HistoryFilterOptionsResponse>(
                            client
                                .get("/api/v1/history/filter-options") {
                                    cookie(SESSION_COOKIE_NAME, bobLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    bobOptions.players shouldContainExactly listOf("Plex Web")
                    bobOptions.platforms shouldContainExactly listOf("Chrome")

                    val unlinkedOptions =
                        MiruJson.decodeFromString<HistoryFilterOptionsResponse>(
                            client
                                .get("/api/v1/history/filter-options") {
                                    cookie(SESSION_COOKIE_NAME, unlinkedLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    unlinkedOptions.players shouldBe emptyList()
                    unlinkedOptions.platforms shouldBe emptyList()
                }
            }
        }

        test("resolution-aware granularity and pre-compressed stats cache negotiation work end-to-end") {
            val fixedNowMs = Instant.parse("2026-04-15T12:00:00Z").toEpochMilli()
            createHistoryHarness(clock = { fixedNowMs }).use { harness ->
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-strong-password-123").shouldBeRight()
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-1",
                            serverType = "plex",
                            name = "Plex Primary",
                            machineId = "mach-1",
                            baseUrl = "http://plex.local:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "u-alice",
                            serverId = "srv-1",
                            externalUserId = "ext-alice",
                            username = "alice",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "u-bob",
                            serverId = "srv-1",
                            externalUserId = "ext-bob",
                            username = "bob",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                val directPlay =
                    StreamTechRecord(
                        streamDecision = "direct_play",
                        videoDecision = "direct_play",
                        audioDecision = "direct_play",
                        hwTranscode = false,
                        videoCodec = "hevc",
                        audioCodec = "aac",
                        videoResolution = "1080p",
                    )
                val player = PlayerRecord(playerName = "Apple TV", playerPlatform = "tvOS", playerProduct = "Plex")
                // 3-day consecutive streak for Alice in Feb 2026 (2 plays on Feb 10 -> maxDailyPlays = 2), plus Bob in Jan 2026
                listOf(
                    historyMovieRecord(
                        id = "gran-1",
                        userId = "u-bob",
                        ratingKey = "m-1",
                        title = "Dune",
                        year = 2021,
                        thumbPath = null,
                        watchedDurationSec = 1_800,
                        pausedDurationSec = 0,
                        completionPercent = 95.0,
                        streamTech = directPlay,
                        player = player,
                        startedAt = "2026-01-12T18:00:00Z",
                        stoppedAt = "2026-01-12T18:30:00Z",
                    ),
                    historyMovieRecord(
                        id = "gran-2",
                        userId = "u-alice",
                        ratingKey = "m-2",
                        title = "Arrival",
                        year = 2016,
                        thumbPath = null,
                        watchedDurationSec = 1_200,
                        pausedDurationSec = 0,
                        completionPercent = 90.0,
                        streamTech = directPlay,
                        player = player,
                        startedAt = "2026-02-09T18:00:00Z",
                        stoppedAt = "2026-02-09T18:20:00Z",
                    ),
                    historyMovieRecord(
                        id = "gran-3",
                        userId = "u-alice",
                        ratingKey = "m-3",
                        title = "Interstellar",
                        year = 2014,
                        thumbPath = null,
                        watchedDurationSec = 1_500,
                        pausedDurationSec = 0,
                        completionPercent = 92.0,
                        streamTech = directPlay,
                        player = player,
                        startedAt = "2026-02-10T18:00:00Z",
                        stoppedAt = "2026-02-10T18:25:00Z",
                    ),
                    historyMovieRecord(
                        id = "gran-4",
                        userId = "u-alice",
                        ratingKey = "m-4",
                        title = "Tenet",
                        year = 2020,
                        thumbPath = null,
                        watchedDurationSec = 1_500,
                        pausedDurationSec = 0,
                        completionPercent = 92.0,
                        streamTech = directPlay,
                        player = player,
                        startedAt = "2026-02-10T20:00:00Z",
                        stoppedAt = "2026-02-10T20:25:00Z",
                    ),
                    historyMovieRecord(
                        id = "gran-5",
                        userId = "u-alice",
                        ratingKey = "m-5",
                        title = "Inception",
                        year = 2010,
                        thumbPath = null,
                        watchedDurationSec = 1_500,
                        pausedDurationSec = 0,
                        completionPercent = 92.0,
                        streamTech = directPlay,
                        player = player,
                        startedAt = "2026-02-11T18:00:00Z",
                        stoppedAt = "2026-02-11T18:25:00Z",
                    ),
                ).forEach { harness.historyRepo.insert(it).shouldBeRight() }

                testApplication {
                    setupApp(harness)

                    // 365d defaults to ISO week buckets, omits per-bucket users, preserves exact activeUsers
                    val overview365d =
                        MiruJson.decodeFromString<OverviewStatsResponse>(
                            client.get("/api/v1/stats/overview?range=365d") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.also { it.status shouldBe HttpStatusCode.OK }.bodyAsText(),
                        )
                    overview365d.granularity shouldBe "week"
                    overview365d.activeUsers shouldBe 2
                    overview365d.playsPerDay.map { Triple(it.date, it.endDate, it.playCount) } shouldContainExactly
                        listOf(
                            Triple("2026-01-12", "2026-01-18", 1L),
                            Triple("2026-02-09", "2026-02-15", 4L),
                        )
                    overview365d.playsPerDay.forEach { it.users.shouldBeEmpty() }

                    // all defaults to monthly buckets, omits per-bucket users, preserves exact activeUsers
                    val overviewAll =
                        MiruJson.decodeFromString<OverviewStatsResponse>(
                            client.get("/api/v1/stats/overview?range=all") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.also { it.status shouldBe HttpStatusCode.OK }.bodyAsText(),
                        )
                    overviewAll.granularity shouldBe "month"
                    overviewAll.activeUsers shouldBe 2
                    overviewAll.playsPerDay.map { Triple(it.date, it.endDate, it.playCount) } shouldContainExactly
                        listOf(
                            Triple("2026-01-01", "2026-01-31", 1L),
                            Triple("2026-02-01", "2026-02-28", 4L),
                        )
                    overviewAll.playsPerDay.forEach { it.users.shouldBeEmpty() }

                    // User stats with range=all returns monthly buckets while keeping daily streak and maxDailyPlays exact
                    val aliceAll =
                        MiruJson.decodeFromString<UserStatsResponse>(
                            client.get("/api/v1/users/u-alice/stats?range=all") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.also { it.status shouldBe HttpStatusCode.OK }.bodyAsText(),
                        )
                    aliceAll.granularity shouldBe "month"
                    aliceAll.longestBingeStreakDays shouldBe 3
                    aliceAll.maxDailyPlays shouldBe 2
                    aliceAll.playsPerDay.map { Triple(it.date, it.endDate, it.playCount) } shouldContainExactly
                        listOf(Triple("2026-02-01", "2026-02-28", 4L))

                    // Invalid granularity -> 400 Problem Details
                    val badResp =
                        client.get("/api/v1/stats/overview?range=all&granularity=quarter") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    badResp.status shouldBe HttpStatusCode.BadRequest
                    val badProblem = MiruJson.decodeFromString<ProblemDetails>(badResp.bodyAsText())
                    badProblem.errors?.shouldContainKey("granularity")

                    // Pre-compressed HTTP response negotiation on heatmap (> 1024 bytes): gzip vs identity
                    val gzResp =
                        client.get("/api/v1/stats/heatmap?range=7d") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            header(HttpHeaders.AcceptEncoding, "gzip, deflate")
                        }
                    gzResp.status shouldBe HttpStatusCode.OK
                    gzResp.headers[HttpHeaders.ContentEncoding] shouldBe "gzip"
                    gzResp.headers[HttpHeaders.Vary] shouldBe HttpHeaders.AcceptEncoding
                    val gunzippedJson =
                        GZIPInputStream(ByteArrayInputStream(gzResp.bodyAsBytes())).use {
                            it.readBytes().toString(StandardCharsets.UTF_8)
                        }
                    val decodedFromGz = MiruJson.decodeFromString<HeatmapStatsResponse>(gunzippedJson)
                    decodedFromGz.range shouldBe "7d"

                    // Cache hit served uncompressed when client explicitly declines gzip
                    val plainResp =
                        client.get("/api/v1/stats/heatmap?range=7d") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            header(HttpHeaders.AcceptEncoding, "gzip;q=0")
                        }
                    plainResp.status shouldBe HttpStatusCode.OK
                    plainResp.headers[HttpHeaders.ContentEncoding].shouldBeNull()
                    plainResp.headers[HttpHeaders.Vary] shouldBe HttpHeaders.AcceptEncoding
                    MiruJson.decodeFromString<HeatmapStatsResponse>(plainResp.bodyAsText()) shouldBe decodedFromGz
                }
            }
        }

        test("GET /api/v1/history supports keyset cursor pagination and rejects invalid cursor combinations") {
            createHistoryHarness().use { harness ->
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-strong-password-123").shouldBeRight()
                seedUsersAndHistory(harness)

                testApplication {
                    setupApp(harness)

                    val expectedAll =
                        MiruJson.decodeFromString<HistoryListResponse>(
                            client.get("/api/v1/history?pageSize=50") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.also { it.status shouldBe HttpStatusCode.OK }.bodyAsText(),
                        )
                    expectedAll.nextCursor.shouldBeNull()

                    val walkedIds = mutableListOf<String>()
                    var cursor: String? = null
                    var pagesFetched = 0
                    do {
                        val url =
                            if (cursor == null) {
                                "/api/v1/history?pageSize=2"
                            } else {
                                "/api/v1/history?pageSize=2&cursor=$cursor"
                            }
                        val resp =
                            MiruJson.decodeFromString<HistoryListResponse>(
                                client.get(url) {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }.bodyAsText(),
                            )
                        resp.totalCount shouldBe expectedAll.totalCount
                        walkedIds += resp.items.map { it.id }
                        cursor = resp.nextCursor
                        pagesFetched++
                    } while (cursor != null)
                    walkedIds shouldContainExactly expectedAll.items.map { it.id }
                    pagesFetched shouldBe ((expectedAll.items.size + 1) / 2)

                    // includeTotal=false still emits nextCursor for lightweight cursor browsing
                    val noTotalPage1 =
                        MiruJson.decodeFromString<HistoryListResponse>(
                            client.get("/api/v1/history?pageSize=2&includeTotal=false") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.also { it.status shouldBe HttpStatusCode.OK }.bodyAsText(),
                        )
                    noTotalPage1.totalCount.shouldBeNull()
                    noTotalPage1.totalPages.shouldBeNull()
                    val firstCursor = noTotalPage1.nextCursor.shouldNotBeNull()

                    // Invalid cursor -> 400 Problem Details
                    val badCursorResp =
                        client.get("/api/v1/history?cursor=not-a-valid-cursor!!!") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    badCursorResp.status shouldBe HttpStatusCode.BadRequest
                    MiruJson.decodeFromString<ProblemDetails>(badCursorResp.bodyAsText()).errors?.shouldContainKey("cursor")

                    // Combining cursor with page -> 400 Problem Details
                    val combinedPageResp =
                        client.get("/api/v1/history?cursor=$firstCursor&page=2") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    combinedPageResp.status shouldBe HttpStatusCode.BadRequest
                    MiruJson.decodeFromString<ProblemDetails>(combinedPageResp.bodyAsText()).errors?.shouldContainKey("cursor")

                    // Using cursor with non-stopped_at sort -> 400 Problem Details
                    val wrongSortResp =
                        client.get("/api/v1/history?cursor=$firstCursor&sortBy=title") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    wrongSortResp.status shouldBe HttpStatusCode.BadRequest
                    MiruJson.decodeFromString<ProblemDetails>(wrongSortResp.bodyAsText()).errors?.shouldContainKey("cursor")
                }
            }
        }

        test("GET /api/v1/history supports serverId slug + externalUserId lookup with fail-closed USER RBAC") {
            createHistoryHarness().use { harness ->
                seedUsersAndHistory(harness)
                harness.serverRepo.updateSlug("srv-1", "plex-main").shouldBeRight()
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-password-123").shouldBeRight()
                val aliceAccount =
                    harness.authService
                        .createAccount(
                            username = "alice_u",
                            password = "Alice-password-123",
                            role = MiruRole.USER,
                            linkedMediaUserIds = setOf("u-alice"),
                        )
                        .shouldBeRight()
                val aliceLogin = harness.authService.login(aliceAccount.account.username, "Alice-password-123").shouldBeRight()

                testApplication {
                    setupApp(harness)

                    // Missing serverId -> 400
                    val missingServer =
                        client.get("/api/v1/history?externalUserId=101") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    missingServer.status shouldBe HttpStatusCode.BadRequest

                    // Admin filters by slug + externalUserId
                    val alicePlays =
                        MiruJson.decodeFromString<HistoryListResponse>(
                            client
                                .get("/api/v1/history?serverId=plex-main&externalUserId=101") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    alicePlays.items.isNotEmpty() shouldBe true
                    alicePlays.items.all { it.userId == "u-alice" } shouldBe true

                    // Unknown externalUserId for admin -> empty page
                    val unknownExt =
                        MiruJson.decodeFromString<HistoryListResponse>(
                            client
                                .get("/api/v1/history?serverId=plex-main&externalUserId=does-not-exist") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    unknownExt.items shouldBe emptyList()
                    unknownExt.totalCount shouldBe 0L

                    // USER can query their own externalUserId, forbidden on another user's or unknown externalUserId
                    client
                        .get("/api/v1/history?serverId=plex-main&externalUserId=101") {
                            cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                        }.status shouldBe HttpStatusCode.OK

                    client
                        .get("/api/v1/history?serverId=plex-main&externalUserId=102") {
                            cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                        }.status shouldBe HttpStatusCode.Forbidden

                    client
                        .get("/api/v1/history?serverId=plex-main&externalUserId=does-not-exist") {
                            cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                        }.status shouldBe HttpStatusCode.Forbidden
                }
            }
        }

        test("GET /api/v1/history supports ratingKey, grandparentRatingKey, parentRatingKey filters and populates grandparentRatingKey") {
            val childAdapter =
                object : app.hononeko.miru.adapter.MediaServerAdapter, app.hononeko.miru.adapter.MediaDetailsCapability {
                    override val serverType: String = "plex"
                    override suspend fun checkHealth() = error("unused")
                    override suspend fun fetchActiveSessions() = error("unused")
                    override suspend fun fetchMediaDetails(ratingKey: String) = error("unused")
                    override suspend fun fetchArtwork(path: String, width: Int?, height: Int?) = error("unused")
                    override fun mediaArtworkPath(ratingKey: String, isBackdrop: Boolean): String? = null
                    override suspend fun fetchMediaChildren(
                        ratingKey: String,
                        allLeaves: Boolean,
                    ): arrow.core.Either<app.hononeko.miru.domain.error.MiruError, List<app.hononeko.miru.adapter.MediaItemDetails>> =
                        if (ratingKey == "season-1") {
                            arrow.core.Either.Right(
                                listOf(
                                    app.hononeko.miru.adapter.MediaItemDetails(
                                        ratingKey = "ep-1",
                                        mediaType = app.hononeko.miru.adapter.MediaType.EPISODE,
                                        title = "Pilot",
                                    ),
                                ),
                            )
                        } else {
                            arrow.core.Either.Right(emptyList())
                        }
                }
            val resolver = app.hononeko.miru.adapter.ServerAdapterResolver.single(childAdapter, serverId = "srv-1")
            createHistoryHarness(adapterResolverProvider = { resolver }).use { harness ->
                seedUsersAndHistory(harness)
                harness.serverRepo.updateSlug("srv-1", "plex-main").shouldBeRight()
                harness.libraryRepo
                    .upsertMediaItems(
                        listOf(
                            MediaItemCacheRecord(
                                serverId = "srv-1",
                                ratingKey = "ep-1",
                                sectionKey = "2",
                                mediaType = "episode",
                                title = "Pilot",
                                grandparentTitle = "Severance",
                                grandparentRatingKey = "show-1",
                                addedAtMs = FIXED_NOW_MS,
                                updatedAtMs = FIXED_NOW_MS,
                            ),
                        ),
                    ).shouldBeRight()
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-password-123").shouldBeRight()

                testApplication {
                    setupApp(harness)

                    // Direct ratingKey filter + grandparentRatingKey populated from cache
                    val byRating =
                        MiruJson.decodeFromString<HistoryListResponse>(
                            client
                                .get("/api/v1/history?ratingKey=ep-1") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    byRating.items.isNotEmpty() shouldBe true
                    byRating.items.all { it.ratingKey == "ep-1" && it.grandparentRatingKey == "show-1" } shouldBe true

                    // Detail response also exposes grandparentRatingKey
                    val detail =
                        MiruJson.decodeFromString<HistoryDetailResponse>(
                            client
                                .get("/api/v1/history/${byRating.items.first().id}") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    detail.media.grandparentRatingKey shouldBe "show-1"

                    // grandparentRatingKey resolves leaf keys from DB cache
                    val byShow =
                        MiruJson.decodeFromString<HistoryListResponse>(
                            client
                                .get("/api/v1/history?grandparentRatingKey=show-1") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    byShow.items.map { it.ratingKey }.toSet() shouldBe setOf("ep-1")

                    // parentRatingKey without serverId -> 400
                    client
                        .get("/api/v1/history?parentRatingKey=season-1") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.BadRequest

                    // parentRatingKey with serverId slug resolves via live adapter children
                    val bySeason =
                        MiruJson.decodeFromString<HistoryListResponse>(
                            client
                                .get("/api/v1/history?serverId=plex-main&parentRatingKey=season-1") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    bySeason.items.map { it.ratingKey }.toSet() shouldBe setOf("ep-1")
                }
            }
        }

        test("GET /api/v1/stats/top ranks movies, shows, artists, and users with filters, pagination, RBAC, and supports 1d stats window") {
            createHistoryHarness().use { harness ->
                val dayMs = 86_400_000L
                seedUsersAndHistory(harness)
                harness.serverRepo.updateSlug("srv-1", "plex-main").shouldBeRight()
                harness.libraryRepo
                    .upsertMediaItems(
                        listOf(
                            MediaItemCacheRecord(
                                serverId = "srv-1",
                                ratingKey = "tr-1",
                                sectionKey = "3",
                                mediaType = "track",
                                title = "Joga",
                                grandparentTitle = "Bjork",
                                grandparentRatingKey = "art-bjork",
                                addedAtMs = FIXED_NOW_MS,
                                updatedAtMs = FIXED_NOW_MS,
                            ),
                        ),
                    ).shouldBeRight()
                // Add a recent track play within 24h (1d) and an extra movie play so uniqueViewers differs from plays
                harness.historyRepo
                    .insert(
                        PlaybackHistoryRecord(
                            id = "trk-recent-1",
                            serverId = "srv-1",
                            userId = "u-alice",
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "tr-1",
                                    mediaType = "track",
                                    title = "Joga",
                                    parentTitle = "Homogenic",
                                    grandparentTitle = "Bjork",
                                    librarySectionKey = "3",
                                    durationMs = 300_000L,
                                ),
                            viewOffsetMs = 300_000L,
                            watchedDurationSec = 300,
                            pausedDurationSec = 0,
                            completionPercent = 100.0,
                            isWatched = true,
                            streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                            player = PlayerRecord(playerName = "Plexamp", playerPlatform = "iOS"),
                            startedAtMs = FIXED_NOW_MS - 3_600_000L,
                            stoppedAtMs = FIXED_NOW_MS - 1_800_000L,
                        ),
                    ).shouldBeRight()
                harness.historyRepo
                    .insert(
                        PlaybackHistoryRecord(
                            id = "mov-recent-bob",
                            serverId = "srv-1",
                            userId = "u-bob",
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "mov-1",
                                    mediaType = "movie",
                                    title = "Spirited Away",
                                    year = 2001,
                                    librarySectionKey = "1",
                                    durationMs = 9_000_000L,
                                ),
                            viewOffsetMs = 9_000_000L,
                            watchedDurationSec = 8_500,
                            pausedDurationSec = 0,
                            completionPercent = 95.0,
                            isWatched = true,
                            streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                            player = PlayerRecord(playerName = "Apple TV", playerPlatform = "tvOS"),
                            startedAtMs = FIXED_NOW_MS - 2 * 3_600_000L,
                            stoppedAtMs = FIXED_NOW_MS - 1_000L,
                        ),
                    ).shouldBeRight()

                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-password-123").shouldBeRight()
                val aliceAccount =
                    harness.authService
                        .createAccount(
                            username = "alice_top",
                            password = "Alice-password-123",
                            role = MiruRole.USER,
                            linkedMediaUserIds = setOf("u-alice"),
                        ).shouldBeRight()
                val aliceLogin = harness.authService.login(aliceAccount.account.username, "Alice-password-123").shouldBeRight()

                testApplication {
                    setupApp(harness)

                    // 1. Top movies sorted by uniqueViewers with server slug & days=0
                    val topMovies =
                        MiruJson.decodeFromString<app.hononeko.miru.analytics.service.TopStatsResult>(
                            client
                                .get("/api/v1/stats/top?entity=movies&sortBy=uniqueViewers&days=0&serverId=plex-main") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    topMovies.entity shouldBe "movies"
                    topMovies.sortBy shouldBe "uniqueViewers"
                    topMovies.items.isNotEmpty() shouldBe true
                    topMovies.items.first().title shouldBe "Spirited Away"
                    topMovies.items.first().uniqueViewers shouldBe 2
                    topMovies.items.first().rank shouldBe 1

                    // 2. Top artists resolves artist grandparentRatingKey from cache
                    val topArtists =
                        MiruJson.decodeFromString<app.hononeko.miru.analytics.service.TopStatsResult>(
                            client
                                .get("/api/v1/stats/top?entity=artists&days=1") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    topArtists.items.size shouldBe 1
                    topArtists.items.single().title shouldBe "Bjork"
                    topArtists.items.single().ratingKey shouldBe "art-bjork"

                    // 3. Top users with pagination & custom ISO-8601 from/to
                    val fromIso = Instant.ofEpochMilli(FIXED_NOW_MS - 30 * dayMs).toString()
                    val toIso = Instant.ofEpochMilli(FIXED_NOW_MS).toString()
                    val topUsersPage1 =
                        MiruJson.decodeFromString<app.hononeko.miru.analytics.service.TopStatsResult>(
                            client
                                .get("/api/v1/stats/top?entity=users&from=$fromIso&to=$toIso&limit=1&offset=0") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    topUsersPage1.items.size shouldBe 1
                    topUsersPage1.totalCount shouldBe 2L
                    topUsersPage1.hasMore shouldBe true
                    topUsersPage1.items.single().externalUserId.shouldNotBeNull()

                    val topUsersPage2 =
                        MiruJson.decodeFromString<app.hononeko.miru.analytics.service.TopStatsResult>(
                            client
                                .get("/api/v1/stats/top?entity=users&from=$fromIso&to=$toIso&limit=1&offset=1") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    topUsersPage2.items.size shouldBe 1
                    topUsersPage2.items.single().rank shouldBe 2
                    topUsersPage2.hasMore shouldBe false

                    // 4. USER RBAC: scoped to own plays, uniqueViewers omitted, cannot query another userId
                    val aliceTopMovies =
                        MiruJson.decodeFromString<app.hononeko.miru.analytics.service.TopStatsResult>(
                            client
                                .get("/api/v1/stats/top?entity=movies&days=0") {
                                    cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    aliceTopMovies.items.all { it.uniqueViewers == null } shouldBe true
                    val aliceTopUsers =
                        MiruJson.decodeFromString<app.hononeko.miru.analytics.service.TopStatsResult>(
                            client
                                .get("/api/v1/stats/top?entity=users&days=0") {
                                    cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    aliceTopUsers.items.map { it.userId } shouldBe listOf("u-alice")
                    client
                        .get("/api/v1/stats/top?entity=movies&userId=u-bob") {
                            cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                        }.status shouldBe HttpStatusCode.Forbidden

                    // 5. Validation errors: missing entity, entity=users + sortBy=uniqueViewers, days + from
                    client
                        .get("/api/v1/stats/top") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.BadRequest
                    client
                        .get("/api/v1/stats/top?entity=users&sortBy=uniqueViewers") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.BadRequest
                    client
                        .get("/api/v1/stats/top?entity=movies&days=7&from=$fromIso") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.BadRequest

                    // 6. 1d rolling window works on both /users/{id}/stats and /stats/overview
                    val user1d =
                        MiruJson.decodeFromString<UserStatsResponse>(
                            client
                                .get("/api/v1/users/u-alice/stats?range=1d") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    user1d.range shouldBe "1d"
                    user1d.totalPlays shouldBe 2L

                    val overview1d =
                        MiruJson.decodeFromString<OverviewStatsResponse>(
                            client
                                .get("/api/v1/stats/overview?range=1d") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    overview1d.range shouldBe "1d"
                    overview1d.totalPlays shouldBe 3L
                }
            }
        }

        test("GET /api/v1/history enforces RBAC, key format, and live fan-out limits before calling upstream children") {
            var childCalls = 0
            val childAdapter =
                object : app.hononeko.miru.adapter.MediaServerAdapter, app.hononeko.miru.adapter.MediaDetailsCapability {
                    override val serverType: String = "plex"
                    override suspend fun checkHealth() = error("unused")
                    override suspend fun fetchActiveSessions() = error("unused")
                    override suspend fun fetchMediaDetails(ratingKey: String) = error("unused")
                    override suspend fun fetchArtwork(path: String, width: Int?, height: Int?) = error("unused")
                    override fun mediaArtworkPath(ratingKey: String, isBackdrop: Boolean): String? = null
                    override suspend fun fetchMediaChildren(
                        ratingKey: String,
                        allLeaves: Boolean,
                    ): arrow.core.Either<app.hononeko.miru.domain.error.MiruError, List<app.hononeko.miru.adapter.MediaItemDetails>> {
                        childCalls++
                        return arrow.core.Either.Right(emptyList())
                    }
                }
            val resolver =
                object : app.hononeko.miru.adapter.ServerAdapterResolver {
                    override suspend fun adapterForServer(serverId: String?): app.hononeko.miru.adapter.MediaServerAdapter? =
                        if (serverId == "srv-1" || serverId == "srv-2") childAdapter else null

                    override suspend fun activeServerAdapters(): List<Pair<String?, app.hononeko.miru.adapter.MediaServerAdapter>> =
                        listOf("srv-1" to childAdapter, "srv-2" to childAdapter)
                }

            createHistoryHarness(adapterResolverProvider = { resolver }).use { harness ->
                seedUsersAndHistory(harness)
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-2",
                            slug = "plex-secret",
                            name = "Secret Plex",
                            serverType = "PLEX",
                            baseUrl = "http://plex-secret:32400",
                            machineId = "machine-secret",
                            createdAtMs = FIXED_NOW_MS,
                            updatedAtMs = FIXED_NOW_MS,
                        ),
                    ).shouldBeRight()
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-password-123").shouldBeRight()
                val unlinkedAccount =
                    harness.authService
                        .createAccount(
                            username = "unlinked_user",
                            password = "User-password-123",
                            role = MiruRole.USER,
                            linkedMediaUserIds = emptySet(),
                        ).shouldBeRight()
                val unlinkedLogin = harness.authService.login(unlinkedAccount.account.username, "User-password-123").shouldBeRight()
                val aliceAccount =
                    harness.authService
                        .createAccount(
                            username = "alice_sec",
                            password = "User-password-123",
                            role = MiruRole.USER,
                            linkedMediaUserIds = setOf("u-alice"),
                        ).shouldBeRight()
                val aliceLogin = harness.authService.login(aliceAccount.account.username, "User-password-123").shouldBeRight()

                testApplication {
                    setupApp(harness)

                    // 1. Unlinked USER short-circuits without calling upstream adapter
                    val unlinkedRes =
                        MiruJson.decodeFromString<HistoryListResponse>(
                            client
                                .get("/api/v1/history?serverId=srv-1&parentRatingKey=season-1") {
                                    cookie(SESSION_COOKIE_NAME, unlinkedLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    unlinkedRes.items shouldBe emptyList()
                    childCalls shouldBe 0

                    // 2. USER without linked profile on srv-2 cannot probe srv-2 via parentRatingKey
                    val crossServerRes =
                        MiruJson.decodeFromString<HistoryListResponse>(
                            client
                                .get("/api/v1/history?serverId=plex-secret&parentRatingKey=season-99") {
                                    cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    crossServerRes.items shouldBe emptyList()
                    childCalls shouldBe 0

                    // 3. Invalid ratingKey format and >5 parentRatingKey values fail validation with 400
                    client
                        .get("/api/v1/history?serverId=srv-1&parentRatingKey=../secret") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.BadRequest
                    client
                        .get("/api/v1/history?grandparentRatingKey=bad/key") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.BadRequest
                    client
                        .get(
                            "/api/v1/history?serverId=srv-1&parentRatingKey=s1&parentRatingKey=s2&" +
                                "parentRatingKey=s3&parentRatingKey=s4&parentRatingKey=s5&parentRatingKey=s6",
                        ) {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.BadRequest
                    childCalls shouldBe 0
                }
            }
        }

        test("GET /api/v1/stats/top does not leak live targets from inaccessible servers to USER principals") {
            createHistoryHarness().use { harness ->
                seedUsersAndHistory(harness)
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-2",
                            slug = "plex-private",
                            name = "Private Plex",
                            serverType = "PLEX",
                            baseUrl = "http://plex-private:32400",
                            machineId = "machine-private",
                            createdAtMs = FIXED_NOW_MS,
                            updatedAtMs = FIXED_NOW_MS,
                        ),
                    ).shouldBeRight()
                // Movie "Spirited Away" (2001) is deleted on srv-1 (Alice's server) but live on srv-2 (inaccessible to Alice)
                harness.libraryRepo
                    .upsertMediaItems(
                        listOf(
                            MediaItemCacheRecord(
                                serverId = "srv-2",
                                ratingKey = "secret-mov-999",
                                sectionKey = "9",
                                mediaType = "movie",
                                title = "Spirited Away",
                                year = 2001,
                                addedAtMs = FIXED_NOW_MS,
                                updatedAtMs = FIXED_NOW_MS,
                            ),
                        ),
                    ).shouldBeRight()
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-password-123").shouldBeRight()
                val aliceAccount =
                    harness.authService
                        .createAccount(
                            username = "alice_iso",
                            password = "User-password-123",
                            role = MiruRole.USER,
                            linkedMediaUserIds = setOf("u-alice"),
                        ).shouldBeRight()
                val aliceLogin = harness.authService.login(aliceAccount.account.username, "User-password-123").shouldBeRight()

                testApplication {
                    setupApp(harness)

                    // ADMIN sees cross-server live resolution to srv-2
                    val adminTop =
                        MiruJson.decodeFromString<app.hononeko.miru.analytics.service.TopStatsResult>(
                            client
                                .get("/api/v1/stats/top?entity=movies&days=0") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    adminTop.items.first { it.title == "Spirited Away" }.serverId shouldBe "srv-2"
                    adminTop.items.first { it.title == "Spirited Away" }.ratingKey shouldBe "secret-mov-999"

                    // USER does NOT receive srv-2's serverId or ratingKey
                    val aliceTop =
                        MiruJson.decodeFromString<app.hononeko.miru.analytics.service.TopStatsResult>(
                            client
                                .get("/api/v1/stats/top?entity=movies&days=0") {
                                    cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    val aliceMovie = aliceTop.items.first { it.title == "Spirited Away" }
                    aliceMovie.serverId shouldBe "srv-1"
                    aliceMovie.ratingKey shouldBe "mov-1"
                }
            }
        }

        test("GET /api/v1/history grandparentRatingKey handles 5,000+ cached episodes and fails closed on live overflow") {
            val liveCalls = mutableListOf<Pair<String, Boolean>>()
            val childAdapter =
                object : app.hononeko.miru.adapter.MediaServerAdapter, app.hononeko.miru.adapter.MediaDetailsCapability {
                    override val serverType: String = "plex"
                    override suspend fun checkHealth() = error("unused")
                    override suspend fun fetchActiveSessions() = error("unused")
                    override suspend fun fetchMediaDetails(ratingKey: String) = error("unused")
                    override suspend fun fetchArtwork(path: String, width: Int?, height: Int?) = error("unused")
                    override fun mediaArtworkPath(ratingKey: String, isBackdrop: Boolean): String? = null
                    override suspend fun fetchMediaChildren(
                        ratingKey: String,
                        allLeaves: Boolean,
                    ): arrow.core.Either<app.hononeko.miru.domain.error.MiruError, List<app.hononeko.miru.adapter.MediaItemDetails>> {
                        liveCalls += ratingKey to allLeaves
                        return when (ratingKey) {
                            "show-uncached" ->
                                arrow.core.Either.Right(
                                    listOf(
                                        app.hononeko.miru.adapter.MediaItemDetails(
                                            ratingKey = "ep-live-1",
                                            mediaType = app.hononeko.miru.adapter.MediaType.EPISODE,
                                            title = "Uncached Pilot",
                                        ),
                                    ),
                                )
                            "show-too-large" ->
                                arrow.core.Either.Left(
                                    app.hononeko.miru.domain.error.MiruError.ValidationError(
                                        message = "Media item exceeds maximum supported children (5000)",
                                        fieldErrors = mapOf("ratingKey" to "container has more than 5000 child items"),
                                    ),
                                )
                            "season-5000" ->
                                arrow.core.Either.Right(
                                    (1..5_000).map { n ->
                                        app.hononeko.miru.adapter.MediaItemDetails(
                                            ratingKey = "9${n.toString().padStart(4, '0')}",
                                            mediaType = app.hononeko.miru.adapter.MediaType.EPISODE,
                                            title = "Episode $n",
                                        )
                                    },
                                )
                            "season-extra" ->
                                arrow.core.Either.Right(
                                    listOf(
                                        app.hononeko.miru.adapter.MediaItemDetails(
                                            ratingKey = "ep-overflow-5001",
                                            mediaType = app.hononeko.miru.adapter.MediaType.EPISODE,
                                            title = "Overflow Episode",
                                        ),
                                    ),
                                )
                            else -> arrow.core.Either.Right(emptyList())
                        }
                    }
                }
            val resolver = app.hononeko.miru.adapter.ServerAdapterResolver.single(childAdapter, serverId = "srv-1")
            createHistoryHarness(adapterResolverProvider = { resolver }).use { harness ->
                seedUsersAndHistory(harness)
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-2",
                            slug = "plex-other",
                            name = "Other Plex",
                            serverType = "PLEX",
                            baseUrl = "http://plex-other:32400",
                            machineId = "machine-other",
                            createdAtMs = FIXED_NOW_MS,
                            updatedAtMs = FIXED_NOW_MS,
                        ),
                    ).shouldBeRight()
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "u-other",
                            serverId = "srv-2",
                            externalUserId = "ext-other",
                            username = "other",
                            displayName = "Other",
                            email = null,
                            thumbUrl = null,
                            isAdmin = false,
                            lastSeenAtMs = FIXED_NOW_MS,
                            createdAtMs = FIXED_NOW_MS,
                            updatedAtMs = FIXED_NOW_MS,
                        ),
                    ).shouldBeRight()
                harness.libraryRepo
                    .upsertMediaItems(
                        buildList(5_001) {
                            add(
                                MediaItemCacheRecord(
                                    serverId = "srv-1",
                                    ratingKey = "123",
                                    sectionKey = "2",
                                    mediaType = "show",
                                    title = "Series",
                                    addedAtMs = FIXED_NOW_MS,
                                    updatedAtMs = FIXED_NOW_MS,
                                ),
                            )
                            for (n in 1..5_000) {
                                add(
                                    MediaItemCacheRecord(
                                        serverId = "srv-1",
                                        ratingKey = "9${n.toString().padStart(4, '0')}",
                                        sectionKey = "2",
                                        mediaType = "episode",
                                        title = "Episode $n",
                                        grandparentTitle = "Series",
                                        grandparentRatingKey = "123",
                                        addedAtMs = FIXED_NOW_MS,
                                        updatedAtMs = FIXED_NOW_MS,
                                    ),
                                )
                            }
                        },
                    ).shouldBeRight()
                harness.historyRepo
                    .insert(
                        PlaybackHistoryRecord(
                            id = "h-ep-95000",
                            serverId = "srv-1",
                            userId = "u-alice",
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "95000",
                                    mediaType = "episode",
                                    title = "Episode 5000",
                                    grandparentTitle = "Series",
                                    librarySectionKey = "2",
                                    durationMs = 60_000L,
                                ),
                            viewOffsetMs = 60_000L,
                            watchedDurationSec = 60,
                            pausedDurationSec = 0,
                            completionPercent = 100.0,
                            isWatched = true,
                            streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                            player = PlayerRecord(playerName = "Chrome", playerPlatform = "Web"),
                            startedAtMs = FIXED_NOW_MS - 120_000L,
                            stoppedAtMs = FIXED_NOW_MS - 60_000L,
                        ),
                    ).shouldBeRight()
                harness.historyRepo
                    .insert(
                        PlaybackHistoryRecord(
                            id = "h-srv2-95000",
                            serverId = "srv-2",
                            userId = "u-other",
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "95000",
                                    mediaType = "movie",
                                    title = "Colliding Movie",
                                    librarySectionKey = "1",
                                    durationMs = 60_000L,
                                ),
                            viewOffsetMs = 60_000L,
                            watchedDurationSec = 60,
                            pausedDurationSec = 0,
                            completionPercent = 100.0,
                            isWatched = true,
                            streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                            player = PlayerRecord(playerName = "Chrome", playerPlatform = "Web"),
                            startedAtMs = FIXED_NOW_MS - 180_000L,
                            stoppedAtMs = FIXED_NOW_MS - 120_000L,
                        ),
                    ).shouldBeRight()
                harness.historyRepo
                    .insert(
                        PlaybackHistoryRecord(
                            id = "h-live-uncached",
                            serverId = "srv-1",
                            userId = "u-alice",
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "ep-live-1",
                                    mediaType = "episode",
                                    title = "Uncached Pilot",
                                    grandparentTitle = "Uncached Show",
                                    librarySectionKey = "2",
                                    durationMs = 60_000L,
                                ),
                            viewOffsetMs = 60_000L,
                            watchedDurationSec = 60,
                            pausedDurationSec = 0,
                            completionPercent = 100.0,
                            isWatched = true,
                            streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                            player = PlayerRecord(playerName = "Chrome", playerPlatform = "Web"),
                            startedAtMs = FIXED_NOW_MS - 240_000L,
                            stoppedAtMs = FIXED_NOW_MS - 180_000L,
                        ),
                    ).shouldBeRight()
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-password-123").shouldBeRight()

                testApplication {
                    setupApp(harness)

                    // 1. Exact #496 scenario: 5,000 cached episodes, single play on the 5,000th episode (95000)
                    val byShow =
                        MiruJson.decodeFromString<HistoryListResponse>(
                            client
                                .get("/api/v1/history?serverId=srv-1&grandparentRatingKey=123&pageSize=1&includeTotal=true") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    byShow.totalCount shouldBe 1L
                    byShow.items.map { it.ratingKey to it.grandparentRatingKey } shouldBe listOf("95000" to "123")
                    liveCalls shouldBe emptyList()

                    // 2. Unscoped query does not leak unrelated srv-2 play sharing ratingKey=95000
                    val byShowUnscoped =
                        MiruJson.decodeFromString<HistoryListResponse>(
                            client
                                .get("/api/v1/history?grandparentRatingKey=123&includeTotal=true") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    byShowUnscoped.totalCount shouldBe 1L
                    byShowUnscoped.items.map { it.serverId to it.ratingKey } shouldBe listOf("srv-1" to "95000")

                    // 3. Mixed cached + uncached grandparentRatingKey queries live only for uncached key and returns both plays
                    val mixedShow =
                        MiruJson.decodeFromString<HistoryListResponse>(
                            client
                                .get("/api/v1/history?serverId=srv-1&grandparentRatingKey=123&grandparentRatingKey=show-uncached") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    mixedShow.totalCount shouldBe 2L
                    mixedShow.items.map { it.ratingKey } shouldBe listOf("95000", "ep-live-1")
                    liveCalls shouldBe listOf("show-uncached" to true)

                    // 4. Uncached grandparentRatingKey exceeding live adapter limit fails closed with 400 (no silent false zero)
                    client
                        .get("/api/v1/history?serverId=srv-1&grandparentRatingKey=show-too-large") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.BadRequest

                    // 5. More than 5 uncached grandparentRatingKey values fail closed with 400
                    client
                        .get(
                            "/api/v1/history?serverId=srv-1&grandparentRatingKey=u1&grandparentRatingKey=u2&" +
                                "grandparentRatingKey=u3&grandparentRatingKey=u4&grandparentRatingKey=u5&grandparentRatingKey=u6",
                        ) {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.BadRequest

                    // 6. Live parentRatingKey with exactly 5,000 children preserves the 5,000th child (not clipped by parent key)
                    val exactParentCap =
                        MiruJson.decodeFromString<HistoryListResponse>(
                            client
                                .get("/api/v1/history?serverId=srv-1&parentRatingKey=season-5000&includeTotal=true") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    exactParentCap.totalCount shouldBe 1L
                    exactParentCap.items.map { it.ratingKey } shouldBe listOf("95000")

                    // 7. Live parentRatingKey expansion exceeding 5,000 children fails closed with 400 instead of truncating
                    client
                        .get("/api/v1/history?serverId=srv-1&parentRatingKey=season-5000&parentRatingKey=season-extra") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.BadRequest
                }
            }
        }

        test("GET /api/v1/history/{id} preserves full and scoped IPv6 client addresses in detail responses") {
            createHistoryHarness().use { harness ->
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-strong-password-123").shouldBeRight()
                seedUsersAndHistory(harness)
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "u-v6",
                            serverId = "srv-1",
                            externalUserId = "ext-v6",
                            username = "ipv6user",
                            displayName = "IPv6 User",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                val fullWanIpv6 = "2001:0db8:85a3:0000:0000:8a2e:0370:7334"
                val scopedLanIpv6 = "fe80::1ff:fe23:4567:890a%eth0"

                harness.historyRepo
                    .insert(
                        historyMovieRecord(
                            id = "hist-ipv6-wan",
                            userId = "u-v6",
                            ratingKey = "99001",
                            title = "IPv6 WAN Movie",
                            year = 2025,
                            thumbPath = null,
                            watchedDurationSec = 1_800,
                            pausedDurationSec = 0,
                            completionPercent = 92.0,
                            streamTech = StreamTechRecord(streamDecision = "direct_play"),
                            player =
                                PlayerRecord(
                                    playerName = "Living Room Apple TV",
                                    playerPlatform = "tvOS",
                                    playerProduct = "Plex for Apple TV",
                                    ipAddress = fullWanIpv6,
                                    location = "wan",
                                ),
                            startedAt = "2026-04-14T20:00:00Z",
                            stoppedAt = "2026-04-14T20:30:00Z",
                        ),
                    ).shouldBeRight()
                harness.historyRepo
                    .insert(
                        historyMovieRecord(
                            id = "hist-ipv6-lan",
                            userId = "u-v6",
                            ratingKey = "99002",
                            title = "IPv6 LAN Movie",
                            year = 2025,
                            thumbPath = null,
                            watchedDurationSec = 1_800,
                            pausedDurationSec = 0,
                            completionPercent = 98.0,
                            streamTech = StreamTechRecord(streamDecision = "direct_play"),
                            player =
                                PlayerRecord(
                                    playerName = "Bedroom Shield",
                                    playerPlatform = "Android TV",
                                    playerProduct = "Jellyfin for Android TV",
                                    ipAddress = scopedLanIpv6,
                                    location = "lan",
                                ),
                            startedAt = "2026-04-14T21:00:00Z",
                            stoppedAt = "2026-04-14T21:30:00Z",
                        ),
                    ).shouldBeRight()

                testApplication {
                    setupApp(harness)

                    val wanResp =
                        client.get("/api/v1/history/hist-ipv6-wan") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    wanResp.status shouldBe HttpStatusCode.OK
                    val wanDetail = MiruJson.decodeFromString<HistoryDetailResponse>(wanResp.bodyAsText())
                    wanDetail.player.ipAddress shouldBe fullWanIpv6
                    wanDetail.player.location shouldBe "wan"

                    val lanResp =
                        client.get("/api/v1/history/hist-ipv6-lan") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    lanResp.status shouldBe HttpStatusCode.OK
                    val lanDetail = MiruJson.decodeFromString<HistoryDetailResponse>(lanResp.bodyAsText())
                    lanDetail.player.ipAddress shouldBe scopedLanIpv6
                    lanDetail.player.location shouldBe "lan"
                }
            }
        }

        test(
            "GET /api/v1/stats/overview/daily-media and /api/v1/stats/users/{userId}/daily-media " +
                "enforce validation, RBAC, and serverId scoping",
        ) {
            createHistoryHarness().use { harness ->
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-strong-password-123").shouldBeRight()
                seedUsersAndHistory(harness)
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-2",
                            slug = "jelly-two",
                            name = "Jelly Two",
                            serverType = "JELLYFIN",
                            machineId = "mach-2",
                            baseUrl = "http://jelly.local:8096",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "u-alice-jf",
                            serverId = "srv-2",
                            externalUserId = "jf-101",
                            username = "alice_jf",
                            displayName = "Alice JF",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                val aliceAccount =
                    harness.authService
                        .createAccount(
                            username = "alice_daily",
                            email = "alice-daily@miru.test",
                            password = "User-strong-password-123",
                            role = MiruRole.USER,
                            linkedMediaUserIds = setOf("u-alice", "u-alice-jf"),
                        ).shouldBeRight()
                val aliceLogin =
                    harness.authService.login("alice_daily", "User-strong-password-123").shouldBeRight()
                val unlinkedAccount =
                    harness.authService
                        .createAccount(
                            username = "unlinked_daily",
                            email = "unlinked-daily@miru.test",
                            password = "User-strong-password-123",
                            role = MiruRole.USER,
                            linkedMediaUserIds = emptySet(),
                        ).shouldBeRight()
                val unlinkedLogin =
                    harness.authService.login(unlinkedAccount.account.username, "User-strong-password-123").shouldBeRight()

                harness.historyRepo
                    .insert(
                        historyMovieRecord(
                            id = "hist-jf-apr14",
                            userId = "u-alice-jf",
                            ratingKey = "jf-mov-1",
                            title = "Dune Part Two",
                            year = 2024,
                            thumbPath = null,
                            watchedDurationSec = 6_000,
                            pausedDurationSec = 0,
                            completionPercent = 99.0,
                            streamTech = StreamTechRecord(streamDecision = "direct_play"),
                            player = PlayerRecord(playerName = "Web", playerPlatform = "Chrome"),
                            startedAt = "2026-04-14T15:00:00Z",
                            stoppedAt = "2026-04-14T16:40:00Z",
                        ).copy(serverId = "srv-2"),
                    ).shouldBeRight()

                testApplication {
                    setupApp(harness)

                    // 401 unauthenticated
                    client.get("/api/v1/stats/overview/daily-media?date=2026-04-14").status shouldBe HttpStatusCode.Unauthorized
                    client.get("/api/v1/stats/users/u-alice/daily-media?date=2026-04-14").status shouldBe HttpStatusCode.Unauthorized

                    // 400 validation errors
                    for (badUrl in listOf(
                        "/api/v1/stats/overview/daily-media",
                        "/api/v1/stats/overview/daily-media?date=2026-02-30",
                        "/api/v1/stats/overview/daily-media?date=invalid",
                        "/api/v1/stats/overview/daily-media?date=2026-04-14&metric=bogus",
                        "/api/v1/stats/overview/daily-media?date=2026-04-14&tz=Bad/Zone",
                        "/api/v1/stats/users/u-alice/daily-media",
                        "/api/v1/stats/users/u-alice/daily-media?date=2026-04-99",
                        "/api/v1/stats/overview?range=7d&includeDailyMedia=maybe",
                        "/api/v1/users/u-alice/stats?range=7d&includeDailyMedia=yes",
                    )) {
                        val resp =
                            client.get(badUrl) {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }
                        resp.status shouldBe HttpStatusCode.BadRequest
                        val problem = MiruJson.decodeFromString<ProblemDetails>(resp.bodyAsText())
                        problem.status shouldBe 400
                    }

                    // 403 USER accessing another user's daily media; 404 unknown user
                    val forbiddenResp =
                        client.get("/api/v1/stats/users/u-bob/daily-media?date=2026-04-14") {
                            cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                        }
                    forbiddenResp.status shouldBe HttpStatusCode.Forbidden

                    val notFoundResp =
                        client.get("/api/v1/stats/users/u-does-not-exist/daily-media?date=2026-04-14") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    notFoundResp.status shouldBe HttpStatusCode.NotFound

                    // Unlinked USER gets empty list on overview daily-media
                    val unlinkedResp =
                        MiruJson.decodeFromString<DailyMediaResponse>(
                            client
                                .get("/api/v1/stats/overview/daily-media?date=2026-04-14") {
                                    cookie(SESSION_COOKIE_NAME, unlinkedLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    unlinkedResp.media.shouldBeEmpty()

                    // Linked cross-server account aggregates both servers by canonical accountId and narrows by serverId slug
                    val aliceAllServers =
                        MiruJson.decodeFromString<DailyMediaResponse>(
                            client
                                .get("/api/v1/stats/users/${aliceAccount.account.id}/daily-media?date=2026-04-14") {
                                    cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    aliceAllServers.media.map { it.title } shouldContainExactly listOf("Dune Part Two", "Frieren")

                    val aliceSlugFiltered =
                        MiruJson.decodeFromString<DailyMediaResponse>(
                            client
                                .get("/api/v1/stats/users/${aliceAccount.account.id}/daily-media?date=2026-04-14&serverId=jelly-two") {
                                    cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    aliceSlugFiltered.media.map { it.title } shouldContainExactly listOf("Dune Part Two")

                    // Empty day returns 200 with empty media array
                    val emptyDay =
                        MiruJson.decodeFromString<DailyMediaResponse>(
                            client
                                .get("/api/v1/stats/overview/daily-media?date=2026-04-01") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    emptyDay.date shouldBe "2026-04-01"
                    emptyDay.media.shouldBeEmpty()
                }
            }
        }
    })
