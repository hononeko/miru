package app.hononeko.miru.http

import app.hononeko.miru.MiruJson
import app.hononeko.miru.adapter.runtime.MediaServerRegistry
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.analytics.cache.invalidatingStats
import app.hononeko.miru.auth.service.Argon2Params
import app.hononeko.miru.auth.service.Argon2idPasswordHasher
import app.hononeko.miru.auth.service.AuthService
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.config.AppConfig
import app.hononeko.miru.config.AuthConfig
import app.hononeko.miru.config.AuthMode
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.MetricsConfig
import app.hononeko.miru.config.ServerConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.leadership.LeadershipState
import app.hononeko.miru.miruModule
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaItemTechRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserLibraryAccessRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.CachingLibraryBundleRepository
import app.hononeko.miru.persistence.repository.CachingLibraryExclusionRepository
import app.hononeko.miru.persistence.repository.CachingMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedApiKeyRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedAuthSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryBundleRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryExclusionRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.service.LibraryBundleService
import app.hononeko.miru.service.LibraryExclusionService
import app.hononeko.miru.analytics.service.LibraryQueryService
import app.hononeko.miru.service.MediaServerStatusService
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.ktor.client.request.delete
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.patch
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.runBlocking
import java.nio.file.Files
import java.nio.file.Path
import app.hononeko.miru.runtime.AuthRouteDeps
import app.hononeko.miru.runtime.HttpServerOptions
import app.hononeko.miru.runtime.MediaRouteDeps

private const val BUNDLE_TEST_SECRET = "bundle-routes-test-session-secret-32!!"
private const val BUNDLE_NOW_MS = 1_750_000_000_000L

private class BundleRoutesHarness(
    val dir: Path,
    val handle: DatabaseHandle,
    val authService: AuthService,
    val serverRepo: CachingMediaServerRepository,
    val userRepo: ExposedUserRepository,
    val accountRepo: ExposedAuthAccountRepository,
    val libraryRepo: ExposedLibraryRepository,
    val historyRepo: ExposedPlaybackHistoryRepository,
    val exclusionService: LibraryExclusionService,
    val bundleService: LibraryBundleService,
    val libraryQueryService: LibraryQueryService,
    val statusService: MediaServerStatusService,
    val appConfig: AppConfig,
) : AutoCloseable {
    fun setupInto(
        builder: ApplicationTestBuilder,
        leadershipState: LeadershipState = LeadershipState.ALWAYS_LEADER,
    ) {
        builder.application {
            miruModule(
                config = appConfig,
                serverOptions = HttpServerOptions(leadershipState = leadershipState),
                auth = AuthRouteDeps(authService = authService),
                media =
                    MediaRouteDeps(
                    mediaServerStatusService = statusService,
                    libraryExclusionService = exclusionService,
                    libraryQueryService = libraryQueryService,
                    libraryBundleService = bundleService,
                    ),
            )
        }
    }

    override fun close() {
        handle.close()
        dir.toFile().deleteRecursively()
    }
}

private fun createBundleRoutesHarness(): BundleRoutesHarness {
    val dir = Files.createTempDirectory("miru-bundle-routes-test-")
    val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
    val statsCache = StatsResultCache(maxEntries = 32, ttlMs = 60_000L)
    val serverRepo = CachingMediaServerRepository(ExposedMediaServerRepository(handle))
    val userRepo = ExposedUserRepository(handle)
    val accountRepo = ExposedAuthAccountRepository(handle)
    val libraryRepo = ExposedLibraryRepository(handle)
    val historyRepo = ExposedPlaybackHistoryRepository(handle)
    val exclusionRepo = CachingLibraryExclusionRepository(ExposedLibraryExclusionRepository(handle)).invalidatingStats(statsCache)
    val bundleRepo = CachingLibraryBundleRepository(ExposedLibraryBundleRepository(handle)).invalidatingStats(statsCache)

    val authService =
        AuthService(
            accountRepository = accountRepo,
            sessionRepository = ExposedAuthSessionRepository(handle),
            apiKeyRepository = ExposedApiKeyRepository(handle),
            userRepository = userRepo,
            passwordHasher = Argon2idPasswordHasher(Argon2Params(iterations = 1, memoryKb = 1024, parallelism = 1)),
            authConfig = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = BUNDLE_TEST_SECRET),
        )
    val registry = MediaServerRegistry(runtimes = emptyList(), mediaServerRepository = serverRepo)
    val statusService =
        MediaServerStatusService(
            mediaServerRegistry = registry,
            mediaServerRepository = serverRepo,
            userRepository = userRepo,
            libraryExclusionRepository = exclusionRepo,
        )
    val exclusionService =
        LibraryExclusionService(
            mediaServerRegistry = registry,
            mediaServerRepository = serverRepo,
            libraryRepository = libraryRepo,
            libraryExclusionRepository = exclusionRepo,
            libraryBundleRepository = bundleRepo,
            clock = { BUNDLE_NOW_MS },
        )
    val bundleService =
        LibraryBundleService(
            libraryBundleRepository = bundleRepo,
            libraryRepository = libraryRepo,
            libraryExclusionRepository = exclusionRepo,
            mediaServerRepository = serverRepo,
            clock = { BUNDLE_NOW_MS },
        )
    val libraryQueryService =
        LibraryQueryService(
            libraryRepository = libraryRepo,
            clock = { BUNDLE_NOW_MS },
            mediaServerRepository = serverRepo,
            statsCache = statsCache,
            libraryBundleRepository = bundleRepo,
        )
    val appConfig =
        AppConfig(
            server = ServerConfig(host = "127.0.0.1", port = 8080),
            database = DatabaseConfig.Sqlite(":memory:"),
            session = SessionConfig(),
            auth = AuthConfig(mode = AuthMode.LOCAL, sessionSecret = BUNDLE_TEST_SECRET),
            metrics = MetricsConfig(enabled = false),
        )
    return BundleRoutesHarness(
        dir = dir,
        handle = handle,
        authService = authService,
        serverRepo = serverRepo,
        userRepo = userRepo,
        accountRepo = accountRepo,
        libraryRepo = libraryRepo,
        historyRepo = historyRepo,
        exclusionService = exclusionService,
        bundleService = bundleService,
        libraryQueryService = libraryQueryService,
        statusService = statusService,
        appConfig = appConfig,
    )
}

@Suppress("LongMethod")
private fun seedThreeServerOverlap(harness: BundleRoutesHarness): Pair<String, String> =
    runBlocking {
        val admin = harness.authService.setupInitialAdmin("admin", "AdminPassword123!").shouldBeRight()
        val viewer = harness.authService.createAccount("viewer", "ViewerPassword123!", role = MiruRole.USER).shouldBeRight()
        val adminKey =
            harness.authService
                .createApiKey(admin.principal.accountId, "admin-key", role = MiruRole.ADMIN)
                .shouldBeRight()
                .rawKey
        val viewerKey =
            harness.authService
                .createApiKey(viewer.account.id, "viewer-key", role = MiruRole.USER)
                .shouldBeRight()
                .rawKey

        listOf(
            Triple("srv-plex", "Home Plex", "PLEX"),
            Triple("srv-jf", "Studio Jellyfin", "JELLYFIN"),
            Triple("srv-silo", "Home Silo", "SILO"),
        ).forEach { (id, name, type) ->
            harness.serverRepo
                .upsert(
                    MediaServerRecord(
                        id = id,
                        slug = id,
                        name = name,
                        serverType = type,
                        machineId = "mach-$id",
                        baseUrl = "http://$id.local",
                        encryptedToken = "enc-$id",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
            harness.userRepo
                .upsert(
                    UserRecord(
                        id = "u-$id",
                        serverId = id,
                        externalUserId = "ext-$id",
                        username = "alice",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
            harness.libraryRepo
                .upsertSection(
                    LibrarySectionRecord(
                        serverId = id,
                        sectionKey = "mov",
                        title = "Movies",
                        sectionType = "movie",
                        itemCount = 2,
                        leafCount = 2,
                        totalSizeBytes = 30_000_000_000L,
                        lastSyncedAtMs = BUNDLE_NOW_MS - 1_000L,
                        updatedAtMs = BUNDLE_NOW_MS - 1_000L,
                    ),
                ).shouldBeRight()
        }
        // Standalone TV library on Plex (not bundled)
        harness.libraryRepo
            .upsertSection(
                LibrarySectionRecord(
                    serverId = "srv-plex",
                    sectionKey = "tv",
                    title = "TV Shows",
                    sectionType = "show",
                    itemCount = 1,
                    childCount = 1,
                    leafCount = 1,
                    totalSizeBytes = 5_000_000_000L,
                    lastSyncedAtMs = BUNDLE_NOW_MS - 1_000L,
                    updatedAtMs = BUNDLE_NOW_MS - 1_000L,
                ),
            ).shouldBeRight()

        // Viewer only has access to srv-plex -> must NOT see bundle or leak Jellyfin/Silo data!
        harness.accountRepo
            .replaceLinkedMediaUserIds(viewer.account.id, setOf("u-srv-plex"), BUNDLE_NOW_MS)
            .shouldBeRight()
        harness.libraryRepo
            .replaceUserLibraryAccess(
                "srv-plex",
                listOf(
                    UserLibraryAccessRecord(
                        serverId = "srv-plex",
                        externalUserId = "ext-srv-plex",
                        allLibraries = true,
                        updatedAtMs = BUNDLE_NOW_MS,
                    ),
                ),
            ).shouldBeRight()

        // Shared movies across all 3 servers (Dune 20 GB 4K, Arrival 10 GB 1080p) + TV episode on Plex (5 GB)
        val recentTs = BUNDLE_NOW_MS - 2 * 86_400_000L
        val staleTs = BUNDLE_NOW_MS - 250 * 86_400_000L
        harness.libraryRepo
            .upsertMediaItems(
                listOf(
                    MediaItemCacheRecord(
                        serverId = "srv-plex",
                        ratingKey = "p-dune",
                        sectionKey = "mov",
                        mediaType = "movie",
                        title = "Dune",
                        year = 2021,
                        durationMs = 9_000_000L,
                        tech = MediaItemTechRecord(fileSizeBytes = 20_000_000_000L, videoResolution = "4k"),
                        addedAtMs = recentTs,
                        updatedAtMs = recentTs,
                        providerGuid = "tmdb://438631",
                    ),
                    MediaItemCacheRecord(
                        serverId = "srv-jf",
                        ratingKey = "j-dune",
                        sectionKey = "mov",
                        mediaType = "movie",
                        title = "Dune",
                        year = 2021,
                        durationMs = 9_000_000L,
                        tech = MediaItemTechRecord(fileSizeBytes = 20_000_000_000L, videoResolution = "4k"),
                        addedAtMs = recentTs,
                        updatedAtMs = recentTs,
                        providerGuid = "tmdb://438631",
                    ),
                    MediaItemCacheRecord(
                        serverId = "srv-silo",
                        ratingKey = "s-dune",
                        sectionKey = "mov",
                        mediaType = "movie",
                        title = "Dune",
                        year = 2021,
                        durationMs = 9_000_000L,
                        tech = MediaItemTechRecord(fileSizeBytes = 20_000_000_000L, videoResolution = "4k"),
                        addedAtMs = recentTs,
                        updatedAtMs = recentTs,
                        providerGuid = "tmdb://438631",
                    ),
                    MediaItemCacheRecord(
                        serverId = "srv-plex",
                        ratingKey = "p-arrival",
                        sectionKey = "mov",
                        mediaType = "movie",
                        title = "Arrival",
                        year = 2016,
                        durationMs = 7_000_000L,
                        tech = MediaItemTechRecord(fileSizeBytes = 10_000_000_000L, videoResolution = "1080"),
                        addedAtMs = staleTs,
                        updatedAtMs = staleTs,
                        providerGuid = "tmdb://329865",
                    ),
                    MediaItemCacheRecord(
                        serverId = "srv-jf",
                        ratingKey = "j-arrival",
                        sectionKey = "mov",
                        mediaType = "movie",
                        title = "Arrival",
                        year = 2016,
                        durationMs = 7_000_000L,
                        tech = MediaItemTechRecord(fileSizeBytes = 10_000_000_000L, videoResolution = "1080"),
                        addedAtMs = staleTs,
                        updatedAtMs = staleTs,
                        providerGuid = "tmdb://329865",
                    ),
                    MediaItemCacheRecord(
                        serverId = "srv-silo",
                        ratingKey = "s-arrival",
                        sectionKey = "mov",
                        mediaType = "movie",
                        title = "Arrival",
                        year = 2016,
                        durationMs = 7_000_000L,
                        tech = MediaItemTechRecord(fileSizeBytes = 10_000_000_000L, videoResolution = "1080"),
                        addedAtMs = staleTs,
                        updatedAtMs = staleTs,
                        providerGuid = "tmdb://329865",
                    ),
                    MediaItemCacheRecord(
                        serverId = "srv-plex",
                        ratingKey = "p-ep1",
                        sectionKey = "tv",
                        mediaType = "episode",
                        title = "Pilot",
                        parentTitle = "Season 1",
                        grandparentTitle = "Severance",
                        durationMs = 3_000_000L,
                        tech = MediaItemTechRecord(fileSizeBytes = 5_000_000_000L, videoResolution = "4k"),
                        addedAtMs = recentTs - 1_000L,
                        updatedAtMs = recentTs - 1_000L,
                    ),
                ),
            ).shouldBeRight()

        // Play Dune on Plex (3600s) and Jellyfin (1800s) within 30d window
        harness.historyRepo
            .insert(
                PlaybackHistoryRecord(
                    id = "play-plex-1",
                    serverId = "srv-plex",
                    userId = "u-srv-plex",
                    media = MediaMetadataRecord("p-dune", "movie", "Dune", librarySectionKey = "mov", durationMs = 9_000_000L),
                    viewOffsetMs = 3_600_000L,
                    watchedDurationSec = 3_600,
                    completionPercent = 40.0,
                    isWatched = false,
                    streamTech = StreamTechRecord(streamDecision = "direct_play"),
                    player = PlayerRecord(playerName = "Apple TV"),
                    startedAtMs = BUNDLE_NOW_MS - 10_000_000L,
                    stoppedAtMs = BUNDLE_NOW_MS - 6_400_000L,
                ),
            ).shouldBeRight()
        harness.historyRepo
            .insert(
                PlaybackHistoryRecord(
                    id = "play-jf-1",
                    serverId = "srv-jf",
                    userId = "u-srv-jf",
                    media = MediaMetadataRecord("j-dune", "movie", "Dune", librarySectionKey = "mov", durationMs = 9_000_000L),
                    viewOffsetMs = 1_800_000L,
                    watchedDurationSec = 1_800,
                    completionPercent = 20.0,
                    isWatched = false,
                    streamTech = StreamTechRecord(streamDecision = "direct_play"),
                    player = PlayerRecord(playerName = "Web"),
                    startedAtMs = BUNDLE_NOW_MS - 5_000_000L,
                    stoppedAtMs = BUNDLE_NOW_MS - 3_200_000L,
                ),
            ).shouldBeRight()

        adminKey to viewerKey
    }

class LibraryBundleRoutesTest :
    FunSpec({
        test(
            "end-to-end library bundles CRUD, overlap suggestions, deduplicated overview/ROI/hygiene/recent, " +
                "detail routes, viewer fail-closed fallback, exclusion degradation, and leaderOnly 503",
        ) {
            createBundleRoutesHarness().use { harness ->
                val (adminKey, viewerKey) = seedThreeServerOverlap(harness)

                testApplication {
                    harness.setupInto(this)

                    // 1. Admin RBAC & overlap suggestions across Plex + Jellyfin + Silo
                    client.get("/api/v1/admin/library-bundles").status shouldBe HttpStatusCode.Unauthorized
                    client
                        .get("/api/v1/admin/library-bundles") { header("X-Api-Key", viewerKey) }
                        .status shouldBe HttpStatusCode.Forbidden

                    val suggestions =
                        MiruJson.decodeFromString<AdminLibraryBundleSuggestionsResponse>(
                            client
                                .get("/api/v1/admin/library-bundles/suggestions") { header("X-Api-Key", adminKey) }
                                .bodyAsText(),
                        )
                    suggestions.suggestions shouldHaveSize 1
                    suggestions.suggestions.first().let { s ->
                        s.suggestedName shouldBe "Movies"
                        s.sectionType shouldBe "movie"
                        s.overlapPercent shouldBe 100.0
                        s.members shouldHaveSize 3
                    }

                    // 2. Validation rejects < 2 members and mixed media types
                    client
                        .post("/api/v1/admin/library-bundles") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"name":"Bad","members":[{"serverId":"srv-plex","sectionKey":"mov"}]}""")
                        }.status shouldBe HttpStatusCode.BadRequest
                    client
                        .post("/api/v1/admin/library-bundles") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody(
                                """{"name":"Mixed","members":[""" +
                                    """{"serverId":"srv-plex","sectionKey":"mov"},""" +
                                    """{"serverId":"srv-plex","sectionKey":"tv"}]}""",
                            )
                        }.status shouldBe HttpStatusCode.BadRequest

                    // 3. Create 3-server bundle ("Movies")
                    val createRes =
                        client.post("/api/v1/admin/library-bundles") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody(
                                """{"name":"Movies","members":[""" +
                                    """{"serverId":"srv-plex","sectionKey":"mov"},""" +
                                    """{"serverId":"srv-jf","sectionKey":"mov"},""" +
                                    """{"serverId":"srv-silo","sectionKey":"mov"}]}""",
                            )
                        }
                    createRes.status shouldBe HttpStatusCode.Created
                    val created = MiruJson.decodeFromString<AdminLibraryBundleDto>(createRes.bodyAsText())
                    created.activeMemberCount shouldBe 3
                    created.degraded shouldBe false

                    // 4. Unified vs By-server overview, ROI, Hygiene, and Recently Added
                    val listRes =
                        MiruJson.decodeFromString<LibraryListResponse>(
                            client.get("/api/v1/libraries") { header("X-Api-Key", adminKey) }.bodyAsText(),
                        )
                    listRes.bundles shouldHaveSize 1
                    listRes.bundles.first().totalSizeBytes shouldBe 30_000_000_000L
                    listRes.bundles.first().itemCount shouldBe 2

                    val roiBundled =
                        MiruJson.decodeFromString<LibraryStorageRoiResponse>(
                            client
                                .get("/api/v1/libraries/storage-roi?range=90d&bundled=true") { header("X-Api-Key", adminKey) }
                                .bodyAsText(),
                        )
                    roiBundled.totalSizeBytes shouldBe 35_000_000_000L // 30 GB deduped Movies + 5 GB TV
                    roiBundled.watchDurationSec shouldBe 5_400L
                    roiBundled.bundles shouldHaveSize 1
                    roiBundled.sections shouldHaveSize 1 // only standalone TV

                    val roiRaw =
                        MiruJson.decodeFromString<LibraryStorageRoiResponse>(
                            client
                                .get("/api/v1/libraries/storage-roi?range=90d&bundled=false") { header("X-Api-Key", adminKey) }
                                .bodyAsText(),
                        )
                    roiRaw.totalSizeBytes shouldBe 95_000_000_000L // 30*3 + 5 raw
                    roiRaw.bundles.shouldBeEmpty()
                    roiRaw.sections shouldHaveSize 4

                    val hygieneBundled =
                        MiruJson.decodeFromString<LibraryHygieneSummaryResponse>(
                            client
                                .get("/api/v1/libraries/hygiene?unwatchedDays=180&bundled=true") { header("X-Api-Key", adminKey) }
                                .bodyAsText(),
                        )
                    hygieneBundled.bundles shouldHaveSize 1
                    hygieneBundled.bundles.first().reclaimableBytes shouldBe 10_000_000_000L // Arrival once

                    val recentBundled =
                        MiruJson.decodeFromString<CrossLibraryRecentListResponse>(
                            client
                                .get("/api/v1/libraries/recent?limit=12&bundled=true") { header("X-Api-Key", adminKey) }
                                .bodyAsText(),
                        )
                    // Dune deduplicated to 1 + Pilot + Arrival = 3 items (not 7!)
                    recentBundled.items.map { it.title } shouldContainExactly listOf("Dune", "Pilot", "Arrival")

                    // 5. Bundle detail endpoints (/bundles/{id}, /recent, /storage-roi, /stale)
                    val detail =
                        MiruJson.decodeFromString<LibraryBundleDetailResponse>(
                            client
                                .get("/api/v1/libraries/bundles/${created.id}") { header("X-Api-Key", adminKey) }
                                .bodyAsText(),
                        )
                    detail.memberSections shouldHaveSize 3

                    val bundleRoi =
                        MiruJson.decodeFromString<BundleStorageRoiResponse>(
                            client
                                .get("/api/v1/libraries/bundles/${created.id}/storage-roi?range=90d") {
                                    header("X-Api-Key", adminKey)
                                }.bodyAsText(),
                        )
                    bundleRoi.watchDurationSec shouldBe 5_400L
                    bundleRoi.serverContributions.map { it.serverId to it.watchDurationSec } shouldContainExactly
                        listOf("srv-plex" to 3_600L, "srv-jf" to 1_800L, "srv-silo" to 0L)

                    val bundleStale =
                        MiruJson.decodeFromString<BundleStaleMediaListResponse>(
                            client
                                .get("/api/v1/libraries/bundles/${created.id}/stale?unwatchedDays=180") {
                                    header("X-Api-Key", adminKey)
                                }.bodyAsText(),
                        )
                    bundleStale.totalStaleCount shouldBe 1
                    bundleStale.items.first().title shouldBe "Arrival"
                    bundleStale.items.first().serverIds shouldContainExactlyInAnyOrder listOf("srv-jf", "srv-plex", "srv-silo")

                    // 6. Single-server USER viewer: transparently omits bundle and fails closed 403 on bundle detail/ROI/stale
                    val viewerList =
                        MiruJson.decodeFromString<LibraryListResponse>(
                            client.get("/api/v1/libraries") { header("X-Api-Key", viewerKey) }.bodyAsText(),
                        )
                    viewerList.bundles.shouldBeEmpty()
                    viewerList.libraries.map { it.serverId }.distinct() shouldContainExactly listOf("srv-plex")
                    client
                        .get("/api/v1/libraries/bundles/${created.id}") { header("X-Api-Key", viewerKey) }
                        .status shouldBe HttpStatusCode.Forbidden
                    client
                        .get("/api/v1/libraries/bundles/${created.id}/storage-roi") { header("X-Api-Key", viewerKey) }
                        .status shouldBe HttpStatusCode.Forbidden
                    client
                        .get("/api/v1/libraries/bundles/${created.id}/stale") { header("X-Api-Key", viewerKey) }
                        .status shouldBe HttpStatusCode.Forbidden

                    // 7. Admin server libraries endpoint annotates bundle membership, and excluding 2 of 3 members degrades bundle
                    val srvLibs =
                        MiruJson.decodeFromString<AdminServerLibrariesResponse>(
                            client
                                .get("/api/v1/admin/servers/srv-plex/libraries") { header("X-Api-Key", adminKey) }
                                .bodyAsText(),
                        )
                    srvLibs.libraries.first { it.sectionKey == "mov" }.let { entry ->
                        entry.bundleId shouldBe created.id
                        entry.bundleName shouldBe "Movies"
                        entry.bundleActiveMemberCount shouldBe 3
                    }

                    client
                        .put("/api/v1/admin/servers/srv-jf/excluded-libraries") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"excludedSectionKeys":["mov"]}""")
                        }.status shouldBe HttpStatusCode.OK
                    client
                        .put("/api/v1/admin/servers/srv-silo/excluded-libraries") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"excludedSectionKeys":["mov"]}""")
                        }.status shouldBe HttpStatusCode.OK

                    val adminBundles =
                        MiruJson.decodeFromString<AdminLibraryBundlesResponse>(
                            client.get("/api/v1/admin/library-bundles") { header("X-Api-Key", adminKey) }.bodyAsText(),
                        )
                    adminBundles.bundles.first().degraded shouldBe true
                    adminBundles.bundles.first().activeMemberCount shouldBe 1

                    // Degraded bundle transparently disappears from /api/v1/libraries
                    val degradedList =
                        MiruJson.decodeFromString<LibraryListResponse>(
                            client.get("/api/v1/libraries") { header("X-Api-Key", adminKey) }.bodyAsText(),
                        )
                    degradedList.bundles.shouldBeEmpty()

                    // 8. PATCH rename & DELETE bundle
                    val patchRes =
                        client.patch("/api/v1/admin/library-bundles/${created.id}") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody("""{"name":"Cinema"}""")
                        }
                    patchRes.status shouldBe HttpStatusCode.OK
                    MiruJson.decodeFromString<AdminLibraryBundleDto>(patchRes.bodyAsText()).name shouldBe "Cinema"

                    client
                        .delete("/api/v1/admin/library-bundles/${created.id}") { header("X-Api-Key", adminKey) }
                        .status shouldBe HttpStatusCode.NoContent
                }

                // 9. Follower rejects bundle mutations with 503 leaderOnly
                val follower =
                    object : LeadershipState {
                        override val isLeader: Boolean = false
                        override val state: StateFlow<Boolean> = MutableStateFlow(false).asStateFlow()
                    }
                testApplication {
                    harness.setupInto(this, leadershipState = follower)
                    client
                        .post("/api/v1/admin/library-bundles") {
                            header("X-Api-Key", adminKey)
                            contentType(ContentType.Application.Json)
                            setBody(
                                """{"name":"Movies","members":[""" +
                                    """{"serverId":"srv-plex","sectionKey":"mov"},""" +
                                    """{"serverId":"srv-jf","sectionKey":"mov"}]}""",
                            )
                        }.status shouldBe HttpStatusCode.ServiceUnavailable
                }
            }
        }
    })
