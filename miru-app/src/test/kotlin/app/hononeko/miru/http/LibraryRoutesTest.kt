package app.hononeko.miru.http

import app.hononeko.miru.MiruJson
import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.analytics.cache.StatsCacheEndpoint
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.analytics.cache.invalidatingStats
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
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.library.LibraryAggregates
import app.hononeko.miru.library.LibrarySyncMode
import app.hononeko.miru.library.LibrarySyncSummary
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.LibrarySnapshotRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaItemTechRecord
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
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.analytics.service.LibraryQueryService
import app.hononeko.miru.service.LibrarySyncTrigger
import app.hononeko.miru.analytics.service.normalizeStorageRoiTier
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.maps.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.cookie
import io.ktor.client.request.get
import io.ktor.client.request.post
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import java.nio.file.Files
import java.nio.file.Path
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.MediaRouteDeps

private const val SECRET_PLEX_TOKEN = "secret-plex-token-never-expose"
private const val SECRET_PLEX_URL = "http://internal-plex.lan:32400"

private class LibraryRouteHarness(
    val tempDir: Path,
    val dbHandle: DatabaseHandle,
    val appConfig: AppConfig,
    val authService: AuthService,
    val serverRepo: ExposedMediaServerRepository,
    val userRepo: ExposedUserRepository,
    val libraryRepo: ExposedLibraryRepository,
    val queryService: LibraryQueryService,
) : AutoCloseable {
    override fun close() {
        dbHandle.close()
        tempDir.toFile().deleteRecursively()
    }
}

private fun createLibraryRouteHarness(): LibraryRouteHarness {
    val dir = Files.createTempDirectory("miru-lib-routes-")
    val dbPath = dir.resolve("miru.db").toString()
    val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
    val authConfig =
        AuthConfig(
            mode = AuthMode.LOCAL,
            sessionSecret = "super-secret-session-signing-key-32-chars",
        )
    val userRepo = ExposedUserRepository(handle)
    val authService =
        AuthService(
            accountRepository = ExposedAuthAccountRepository(handle),
            sessionRepository = ExposedAuthSessionRepository(handle),
            apiKeyRepository = ExposedApiKeyRepository(handle),
            userRepository = userRepo,
            passwordHasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1)),
            authConfig = authConfig,
        )
    val appConfig =
        AppConfig(
            server = ServerConfig(host = "127.0.0.1", port = 8080),
            database = DatabaseConfig.Sqlite(dbPath),
            session = SessionConfig(),
            auth = authConfig,
        )
    val serverRepo = ExposedMediaServerRepository(handle)
    val libraryRepo = ExposedLibraryRepository(handle)
    val historyRepo = ExposedPlaybackHistoryRepository(handle)
    return LibraryRouteHarness(
        tempDir = dir,
        dbHandle = handle,
        appConfig = appConfig,
        authService = authService,
        serverRepo = serverRepo,
        userRepo = userRepo,
        libraryRepo = libraryRepo,
        queryService =
            LibraryQueryService(
                libraryRepository = libraryRepo,
                mediaServerRepository = serverRepo,
                historyReadRepository = historyRepo,
            ),
    )
}

private suspend fun seedSampleLibraryData(harness: LibraryRouteHarness) {
    harness.serverRepo
        .upsert(
            MediaServerRecord(
                id = "srv-1",
                name = "KerrLab Plex",
                serverType = "plex",
                machineId = "mach-1",
                baseUrl = SECRET_PLEX_URL,
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            ),
        ).shouldBeRight()
    seedSampleSections(harness)
    seedSampleSnapshots(harness)
    seedSampleMediaItems(harness)
}

private suspend fun seedSampleSections(harness: LibraryRouteHarness) {
    harness.libraryRepo
        .upsertSection(
            LibrarySectionRecord(
                serverId = "srv-1",
                sectionKey = "1",
                title = "Movies",
                sectionType = "movie",
                itemCount = 120,
                childCount = 0,
                leafCount = 120,
                totalSizeBytes = 1_200_000_000_000L,
                totalDurationMs = 720_000_000L,
                lastSyncedAtMs = 50_000L,
                updatedAtMs = 50_000L,
            ),
        ).shouldBeRight()

    harness.libraryRepo
        .upsertSection(
            LibrarySectionRecord(
                serverId = "srv-1",
                sectionKey = "2",
                title = "TV Shows",
                sectionType = "show",
                itemCount = 25,
                childCount = 70,
                leafCount = 850,
                totalSizeBytes = 900_000_000_000L,
                totalDurationMs = 1_500_000_000L,
                lastSyncedAtMs = 50_000L,
                updatedAtMs = 50_000L,
            ),
        ).shouldBeRight()
}

private suspend fun seedSampleSnapshots(harness: LibraryRouteHarness) {
    val aggOlder =
        LibraryAggregates(
            byResolution = mapOf("1080p" to 110),
            byVideoCodec = mapOf("H.264" to 110),
            byAudioCodec = mapOf("AAC" to 110),
        )
    val aggLatest =
        LibraryAggregates(
            byResolution = mapOf("4K" to 40, "1080p" to 80),
            byVideoCodec = mapOf("HEVC" to 40, "H.264" to 80),
            byAudioCodec = mapOf("EAC3" to 40, "AAC" to 80),
        )

    harness.libraryRepo
        .insertSnapshot(
            LibrarySnapshotRecord(
                id = "snap-1",
                serverId = "srv-1",
                sectionKey = "1",
                capturedAtMs = 10_000L,
                itemCount = 110,
                childCount = 0,
                leafCount = 110,
                totalSizeBytes = 1_000_000_000_000L,
                totalDurationMs = 660_000_000L,
                aggregatesJson = MiruJson.encodeToString(aggOlder),
            ),
        ).shouldBeRight()

    harness.libraryRepo
        .insertSnapshot(
            LibrarySnapshotRecord(
                id = "snap-2",
                serverId = "srv-1",
                sectionKey = "1",
                capturedAtMs = 50_000L,
                itemCount = 120,
                childCount = 0,
                leafCount = 120,
                totalSizeBytes = 1_200_000_000_000L,
                totalDurationMs = 720_000_000L,
                aggregatesJson = MiruJson.encodeToString(aggLatest),
            ),
        ).shouldBeRight()
}

private suspend fun seedSampleMediaItems(harness: LibraryRouteHarness) {
    harness.libraryRepo
        .upsertMediaItems(
            listOf(
                MediaItemCacheRecord(
                    serverId = "srv-1",
                    ratingKey = "rk-1",
                    sectionKey = "1",
                    mediaType = "movie",
                    title = "Spirited Away",
                    year = 2001,
                    thumbPath = "/library/metadata/rk-1/thumb/1700000000",
                    durationMs = 7_500_000L,
                    tech =
                        MediaItemTechRecord(
                            fileSizeBytes = 11_000_000_000L,
                            videoResolution = "1080",
                            videoCodec = "h264",
                            audioCodec = "dts",
                        ),
                    addedAtMs = 30_000L,
                    updatedAtMs = 50_000L,
                ),
                MediaItemCacheRecord(
                    serverId = "srv-1",
                    ratingKey = "rk-2",
                    sectionKey = "1",
                    mediaType = "movie",
                    title = "Akira",
                    year = 1988,
                    thumbPath = null,
                    durationMs = 7_440_000L,
                    tech =
                        MediaItemTechRecord(
                            fileSizeBytes = 15_000_000_000L,
                            videoResolution = "4k",
                            videoCodec = "hevc",
                            audioCodec = "aac",
                        ),
                    addedAtMs = 45_000L,
                    updatedAtMs = 50_000L,
                ),
            ),
        ).shouldBeRight()
}

private fun ApplicationTestBuilder.setupLibraryApp(
    harness: LibraryRouteHarness,
    syncTrigger: LibrarySyncTrigger? = null,
) {
    application {
        miruModule(
            config = harness.appConfig,
            auth = AuthRouteDeps(authService = harness.authService),
            media =
                MediaRouteDeps(
                libraryQueryService = harness.queryService,
                librarySyncTrigger = syncTrigger,
                ),
        )
    }
}

class LibraryRoutesTest :
    FunSpec({
        test("enforces auth, lists libraries, returns stats with decoded aggregates and snapshots, and returns recent with artwork proxy") {
            createLibraryRouteHarness().use { harness ->
                seedSampleLibraryData(harness)
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-password-123").shouldBeRight()
                harness.authService.createAccount("viewer", "Viewer-password-123", role = MiruRole.USER).shouldBeRight()
                val userLogin = harness.authService.login("viewer", "Viewer-password-123").shouldBeRight()

                testApplication {
                    setupLibraryApp(harness)

                    // Unauthenticated rejected
                    client.get("/api/v1/libraries").status shouldBe HttpStatusCode.Unauthorized
                    client.get("/api/v1/libraries/recent").status shouldBe HttpStatusCode.Unauthorized
                    client.get("/api/v1/libraries/hygiene").status shouldBe HttpStatusCode.Unauthorized
                    client.get("/api/v1/libraries/1").status shouldBe HttpStatusCode.Unauthorized
                    client.get("/api/v1/libraries/1/stats").status shouldBe HttpStatusCode.Unauthorized
                    client.get("/api/v1/libraries/1/recent").status shouldBe HttpStatusCode.Unauthorized
                    client.get("/api/v1/libraries/1/stale").status shouldBe HttpStatusCode.Unauthorized

                    // Unlinked USER sees empty library list & recent list and receives 403 on hygiene/detail/stats/recent/stale
                    val unlinkedListResp =
                        client.get("/api/v1/libraries") {
                            cookie(SESSION_COOKIE_NAME, userLogin.signedToken)
                        }
                    unlinkedListResp.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<LibraryListResponse>(unlinkedListResp.bodyAsText()).libraries.shouldBeEmpty()
                    val unlinkedRecentResp =
                        client.get("/api/v1/libraries/recent") {
                            cookie(SESSION_COOKIE_NAME, userLogin.signedToken)
                        }
                    unlinkedRecentResp.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<CrossLibraryRecentListResponse>(unlinkedRecentResp.bodyAsText()).items.shouldBeEmpty()
                    client
                        .get("/api/v1/libraries/hygiene") { cookie(SESSION_COOKIE_NAME, userLogin.signedToken) }
                        .status shouldBe HttpStatusCode.Forbidden
                    client
                        .get("/api/v1/libraries/1") { cookie(SESSION_COOKIE_NAME, userLogin.signedToken) }
                        .status shouldBe HttpStatusCode.Forbidden
                    client
                        .get("/api/v1/libraries/1/stats") { cookie(SESSION_COOKIE_NAME, userLogin.signedToken) }
                        .status shouldBe HttpStatusCode.Forbidden
                    client
                        .get("/api/v1/libraries/1/recent") { cookie(SESSION_COOKIE_NAME, userLogin.signedToken) }
                        .status shouldBe HttpStatusCode.Forbidden
                    client
                        .get("/api/v1/libraries/1/stale") { cookie(SESSION_COOKIE_NAME, userLogin.signedToken) }
                        .status shouldBe HttpStatusCode.Forbidden

                    // ADMIN reads full libraries list and single section without exposing secrets
                    val listResp =
                        client.get("/api/v1/libraries") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    listResp.status shouldBe HttpStatusCode.OK
                    val listBody = listResp.bodyAsText()
                    listBody shouldNotContain SECRET_PLEX_TOKEN
                    listBody shouldNotContain SECRET_PLEX_URL
                    val libraries = MiruJson.decodeFromString<LibraryListResponse>(listBody).libraries
                    libraries shouldHaveSize 2
                    libraries.map { it.sectionKey } shouldContainExactly listOf("1", "2")
                    libraries.first().totalSizeBytes shouldBe 1_200_000_000_000L

                    val sectionResp =
                        client.get("/api/v1/libraries/1") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    sectionResp.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<LibrarySectionResponse>(sectionResp.bodyAsText()).title shouldBe "Movies"

                    // Stats endpoint returns section, aggregates from latest snapshot, and snapshot history
                    val statsResp =
                        client.get("/api/v1/libraries/1/stats") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    statsResp.status shouldBe HttpStatusCode.OK
                    val stats = MiruJson.decodeFromString<LibraryStatsResponse>(statsResp.bodyAsText())
                    stats.section.title shouldBe "Movies"
                    stats.byResolution shouldContainExactly mapOf("4K" to 40, "1080p" to 80)
                    stats.byVideoCodec shouldContainExactly mapOf("HEVC" to 40, "H.264" to 80)
                    stats.byAudioCodec shouldContainExactly mapOf("EAC3" to 40, "AAC" to 80)
                    stats.snapshots.map { it.id } shouldContainExactly listOf("snap-2", "snap-1")
                    stats.growth shouldContainExactly
                        listOf(
                            LibraryGrowthDayResponse(
                                date = "1970-01-01",
                                added = 10L,
                                removed = 0L,
                                sizeDeltaBytes = 200_000_000_000L,
                            ),
                        )

                    // Filtered snapshot window preserves latest breakdown
                    val windowResp =
                        client.get("/api/v1/libraries/1/stats?from=5000&to=20000&limit=10") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    windowResp.status shouldBe HttpStatusCode.OK
                    val windowStats = MiruJson.decodeFromString<LibraryStatsResponse>(windowResp.bodyAsText())
                    windowStats.snapshots.map { it.id } shouldContainExactly listOf("snap-1")
                    windowStats.byResolution shouldContainExactly mapOf("4K" to 40, "1080p" to 80)
                    windowStats.growth.shouldBeEmpty()

                    // Recent endpoint maps thumbPath to artwork proxy URL and omits internal Plex paths/tokens
                    val recentResp =
                        client.get("/api/v1/libraries/1/recent?limit=10") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    recentResp.status shouldBe HttpStatusCode.OK
                    val recentText = recentResp.bodyAsText()
                    recentText shouldNotContain SECRET_PLEX_TOKEN
                    recentText shouldNotContain SECRET_PLEX_URL
                    recentText shouldNotContain "/library/metadata/rk-1/thumb"
                    val recent = MiruJson.decodeFromString<RecentMediaListResponse>(recentText)
                    recent.sectionKey shouldBe "1"
                    recent.items.map { it.ratingKey to it.thumbUrl } shouldContainExactly
                        listOf(
                            "rk-2" to null,
                            "rk-1" to "/api/v1/media/rk-1/thumb?serverId=srv-1&v=${shortArtworkVersionHash("1700000000")}",
                        )

                    // Stale endpoint returns unwatched items sorted by size_desc or age_desc with proxied thumbUrl
                    val staleResp =
                        client.get("/api/v1/libraries/1/stale?unwatchedDays=180&sort=size_desc") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    staleResp.status shouldBe HttpStatusCode.OK
                    val staleText = staleResp.bodyAsText()
                    staleText shouldNotContain SECRET_PLEX_TOKEN
                    staleText shouldNotContain SECRET_PLEX_URL
                    staleText shouldNotContain "/library/metadata/rk-1/thumb"
                    val stale = MiruJson.decodeFromString<StaleMediaListResponse>(staleText)
                    stale.sectionKey shouldBe "1"
                    stale.unwatchedDays shouldBe 180
                    stale.sort shouldBe "size_desc"
                    stale.totalStaleCount shouldBe 2
                    stale.neverPlayedCount shouldBe 2
                    stale.totalReclaimableBytes shouldBe 26_000_000_000L
                    stale.items.map { it.ratingKey to it.thumbUrl } shouldContainExactly
                        listOf(
                            "rk-2" to null,
                            "rk-1" to "/api/v1/media/rk-1/thumb?serverId=srv-1&v=${shortArtworkVersionHash("1700000000")}",
                        )

                    val staleAgeResp =
                        client.get("/api/v1/libraries/1/stale?unwatchedDays=0&sort=age_desc") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    staleAgeResp.status shouldBe HttpStatusCode.OK
                    val staleAge = MiruJson.decodeFromString<StaleMediaListResponse>(staleAgeResp.bodyAsText())
                    staleAge.unwatchedDays shouldBe 0
                    staleAge.sort shouldBe "age_desc"
                    staleAge.items.map { it.ratingKey } shouldContainExactly listOf("rk-1", "rk-2")

                    val stalePage1 =
                        MiruJson.decodeFromString<StaleMediaListResponse>(
                            client.get("/api/v1/libraries/1/stale?unwatchedDays=180&sort=size_desc&limit=1&offset=0") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    stalePage1.totalStaleCount shouldBe 2
                    stalePage1.items.map { it.ratingKey } shouldContainExactly listOf("rk-2")

                    val stalePage2 =
                        MiruJson.decodeFromString<StaleMediaListResponse>(
                            client.get("/api/v1/libraries/1/stale?unwatchedDays=180&sort=size_desc&limit=1&offset=1") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    stalePage2.totalStaleCount shouldBe 2
                    stalePage2.items.map { it.ratingKey } shouldContainExactly listOf("rk-1")

                    val stalePastEnd =
                        MiruJson.decodeFromString<StaleMediaListResponse>(
                            client.get("/api/v1/libraries/1/stale?unwatchedDays=180&sort=size_desc&limit=1&offset=5") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    stalePastEnd.totalStaleCount shouldBe 2
                    stalePastEnd.neverPlayedCount shouldBe 2
                    stalePastEnd.totalReclaimableBytes shouldBe 26_000_000_000L
                    stalePastEnd.items.shouldBeEmpty()

                    // 404 on unknown section for ADMIN
                    val missingSection =
                        client.get("/api/v1/libraries/999") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    missingSection.status shouldBe HttpStatusCode.NotFound
                    missingSection.contentType()?.withoutParameters() shouldBe ContentType.Application.ProblemJson

                    val missingStats =
                        client.get("/api/v1/libraries/999/stats") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    missingStats.status shouldBe HttpStatusCode.NotFound
                    missingStats.contentType()?.withoutParameters() shouldBe ContentType.Application.ProblemJson

                    val missingRecent =
                        client.get("/api/v1/libraries/999/recent") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    missingRecent.status shouldBe HttpStatusCode.NotFound

                    // 400 on invalid query parameters
                    client
                        .get("/api/v1/libraries/1/stats?limit=0") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.BadRequest
                    client
                        .get("/api/v1/libraries/1/stats?limit=abc") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.BadRequest
                    client
                        .get("/api/v1/libraries/1/stats?from=200&to=100") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.BadRequest
                    client
                        .get("/api/v1/libraries/1/stats?from=-1&to=100") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.BadRequest
                    client
                        .get("/api/v1/libraries/1/recent?limit=101") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.BadRequest
                    client
                        .get("/api/v1/libraries/1/stale?unwatchedDays=-1") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.BadRequest
                    client
                        .get("/api/v1/libraries/1/stale?sort=invalid") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.BadRequest
                    client
                        .get("/api/v1/libraries/1/stale?limit=0") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.BadRequest
                    client
                        .get("/api/v1/libraries/999/stale") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.NotFound
                }
            }
        }

        test("supports serverId filtering, 409 on ambiguous sectionKey, and malformed snapshot JSON fallback") {
            createLibraryRouteHarness().use { harness ->
                seedSampleLibraryData(harness)
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-password-123").shouldBeRight()

                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-2",
                            name = "Backup Plex",
                            serverType = "plex",
                            machineId = "mach-2",
                            baseUrl = "http://backup-plex.lan:32400",
                            createdAtMs = 2_000L,
                            updatedAtMs = 2_000L,
                        ),
                    ).shouldBeRight()
                harness.libraryRepo
                    .upsertSection(
                        LibrarySectionRecord(
                            serverId = "srv-2",
                            sectionKey = "1",
                            title = "Movies Backup",
                            sectionType = "movie",
                            itemCount = 10,
                            childCount = 0,
                            leafCount = 10,
                            updatedAtMs = 60_000L,
                        ),
                    ).shouldBeRight()
                harness.libraryRepo
                    .insertSnapshot(
                        LibrarySnapshotRecord(
                            id = "snap-bad-json",
                            serverId = "srv-2",
                            sectionKey = "1",
                            capturedAtMs = 60_000L,
                            itemCount = 10,
                            childCount = 0,
                            leafCount = 10,
                            totalSizeBytes = 0L,
                            totalDurationMs = 0L,
                            aggregatesJson = "{malformed-json",
                        ),
                    ).shouldBeRight()

                testApplication {
                    setupLibraryApp(harness)

                    val filteredResp =
                        client.get("/api/v1/libraries?serverId=srv-2") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    filteredResp.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<LibraryListResponse>(filteredResp.bodyAsText()).libraries.single().title shouldBe
                        "Movies Backup"

                    client
                        .get("/api/v1/libraries/1/stats") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.Conflict

                    val disambiguatedStats =
                        client.get("/api/v1/libraries/1/stats?serverId=srv-2") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    disambiguatedStats.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<LibraryStatsResponse>(disambiguatedStats.bodyAsText()).byResolution shouldBe emptyMap()

                    client
                        .get("/api/v1/libraries/999/recent?serverId=srv-2") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.NotFound
                }
            }
        }

        test("enforces per-user Plex shared-library RBAC across list, detail, stats, recent, multi-server, and revocation") {
            createLibraryRouteHarness().use { harness ->
                seedSampleLibraryData(harness)
                harness.authService.setupInitialAdmin("admin", "Admin-password-123").shouldBeRight()

                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-2",
                            name = "Backup Plex",
                            serverType = "plex",
                            machineId = "mach-2",
                            baseUrl = "http://backup-plex.lan:32400",
                            createdAtMs = 2_000L,
                            updatedAtMs = 2_000L,
                        ),
                    ).shouldBeRight()
                harness.libraryRepo
                    .upsertSection(
                        LibrarySectionRecord(
                            serverId = "srv-2",
                            sectionKey = "1",
                            title = "Movies Backup",
                            sectionType = "movie",
                            itemCount = 10,
                            childCount = 0,
                            leafCount = 10,
                            updatedAtMs = 60_000L,
                        ),
                    ).shouldBeRight()

                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "mu-owner",
                            serverId = "srv-1",
                            externalUserId = "1",
                            username = "owner",
                            isAdmin = true,
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "mu-bob",
                            serverId = "srv-1",
                            externalUserId = "2002",
                            username = "bob",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "mu-carol",
                            serverId = "srv-1",
                            externalUserId = "3003",
                            username = "carol",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "mu-dave",
                            serverId = "srv-2",
                            externalUserId = "4004",
                            username = "dave",
                            createdAtMs = 1_000L,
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
                                    externalUserId = "2002",
                                    allLibraries = false,
                                    sectionKeys = setOf("1"),
                                    updatedAtMs = 5_000L,
                                ),
                                UserLibraryAccessRecord(
                                    serverId = "srv-1",
                                    externalUserId = "3003",
                                    allLibraries = true,
                                    sectionKeys = emptySet(),
                                    updatedAtMs = 5_000L,
                                ),
                            ),
                    ).shouldBeRight()
                harness.libraryRepo
                    .replaceUserLibraryAccess(
                        serverId = "srv-2",
                        records =
                            listOf(
                                UserLibraryAccessRecord(
                                    serverId = "srv-2",
                                    externalUserId = "4004",
                                    allLibraries = false,
                                    sectionKeys = setOf("1"),
                                    updatedAtMs = 5_000L,
                                ),
                            ),
                    ).shouldBeRight()

                harness.authService
                    .createAccount("bob", "Bob-password-123", role = MiruRole.USER, linkedMediaUserIds = setOf("mu-bob"))
                    .shouldBeRight()
                val bobLogin = harness.authService.login("bob", "Bob-password-123").shouldBeRight()

                harness.authService
                    .createAccount("carol", "Carol-password-123", role = MiruRole.USER, linkedMediaUserIds = setOf("mu-carol"))
                    .shouldBeRight()
                val carolLogin = harness.authService.login("carol", "Carol-password-123").shouldBeRight()

                harness.authService
                    .createAccount("owner", "Owner-password-123", role = MiruRole.USER, linkedMediaUserIds = setOf("mu-owner"))
                    .shouldBeRight()
                val ownerLogin = harness.authService.login("owner", "Owner-password-123").shouldBeRight()

                harness.authService
                    .createAccount("dave", "Dave-password-123", role = MiruRole.USER, linkedMediaUserIds = setOf("mu-dave"))
                    .shouldBeRight()
                val daveLogin = harness.authService.login("dave", "Dave-password-123").shouldBeRight()

                testApplication {
                    setupLibraryApp(harness)

                    // Bob sees only section "1" (Movies), gets 403 for section "2" and unknown sections
                    val bobLibs = MiruJson.decodeFromString<LibraryListResponse>(
                        client.get("/api/v1/libraries") { cookie(SESSION_COOKIE_NAME, bobLogin.signedToken) }.bodyAsText(),
                    )
                    bobLibs.libraries.map { it.title } shouldContainExactly listOf("Movies")

                    client.get("/api/v1/libraries/1") { cookie(SESSION_COOKIE_NAME, bobLogin.signedToken) }.status shouldBe
                        HttpStatusCode.OK
                    client.get("/api/v1/libraries/1/stats") { cookie(SESSION_COOKIE_NAME, bobLogin.signedToken) }.status shouldBe
                        HttpStatusCode.OK
                    client.get("/api/v1/libraries/1/recent") { cookie(SESSION_COOKIE_NAME, bobLogin.signedToken) }.status shouldBe
                        HttpStatusCode.OK
                    // The stale report is ADMIN only, even for a section shared with Bob, and before any input is validated
                    for (path in listOf("1/stale", "1/stale?unwatchedDays=abc", "1/stale?limit=abc", "999/stale")) {
                        client
                            .get("/api/v1/libraries/$path") { cookie(SESSION_COOKIE_NAME, bobLogin.signedToken) }
                            .status shouldBe HttpStatusCode.Forbidden
                    }
                    client.get("/api/v1/libraries/2") { cookie(SESSION_COOKIE_NAME, bobLogin.signedToken) }.status shouldBe
                        HttpStatusCode.Forbidden
                    client.get("/api/v1/libraries/2/stats") { cookie(SESSION_COOKIE_NAME, bobLogin.signedToken) }.status shouldBe
                        HttpStatusCode.Forbidden
                    client.get("/api/v1/libraries/2/recent") { cookie(SESSION_COOKIE_NAME, bobLogin.signedToken) }.status shouldBe
                        HttpStatusCode.Forbidden
                    client.get("/api/v1/libraries/999/stats") { cookie(SESSION_COOKIE_NAME, bobLogin.signedToken) }.status shouldBe
                        HttpStatusCode.Forbidden

                    // Carol (allLibraries = true) sees both Movies and TV Shows on srv-1
                    val carolLibs = MiruJson.decodeFromString<LibraryListResponse>(
                        client.get("/api/v1/libraries") { cookie(SESSION_COOKIE_NAME, carolLogin.signedToken) }.bodyAsText(),
                    )
                    carolLibs.libraries.map { it.title } shouldContainExactly listOf("Movies", "TV Shows")

                    // Owner USER sees all sections on srv-1 even without user_library_access row
                    val ownerLibs = MiruJson.decodeFromString<LibraryListResponse>(
                        client.get("/api/v1/libraries") { cookie(SESSION_COOKIE_NAME, ownerLogin.signedToken) }.bodyAsText(),
                    )
                    ownerLibs.libraries.map { it.title } shouldContainExactly listOf("Movies", "TV Shows")

                    // Dave only has access to srv-2 section "1", so GET /api/v1/libraries/1/stats resolves srv-2 without 409 leak
                    val daveStats =
                        client.get("/api/v1/libraries/1/stats") {
                            cookie(SESSION_COOKIE_NAME, daveLogin.signedToken)
                        }
                    daveStats.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<LibraryStatsResponse>(daveStats.bodyAsText()).section.serverId shouldBe "srv-2"
                    client
                        .get("/api/v1/libraries/1/stats?serverId=srv-1") {
                            cookie(SESSION_COOKIE_NAME, daveLogin.signedToken)
                        }.status shouldBe HttpStatusCode.Forbidden

                    // Revoking Bob's access hides all sections and returns 403 on detail
                    harness.libraryRepo.replaceUserLibraryAccess("srv-1", emptyList()).shouldBeRight()
                    MiruJson.decodeFromString<LibraryListResponse>(
                        client.get("/api/v1/libraries") { cookie(SESSION_COOKIE_NAME, bobLogin.signedToken) }.bodyAsText(),
                    ).libraries.shouldBeEmpty()
                    client.get("/api/v1/libraries/1/stats") { cookie(SESSION_COOKIE_NAME, bobLogin.signedToken) }.status shouldBe
                        HttpStatusCode.Forbidden
                }
            }
        }

        test("accepts library stats, recent and stale limits at their bounds, and rejects one past them with a 400") {
            createLibraryRouteHarness().use { harness ->
                seedSampleLibraryData(harness)
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-password-123").shouldBeRight()

                testApplication {
                    setupLibraryApp(harness)

                    suspend fun get(path: String) =
                        client.get("/api/v1/libraries/1/$path") { cookie(SESSION_COOKIE_NAME, adminLogin.signedToken) }

                    val accepted =
                        listOf(
                            "stats?limit=1",
                            "stats?limit=${LibraryQueryService.MAX_STATS_LIMIT}",
                            "stats?from=0&to=0",
                            "stats?from=0&to=${Long.MAX_VALUE}",
                            "recent?limit=1",
                            "recent?limit=${LibraryQueryService.MAX_RECENT_LIMIT}",
                            "stale?limit=1",
                            "stale?limit=${LibraryQueryService.MAX_STALE_LIMIT}",
                            "stale?unwatchedDays=0",
                            "stale?unwatchedDays=${LibraryQueryService.MAX_STALE_UNWATCHED_DAYS}",
                        )
                    for (path in accepted) {
                        get(path).shouldHaveStatus(HttpStatusCode.OK)
                    }

                    val rejected =
                        listOf(
                            "stats?limit=0" to "limit",
                            "stats?limit=${LibraryQueryService.MAX_STATS_LIMIT + 1}" to "limit",
                            "stats?limit=2147483648" to "limit",
                            "stats?from=-1" to "from",
                            "stats?to=-1" to "to",
                            "stats?from=1&to=0" to "from",
                            "stats?from=9223372036854775808" to "from",
                            "stats?to=1e3" to "to",
                            "recent?limit=0" to "limit",
                            "recent?limit=${LibraryQueryService.MAX_RECENT_LIMIT + 1}" to "limit",
                            "recent?limit=-1" to "limit",
                            "stale?limit=0" to "limit",
                            "stale?limit=${LibraryQueryService.MAX_STALE_LIMIT + 1}" to "limit",
                            "stale?offset=-1" to "offset",
                            "stale?offset=abc" to "offset",
                            "stale?unwatchedDays=-1" to "unwatchedDays",
                            "stale?unwatchedDays=${LibraryQueryService.MAX_STALE_UNWATCHED_DAYS + 1}" to "unwatchedDays",
                            "stale?unwatchedDays=2147483648" to "unwatchedDays",
                        )
                    for ((path, field) in rejected) {
                        get(path).shouldBeProblem(field = field)
                    }
                }
            }
        }

        test("POST /api/v1/libraries/sync requires ADMIN role, validates params, and maps errors") {
            createLibraryRouteHarness().use { harness ->
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-password-123").shouldBeRight()
                harness.authService.createAccount("viewer", "Viewer-password-123", role = MiruRole.USER).shouldBeRight()
                val userLogin = harness.authService.login("viewer", "Viewer-password-123").shouldBeRight()

                val recordedCalls = mutableListOf<Pair<Boolean, String?>>()
                var nextResult: Either<MiruError, LibrarySyncSummary>? = null
                val fakeTrigger =
                    LibrarySyncTrigger { deep, sectionKey ->
                        recordedCalls += deep to sectionKey
                        nextResult
                            ?: LibrarySyncSummary(
                                mode = if (deep) LibrarySyncMode.DEEP else LibrarySyncMode.FAST,
                                syncedSections = 2,
                                failedSections = 0,
                                totalItemsSynced = if (deep) 120 else 0,
                                snapshotsCreated = if (deep) 2 else 0,
                                prunedItems = 1,
                                syncedAtMs = 99_000L,
                            ).right()
                    }

                testApplication {
                    setupLibraryApp(harness, syncTrigger = fakeTrigger)

                    // 401 unauthenticated
                    client.post("/api/v1/libraries/sync").status shouldBe HttpStatusCode.Unauthorized

                    // 403 USER
                    val forbiddenResp =
                        client.post("/api/v1/libraries/sync") {
                            cookie(SESSION_COOKIE_NAME, userLogin.signedToken)
                        }
                    forbiddenResp.status shouldBe HttpStatusCode.Forbidden
                    forbiddenResp.contentType()?.withoutParameters() shouldBe ContentType.Application.ProblemJson

                    // 200 ADMIN default deep=true
                    val deepResp =
                        client.post("/api/v1/libraries/sync") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    deepResp.status shouldBe HttpStatusCode.OK
                    val deepBody = MiruJson.decodeFromString<LibrarySyncResponse>(deepResp.bodyAsText())
                    deepBody.mode shouldBe LibrarySyncMode.DEEP
                    deepBody.totalItemsSynced shouldBe 120
                    recordedCalls.last() shouldBe (true to null)

                    // 200 ADMIN fast + sectionKey
                    val fastResp =
                        client.post("/api/v1/libraries/sync?deep=false&sectionKey=2") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    fastResp.status shouldBe HttpStatusCode.OK
                    val fastBody = MiruJson.decodeFromString<LibrarySyncResponse>(fastResp.bodyAsText())
                    fastBody.mode shouldBe LibrarySyncMode.FAST
                    recordedCalls.last() shouldBe (false to "2")

                    // 400 invalid params
                    client
                        .post("/api/v1/libraries/sync?deep=maybe") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.BadRequest
                    client
                        .post("/api/v1/libraries/sync?sectionKey=../bad") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.BadRequest

                    // 502 upstream unavailable
                    nextResult = MiruError.UpstreamUnavailable("plex", "timeout").left()
                    client
                        .post("/api/v1/libraries/sync") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.BadGateway
                }
            }
        }

        test("GET /api/v1/libraries/recent and /hygiene support multi-server, RBAC scoping, and bounds validation") {
            createLibraryRouteHarness().use { harness ->
                seedSampleLibraryData(harness)
                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-password-123").shouldBeRight()

                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-2",
                            name = "KerrLab Jellyfin",
                            serverType = "jellyfin",
                            machineId = "mach-2",
                            baseUrl = "http://jellyfin.internal:8096",
                            createdAtMs = 2_000L,
                            updatedAtMs = 2_000L,
                        ),
                    ).shouldBeRight()
                harness.libraryRepo
                    .upsertSection(
                        LibrarySectionRecord(
                            serverId = "srv-2",
                            sectionKey = "jf-1",
                            title = "Anime",
                            sectionType = "show",
                            itemCount = 12,
                            childCount = 24,
                            leafCount = 240,
                            totalSizeBytes = 400_000_000_000L,
                            totalDurationMs = 500_000_000L,
                            updatedAtMs = 60_000L,
                        ),
                    ).shouldBeRight()
                harness.libraryRepo
                    .upsertMediaItems(
                        listOf(
                            MediaItemCacheRecord(
                                serverId = "srv-1",
                                ratingKey = "rk-show-1",
                                sectionKey = "2",
                                mediaType = "episode",
                                title = "Pilot",
                                parentTitle = "Season 1",
                                grandparentTitle = "Andor",
                                year = 2022,
                                thumbPath = "/library/metadata/rk-show-1/thumb/1",
                                durationMs = 2_700_000L,
                                tech = MediaItemTechRecord(fileSizeBytes = 4_000_000_000L, videoResolution = "1080p"),
                                addedAtMs = 55_000L,
                                updatedAtMs = 60_000L,
                            ),
                            MediaItemCacheRecord(
                                serverId = "srv-2",
                                ratingKey = "jf-ep-1",
                                sectionKey = "jf-1",
                                mediaType = "episode",
                                title = "Departure",
                                parentTitle = "Season 1",
                                grandparentTitle = "Frieren",
                                year = 2023,
                                thumbPath = "/Items/jf-ep-1/Images/Primary",
                                durationMs = 1_440_000L,
                                tech = MediaItemTechRecord(fileSizeBytes = 30_000_000_000L, videoResolution = "4k"),
                                addedAtMs = 65_000L,
                                updatedAtMs = 65_000L,
                            ),
                        ),
                    ).shouldBeRight()

                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "mu-bob",
                            serverId = "srv-1",
                            externalUserId = "2002",
                            username = "bob",
                            createdAtMs = 1_000L,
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
                                    externalUserId = "2002",
                                    allLibraries = false,
                                    sectionKeys = setOf("1"),
                                    updatedAtMs = 5_000L,
                                ),
                            ),
                    ).shouldBeRight()
                harness.authService
                    .createAccount("bob", "Bob-password-123", role = MiruRole.USER, linkedMediaUserIds = setOf("mu-bob"))
                    .shouldBeRight()
                val bobLogin = harness.authService.login("bob", "Bob-password-123").shouldBeRight()

                testApplication {
                    setupLibraryApp(harness)

                    // ADMIN gets cross-library recent additions across both servers with sectionTitle and proxied thumbs
                    val recentResp =
                        client.get("/api/v1/libraries/recent?limit=3") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    recentResp.status shouldBe HttpStatusCode.OK
                    val recentText = recentResp.bodyAsText()
                    recentText shouldNotContain SECRET_PLEX_TOKEN
                    recentText shouldNotContain SECRET_PLEX_URL
                    recentText shouldNotContain "/library/metadata/rk-show-1/thumb"
                    val recent = MiruJson.decodeFromString<CrossLibraryRecentListResponse>(recentText)
                    recent.items.map { Triple(it.serverId, it.ratingKey, it.sectionTitle) } shouldContainExactly
                        listOf(
                            Triple("srv-2", "jf-ep-1", "Anime"),
                            Triple("srv-1", "rk-show-1", "TV Shows"),
                            Triple("srv-1", "rk-2", "Movies"),
                        )
                    recent.items.first().serverName shouldBe "KerrLab Jellyfin"
                    recent.items.first().serverType shouldBe "jellyfin"
                    recent.items.first().thumbUrl shouldBe "/api/v1/media/jf-ep-1/thumb?serverId=srv-2"

                    // Server filter scopes cross-library recent additions
                    val recentSrv1 =
                        MiruJson.decodeFromString<CrossLibraryRecentListResponse>(
                            client.get("/api/v1/libraries/recent?serverId=srv-1&limit=10") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    recentSrv1.items.map { it.ratingKey } shouldContainExactly listOf("rk-show-1", "rk-2", "rk-1")

                    // Scoped USER only sees recent additions from shared section "1" on srv-1
                    val bobRecent =
                        MiruJson.decodeFromString<CrossLibraryRecentListResponse>(
                            client.get("/api/v1/libraries/recent?limit=10") {
                                cookie(SESSION_COOKIE_NAME, bobLogin.signedToken)
                            }.bodyAsText(),
                        )
                    bobRecent.items.map { it.ratingKey } shouldContainExactly listOf("rk-2", "rk-1")

                    // Non-admin receives 403 on /hygiene even with invalid query params
                    for (path in listOf("/api/v1/libraries/hygiene", "/api/v1/libraries/hygiene?unwatchedDays=abc")) {
                        client
                            .get(path) { cookie(SESSION_COOKIE_NAME, bobLogin.signedToken) }
                            .status shouldBe HttpStatusCode.Forbidden
                    }

                    // ADMIN hygiene summary aggregates reclaimable bytes across servers sorted largest first
                    val hygieneResp =
                        client.get("/api/v1/libraries/hygiene") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }
                    hygieneResp.status shouldBe HttpStatusCode.OK
                    val hygiene = MiruJson.decodeFromString<LibraryHygieneSummaryResponse>(hygieneResp.bodyAsText())
                    hygiene.unwatchedDays shouldBe LibraryQueryService.DEFAULT_STALE_UNWATCHED_DAYS
                    hygiene.totalStaleCount shouldBe 4
                    hygiene.neverPlayedCount shouldBe 4
                    hygiene.totalReclaimableBytes shouldBe 60_000_000_000L
                    hygiene.sections.map {
                        Triple(it.sectionKey, it.title, it.reclaimableBytes)
                    } shouldContainExactly
                        listOf(
                            Triple("jf-1", "Anime", 30_000_000_000L),
                            Triple("1", "Movies", 26_000_000_000L),
                            Triple("2", "TV Shows", 4_000_000_000L),
                        )
                    hygiene.sections.first().serverName shouldBe "KerrLab Jellyfin"
                    hygiene.sections.first().serverType shouldBe "jellyfin"

                    // Server filter scopes hygiene summary
                    val hygieneSrv1 =
                        MiruJson.decodeFromString<LibraryHygieneSummaryResponse>(
                            client.get("/api/v1/libraries/hygiene?serverId=srv-1&unwatchedDays=0") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    hygieneSrv1.unwatchedDays shouldBe 0
                    hygieneSrv1.totalStaleCount shouldBe 3
                    hygieneSrv1.totalReclaimableBytes shouldBe 30_000_000_000L
                    hygieneSrv1.sections.map { it.sectionKey } shouldContainExactly listOf("1", "2")

                    // Unknown serverId returns empty hygiene summary
                    val hygieneEmpty =
                        MiruJson.decodeFromString<LibraryHygieneSummaryResponse>(
                            client.get("/api/v1/libraries/hygiene?serverId=srv-missing") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    hygieneEmpty.totalStaleCount shouldBe 0
                    hygieneEmpty.totalReclaimableBytes shouldBe 0L
                    hygieneEmpty.neverPlayedCount shouldBe 0
                    hygieneEmpty.sections.shouldBeEmpty()

                    // Bounds and validation
                    client
                        .get("/api/v1/libraries/recent?limit=1") { cookie(SESSION_COOKIE_NAME, adminLogin.signedToken) }
                        .status shouldBe HttpStatusCode.OK
                    client
                        .get("/api/v1/libraries/recent?limit=${LibraryQueryService.MAX_RECENT_LIMIT}") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.OK
                    client
                        .get("/api/v1/libraries/hygiene?unwatchedDays=${LibraryQueryService.MAX_STALE_UNWATCHED_DAYS}") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.OK

                    for (badPath in listOf(
                        "/api/v1/libraries/recent?limit=0",
                        "/api/v1/libraries/recent?limit=${LibraryQueryService.MAX_RECENT_LIMIT + 1}",
                        "/api/v1/libraries/recent?limit=abc",
                    )) {
                        client
                            .get(badPath) { cookie(SESSION_COOKIE_NAME, adminLogin.signedToken) }
                            .shouldBeProblem(field = "limit")
                    }
                    for (badPath in listOf(
                        "/api/v1/libraries/hygiene?unwatchedDays=-1",
                        "/api/v1/libraries/hygiene?unwatchedDays=${LibraryQueryService.MAX_STALE_UNWATCHED_DAYS + 1}",
                        "/api/v1/libraries/hygiene?unwatchedDays=abc",
                    )) {
                        client
                            .get(badPath) { cookie(SESSION_COOKIE_NAME, adminLogin.signedToken) }
                            .shouldBeProblem(field = "unwatchedDays")
                    }
                }
            }
        }

        test("storage-roi endpoints enforce RBAC, compute video quality tiers, and cache/invalidate") {
            createLibraryRouteHarness().use { harness ->
                val dayMs = 86_400_000L
                val nowMs = 1_750_000_000_000L
                val statsCache = StatsResultCache()
                val cacheEvents = mutableListOf<Pair<StatsCacheEndpoint<*>, Boolean>>()
                statsCache.listener =
                    app.hononeko.miru.analytics.cache.StatsCacheListener { endpoint, hit ->
                        cacheEvents += endpoint to hit
                    }
                val cachingLibraryRepo = harness.libraryRepo.invalidatingStats(statsCache)
                val cachingHistoryRepo = ExposedPlaybackHistoryRepository(harness.dbHandle).invalidatingStats(statsCache)
                val roiQueryService =
                    LibraryQueryService(
                        libraryRepository = cachingLibraryRepo,
                        clock = { nowMs },
                        mediaServerRepository = harness.serverRepo,
                        statsCache = statsCache,
                        featurePolicy = MediaFeaturePolicy.ALL_ENABLED,
                    )

                harness.serverRepo.upsert(
                    MediaServerRecord(
                        id = "srv-1",
                        name = "Home Plex",
                        serverType = "plex",
                        baseUrl = SECRET_PLEX_URL,
                        machineId = "mach-1",
                        createdAtMs = 100L,
                        updatedAtMs = 100L,
                    ),
                ).shouldBeRight()
                harness.serverRepo.upsert(
                    MediaServerRecord(
                        id = "srv-2",
                        name = "Studio Jellyfin",
                        baseUrl = "http://jellyfin.lan:8096",
                        machineId = "mach-2",
                        serverType = "JELLYFIN",
                        createdAtMs = 100L,
                        updatedAtMs = 100L,
                    ),
                ).shouldBeRight()

                val plexUser =
                    harness.userRepo.upsert(
                        UserRecord(
                            id = "u-1",
                            serverId = "srv-1",
                            externalUserId = "ext-1",
                            username = "alice",
                            createdAtMs = 100L,
                            updatedAtMs = 100L,
                        ),
                    ).shouldBeRight()
                val adminLogin =
                    harness.authService.setupInitialAdmin("admin", "AdminPass123!").shouldBeRight()
                harness.authService
                    .createAccount("viewer", "ViewerPass123!", role = MiruRole.USER, linkedMediaUserIds = setOf(plexUser.id))
                    .shouldBeRight()
                val viewerLogin =
                    harness.authService.login("viewer", "ViewerPass123!").shouldBeRight()

                // Seed video, music, empty (0-byte), and duplicate-key sections across servers
                val gib = 1_073_741_824L
                val tib = 1_099_511_627_776L
                cachingLibraryRepo.upsertSection(
                    LibrarySectionRecord(
                        serverId = "srv-1",
                        sectionKey = "1",
                        title = "Movies",
                        sectionType = "movie",
                        itemCount = 3,
                        leafCount = 3,
                        totalSizeBytes = tib + 512L * gib,
                        updatedAtMs = nowMs,
                    ),
                ).shouldBeRight()
                cachingLibraryRepo.upsertSection(
                    LibrarySectionRecord(
                        serverId = "srv-1",
                        sectionKey = "2",
                        title = "Music",
                        sectionType = "artist",
                        itemCount = 1,
                        leafCount = 1,
                        totalSizeBytes = 10L * gib,
                        updatedAtMs = nowMs,
                    ),
                ).shouldBeRight()
                cachingLibraryRepo.upsertSection(
                    LibrarySectionRecord(
                        serverId = "srv-1",
                        sectionKey = "3",
                        title = "Empty Section",
                        sectionType = "show",
                        itemCount = 0,
                        leafCount = 0,
                        totalSizeBytes = 0L,
                        updatedAtMs = nowMs,
                    ),
                ).shouldBeRight()
                cachingLibraryRepo.upsertSection(
                    LibrarySectionRecord(
                        serverId = "srv-2",
                        sectionKey = "1",
                        title = "Jellyfin Movies",
                        sectionType = "movie",
                        itemCount = 1,
                        leafCount = 1,
                        totalSizeBytes = 50L * gib,
                        updatedAtMs = nowMs,
                    ),
                ).shouldBeRight()

                cachingLibraryRepo.upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "rk-4k",
                            sectionKey = "1",
                            mediaType = "movie",
                            title = "4K Active",
                            tech = MediaItemTechRecord(fileSizeBytes = tib, videoResolution = "2160p"),
                            addedAtMs = nowMs - 200L * dayMs,
                            updatedAtMs = nowMs,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "rk-1080",
                            sectionKey = "1",
                            mediaType = "movie",
                            title = "1080p Old Play",
                            tech = MediaItemTechRecord(fileSizeBytes = 512L * gib, videoResolution = "1080"),
                            addedAtMs = nowMs - 200L * dayMs,
                            updatedAtMs = nowMs,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "rk-sd",
                            sectionKey = "1",
                            mediaType = "movie",
                            title = "SD Unwatched",
                            tech = MediaItemTechRecord(fileSizeBytes = 0L, videoResolution = "480"),
                            addedAtMs = nowMs - 200L * dayMs,
                            updatedAtMs = nowMs,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-1",
                            ratingKey = "rk-track",
                            sectionKey = "2",
                            mediaType = "track",
                            title = "FLAC Track",
                            tech = MediaItemTechRecord(fileSizeBytes = 10L * gib, videoResolution = null, audioCodec = "flac"),
                            addedAtMs = nowMs - 50L * dayMs,
                            updatedAtMs = nowMs,
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-2",
                            ratingKey = "rk-jf-720",
                            sectionKey = "1",
                            mediaType = "movie",
                            title = "JF 720p Unwatched",
                            tech = MediaItemTechRecord(fileSizeBytes = 50L * gib, videoResolution = "720p"),
                            addedAtMs = nowMs - 50L * dayMs,
                            updatedAtMs = nowMs,
                        ),
                    ),
                ).shouldBeRight()

                // 10h play on 1 TiB 4K movie within 30d -> 10.0 hrs/TiB (transcoded & downscaled 4K -> 1080p)
                cachingHistoryRepo.insert(
                    PlaybackHistoryRecord(
                        id = "ph-1",
                        serverId = "srv-1",
                        userId = plexUser.id,
                        media =
                            MediaMetadataRecord(
                                ratingKey = "rk-4k",
                                mediaType = "movie",
                                title = "4K Active",
                                durationMs = 36_000_000L,
                            ),
                        viewOffsetMs = 36_000_000L,
                        watchedDurationSec = 36_000,
                        completionPercent = 100.0,
                        isWatched = true,
                        streamTech =
                            StreamTechRecord(
                                streamDecision = "transcode",
                                videoDecision = "transcode",
                                videoResolution = "4k",
                                transcodeVideoResolution = "1080",
                            ),
                        player = PlayerRecord(),
                        startedAtMs = nowMs - 10L * dayMs,
                        stoppedAtMs = nowMs - 10L * dayMs + 36_000_000L,
                    ),
                ).shouldBeRight()
                // 5h play on 0.5 TiB 1080p movie 120d ago (outside 90d, inside 365d)
                cachingHistoryRepo.insert(
                    PlaybackHistoryRecord(
                        id = "ph-2",
                        serverId = "srv-1",
                        userId = plexUser.id,
                        media =
                            MediaMetadataRecord(
                                ratingKey = "rk-1080",
                                mediaType = "movie",
                                title = "1080p Old Play",
                                durationMs = 18_000_000L,
                            ),
                        viewOffsetMs = 18_000_000L,
                        watchedDurationSec = 18_000,
                        completionPercent = 100.0,
                        isWatched = true,
                        streamTech = StreamTechRecord(streamDecision = "DIRECT_PLAY"),
                        player = PlayerRecord(),
                        startedAtMs = nowMs - 120L * dayMs,
                        stoppedAtMs = nowMs - 120L * dayMs + 18_000_000L,
                    ),
                ).shouldBeRight()

                testApplication {
                    application {
                        miruModule(
                            config = harness.appConfig,
                            auth = AuthRouteDeps(authService = harness.authService),
                            media = MediaRouteDeps(libraryQueryService = roiQueryService),
                        )
                    }

                    // 401 when unauthenticated
                    client.get("/api/v1/libraries/storage-roi").status shouldBe HttpStatusCode.Unauthorized
                    client.get("/api/v1/libraries/1/storage-roi").status shouldBe HttpStatusCode.Unauthorized

                    // 403 for non-admin viewers (even with invalid range)
                    for (path in listOf(
                        "/api/v1/libraries/storage-roi",
                        "/api/v1/libraries/storage-roi?range=bogus",
                        "/api/v1/libraries/1/storage-roi?serverId=srv-1",
                        "/api/v1/libraries/1/storage-roi?range=bogus",
                    )) {
                        client
                            .get(path) { cookie(SESSION_COOKIE_NAME, viewerLogin.signedToken) }
                            .status shouldBe HttpStatusCode.Forbidden
                    }

                    // 400 validation errors on invalid range
                    client
                        .get("/api/v1/libraries/storage-roi?range=7d") { cookie(SESSION_COOKIE_NAME, adminLogin.signedToken) }
                        .shouldBeProblem(field = "range")
                    client
                        .get("/api/v1/libraries/1/storage-roi?serverId=srv-1&range=invalid") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.shouldBeProblem(field = "range")

                    // 404 for missing section, 409 for ambiguous section key across servers
                    client
                        .get("/api/v1/libraries/999/storage-roi") { cookie(SESSION_COOKIE_NAME, adminLogin.signedToken) }
                        .status shouldBe HttpStatusCode.NotFound
                    client
                        .get("/api/v1/libraries/1/storage-roi") { cookie(SESSION_COOKIE_NAME, adminLogin.signedToken) }
                        .status shouldBe HttpStatusCode.Conflict

                    // Default 90d cross-library Storage ROI (first call = cache miss, second = cache hit)
                    cacheEvents.clear()
                    val roiResp =
                        client.get("/api/v1/libraries/storage-roi") { cookie(SESSION_COOKIE_NAME, adminLogin.signedToken) }
                    roiResp.status shouldBe HttpStatusCode.OK
                    val roi90 = MiruJson.decodeFromString<LibraryStorageRoiResponse>(roiResp.bodyAsText())
                    roi90.range shouldBe "90d"
                    roi90.itemCount shouldBe 5
                    roi90.playCount shouldBe 1L
                    roi90.watchDurationSec shouldBe 36_000L
                    roi90.activeSizeBytes shouldBe tib
                    roi90.archiveSizeBytes shouldBe 512L * gib
                    roi90.neverPlayedSizeBytes shouldBe 60L * gib
                    roi90.sections.map { it.title } shouldContainExactly
                        listOf("Movies", "Jellyfin Movies", "Music", "Empty Section")

                    val emptySec = roi90.sections.first { it.sectionKey == "3" }
                    emptySec.totalSizeBytes shouldBe 0L
                    emptySec.watchHoursPerTiB shouldBe null
                    emptySec.activePercent shouldBe null
                    emptySec.archivePercent shouldBe null
                    emptySec.neverPlayedPercent shouldBe null

                    val jfSec = roi90.sections.first { it.serverId == "srv-2" }
                    jfSec.totalSizeBytes shouldBe 50L * gib
                    jfSec.watchHoursPerTiB shouldBe 0.0
                    jfSec.activePercent shouldBe 0.0
                    jfSec.archiveSizeBytes shouldBe 0L
                    jfSec.neverPlayedSizeBytes shouldBe 50L * gib
                    jfSec.neverPlayedPercent shouldBe 100.0

                    // Quality tiers are video-only (exclude Music's 10 GiB null-resolution track)
                    roi90.qualityTiers.map { it.tier } shouldContainExactly listOf("4K", "1080p", "720p", "SD")
                    val tier4k = roi90.qualityTiers.first { it.tier == "4K" }
                    tier4k.watchHoursPerTiB shouldBe 10.0
                    tier4k.watchSharePercent shouldBe 100.0
                    tier4k.activePercent shouldBe 100.0
                    tier4k.directVideoPlayCount shouldBe 0L
                    tier4k.videoTranscodePlayCount shouldBe 1L
                    tier4k.downscaledPlayCount shouldBe 1L
                    tier4k.videoTranscodePercent shouldBe 100.0
                    tier4k.downscaledPercent shouldBe 100.0
                    val tier1080 = roi90.qualityTiers.first { it.tier == "1080p" }
                    tier1080.archiveSizeBytes shouldBe 512L * gib
                    tier1080.archivePercent shouldBe 100.0
                    tier1080.neverPlayedSizeBytes shouldBe 0L
                    tier1080.videoTranscodePercent shouldBe null
                    tier1080.downscaledPercent shouldBe null
                    val tierSd = roi90.qualityTiers.first { it.tier == "SD" }
                    tierSd.sizeBytes shouldBe 0L
                    tierSd.watchHoursPerTiB shouldBe null
                    tierSd.activePercent shouldBe null

                    // Second identical call hits StatsResultCache
                    client
                        .get("/api/v1/libraries/storage-roi") { cookie(SESSION_COOKIE_NAME, adminLogin.signedToken) }
                        .status shouldBe HttpStatusCode.OK
                    cacheEvents shouldContainExactly
                        listOf(
                            StatsCacheEndpoint.LibraryStorageRoi to false,
                            StatsCacheEndpoint.LibraryStorageRoi to true,
                        )

                    // 365d window picks up the 120d-old 1080p play
                    val roi365 =
                        MiruJson.decodeFromString<LibraryStorageRoiResponse>(
                            client.get("/api/v1/libraries/storage-roi?range=365d&serverId=srv-1") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    roi365.range shouldBe "365d"
                    roi365.playCount shouldBe 2L
                    roi365.watchDurationSec shouldBe 54_000L
                    roi365.qualityTiers.map { it.tier } shouldContainExactly listOf("4K", "1080p", "SD")
                    roi365.qualityTiers.first { it.tier == "1080p" }.watchHoursPerTiB shouldBe 10.0

                    // Per-section endpoint: video section has quality tiers; music section omits quality tiers
                    val movieSectionRoi =
                        MiruJson.decodeFromString<SectionStorageRoiResponse>(
                            client.get("/api/v1/libraries/1/storage-roi?serverId=srv-1&range=all") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    movieSectionRoi.range shouldBe "all"
                    movieSectionRoi.serverName shouldBe "Home Plex"
                    movieSectionRoi.playCount shouldBe 2L
                    movieSectionRoi.qualityTiers.map { it.tier } shouldContainExactly listOf("4K", "1080p", "SD")

                    val musicSectionRoi =
                        MiruJson.decodeFromString<SectionStorageRoiResponse>(
                            client.get("/api/v1/libraries/2/storage-roi?serverId=srv-1&range=30d") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    musicSectionRoi.sectionType shouldBe "artist"
                    musicSectionRoi.totalSizeBytes shouldBe 10L * gib
                    musicSectionRoi.qualityTiers.shouldBeEmpty()

                    // Unknown serverId returns empty aggregate cleanly
                    val missingServerRoi =
                        MiruJson.decodeFromString<LibraryStorageRoiResponse>(
                            client.get("/api/v1/libraries/storage-roi?serverId=srv-missing") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    missingServerRoi.sections.shouldBeEmpty()
                    missingServerRoi.qualityTiers.shouldBeEmpty()
                    missingServerRoi.watchHoursPerTiB shouldBe null
                    missingServerRoi.activePercent shouldBe null

                    // Scoped cache invalidation: both library writes and playback commits invalidate StorageRoi
                    // for the affected server (in production SWR keeps bursts cheap while bounding staleness).
                    cacheEvents.clear()
                    client
                        .get("/api/v1/libraries/1/storage-roi?serverId=srv-1&range=all") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.OK
                    cachingLibraryRepo.deleteItemsNotIn("srv-1", "1", setOf("rk-4k", "rk-1080")).shouldBeRight()
                    client
                        .get("/api/v1/libraries/1/storage-roi?serverId=srv-1&range=all") {
                            cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                        }.status shouldBe HttpStatusCode.OK
                    cachingHistoryRepo.insert(
                        PlaybackHistoryRecord(
                            id = "ph-3",
                            serverId = "srv-1",
                            userId = plexUser.id,
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "rk-4k",
                                    mediaType = "movie",
                                    title = "4K Active",
                                    durationMs = 3_600_000L,
                                ),
                            viewOffsetMs = 3_600_000L,
                            watchedDurationSec = 3_600,
                            completionPercent = 100.0,
                            isWatched = true,
                            streamTech = StreamTechRecord(streamDecision = "DIRECT_PLAY"),
                            player = PlayerRecord(),
                            startedAtMs = nowMs - 1L * dayMs,
                            stoppedAtMs = nowMs - 1L * dayMs + 3_600_000L,
                        ),
                    ).shouldBeRight()
                    val afterSinglePlay =
                        MiruJson.decodeFromString<SectionStorageRoiResponse>(
                            client.get("/api/v1/libraries/1/storage-roi?serverId=srv-1&range=all") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    afterSinglePlay.itemCount shouldBe 2
                    afterSinglePlay.playCount shouldBe 3L
                    val warmHitAfterPlay =
                        MiruJson.decodeFromString<SectionStorageRoiResponse>(
                            client.get("/api/v1/libraries/1/storage-roi?serverId=srv-1&range=all") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    warmHitAfterPlay.playCount shouldBe 3L
                    statsCache.invalidateAll()
                    val afterGlobalInvalidate =
                        MiruJson.decodeFromString<SectionStorageRoiResponse>(
                            client.get("/api/v1/libraries/1/storage-roi?serverId=srv-1&range=all") {
                                cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                            }.bodyAsText(),
                        )
                    afterGlobalInvalidate.itemCount shouldBe 2
                    afterGlobalInvalidate.playCount shouldBe 3L
                    cacheEvents shouldContainExactly
                        listOf(
                            StatsCacheEndpoint.SectionStorageRoi to true,
                            StatsCacheEndpoint.SectionStorageRoi to false,
                            StatsCacheEndpoint.SectionStorageRoi to false,
                            StatsCacheEndpoint.SectionStorageRoi to true,
                            StatsCacheEndpoint.SectionStorageRoi to false,
                        )

                    // Quality tier normalization helper edge cases
                    normalizeStorageRoiTier("uhd") shouldBe "4K"
                    normalizeStorageRoiTier("4320p") shouldBe "4K"
                    normalizeStorageRoiTier("1080i") shouldBe "1080p"
                    normalizeStorageRoiTier("720") shouldBe "720p"
                    normalizeStorageRoiTier("360p") shouldBe "SD"
                    normalizeStorageRoiTier("weird") shouldBe "Unknown"
                    normalizeStorageRoiTier(null) shouldBe "Unknown"
                }
            }
        }

        test("GET /api/v1/libraries?includeStats=true returns RBAC-scoped play stats and accepts server slug") {
            createLibraryRouteHarness().use { harness ->
                seedSampleLibraryData(harness)
                harness.serverRepo.updateSlug("srv-1", "plex-main").shouldBeRight()
                val historyRepo = ExposedPlaybackHistoryRepository(harness.dbHandle)
                harness.userRepo
                    .upsert(
                        UserRecord(
                            id = "u-alice",
                            serverId = "srv-1",
                            externalUserId = "ext-alice",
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
                            externalUserId = "ext-bob",
                            username = "bob",
                            displayName = "Bob",
                            createdAtMs = 1_000L,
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
                                    externalUserId = "ext-alice",
                                    allLibraries = true,
                                    sectionKeys = emptySet(),
                                    updatedAtMs = 1_000L,
                                ),
                            ),
                    ).shouldBeRight()
                historyRepo
                    .insert(
                        PlaybackHistoryRecord(
                            id = "lib-stat-1",
                            serverId = "srv-1",
                            userId = "u-alice",
                            media = MediaMetadataRecord("rk-m1", "movie", "Dune", librarySectionKey = "1", durationMs = 9_000_000L),
                            viewOffsetMs = 9_000_000L,
                            watchedDurationSec = 1_200,
                            completionPercent = 100.0,
                            isWatched = true,
                            streamTech = StreamTechRecord("direct_play"),
                            player = PlayerRecord(),
                            startedAtMs = 10_000L,
                            stoppedAtMs = 11_200_000L,
                        ),
                    ).shouldBeRight()
                historyRepo
                    .insert(
                        PlaybackHistoryRecord(
                            id = "lib-stat-2",
                            serverId = "srv-1",
                            userId = "u-bob",
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "rk-m2",
                                    mediaType = "movie",
                                    title = "Secret Bob Movie",
                                    librarySectionKey = "1",
                                    durationMs = 7_000_000L,
                                ),
                            viewOffsetMs = 7_000_000L,
                            watchedDurationSec = 2_400,
                            completionPercent = 100.0,
                            isWatched = true,
                            streamTech = StreamTechRecord("direct_play"),
                            player = PlayerRecord(),
                            startedAtMs = 20_000L,
                            stoppedAtMs = 22_400_000L,
                        ),
                    ).shouldBeRight()

                val adminLogin = harness.authService.setupInitialAdmin("admin", "Admin-password-123").shouldBeRight()
                val aliceAcc =
                    harness.authService
                        .createAccount(
                            username = "alice_u",
                            password = "Alice-password-123",
                            role = MiruRole.USER,
                            linkedMediaUserIds = setOf("u-alice"),
                        )
                        .shouldBeRight()
                val aliceLogin = harness.authService.login(aliceAcc.account.username, "Alice-password-123").shouldBeRight()

                testApplication {
                    application {
                        miruModule(
                            config = harness.appConfig,
                            auth = AuthRouteDeps(authService = harness.authService),
                            media = MediaRouteDeps(libraryQueryService = harness.queryService),
                        )
                    }

                    // Default (includeStats=false) omits play stats fields
                    val defaultResp =
                        MiruJson.decodeFromString<LibraryListResponse>(
                            client
                                .get("/api/v1/libraries?serverId=plex-main") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    defaultResp.libraries.first { it.sectionKey == "1" }.totalPlays shouldBe null

                    // Admin with includeStats=true sees aggregated totals across all users
                    val adminStats =
                        MiruJson.decodeFromString<LibraryListResponse>(
                            client
                                .get("/api/v1/libraries?serverId=plex-main&includeStats=true") {
                                    cookie(SESSION_COOKIE_NAME, adminLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    val adminMovies = adminStats.libraries.first { it.sectionKey == "1" }
                    adminMovies.totalPlays shouldBe 2L
                    adminMovies.totalWatchDurationSec shouldBe 3_600L
                    adminMovies.lastPlayedAtMs shouldBe 20_000L
                    adminMovies.lastPlayedTitle shouldBe "Secret Bob Movie"

                    // USER with includeStats=true sees ONLY their own scoped play stats (never leaks Bob's play/title)
                    val aliceStats =
                        MiruJson.decodeFromString<LibraryListResponse>(
                            client
                                .get("/api/v1/libraries?serverId=plex-main&includeStats=true") {
                                    cookie(SESSION_COOKIE_NAME, aliceLogin.signedToken)
                                }.also { it.status shouldBe HttpStatusCode.OK }
                                .bodyAsText(),
                        )
                    val aliceMovies = aliceStats.libraries.first { it.sectionKey == "1" }
                    aliceMovies.totalPlays shouldBe 1L
                    aliceMovies.totalWatchDurationSec shouldBe 1_200L
                    aliceMovies.lastPlayedAtMs shouldBe 10_000L
                    aliceMovies.lastPlayedTitle shouldBe "Dune"
                }
            }
        }
    })
