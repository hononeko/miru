package app.hononeko.miru.importer.server

import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.HistoryExportMode
import app.hononeko.miru.adapter.LibraryItemType
import app.hononeko.miru.adapter.LibraryItemsPage
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaServerHistoryEntry
import app.hononeko.miru.adapter.MediaServerHistoryPage
import app.hononeko.miru.adapter.MediaServerHistoryPlayer
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.MediaUser
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.adapter.StreamDecision
import app.hononeko.miru.adapter.StreamLocation
import app.hononeko.miru.adapter.StreamMedia
import app.hononeko.miru.adapter.StreamTechnicalInfo
import app.hononeko.miru.adapter.http.SharedMediaServerHttpEngine
import app.hononeko.miru.adapter.runtime.createBuiltInMediaServerProviders
import app.hononeko.miru.adapter.silo.SiloConfig
import app.hononeko.miru.adapter.silo.SiloMediaServerAdapter
import app.hononeko.miru.adapter.silo.createSiloHttpClient
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.core.CanonicalImportMedia
import app.hononeko.miru.importer.core.CanonicalImportRecord
import app.hononeko.miru.importer.core.MiruCanonicalHistoryImportPort
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.repository.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.repository.ExposedHistoryReadRepository
import app.hononeko.miru.persistence.repository.ExposedLibraryExclusionRepository
import app.hononeko.miru.persistence.repository.ExposedLibraryRepository
import app.hononeko.miru.persistence.repository.ExposedMediaServerRepository
import app.hononeko.miru.persistence.repository.ExposedPlaybackWriteRepository
import app.hononeko.miru.persistence.repository.ExposedUserRepository
import arrow.core.Either
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.nio.file.Files
import kotlin.io.path.absolutePathString

private const val T0 = 1_750_000_000_000L
private const val MIN_MS = 60_000L

internal class StubHistoryAdapter(
    override val serverType: String,
    override val capabilities: MediaServerCapabilities,
    private val pageHandler: suspend (
        cursor: String?,
        pageSize: Int,
        sinceMs: Long?,
        excludedSectionKeys: Set<String>,
    ) -> Either<MiruError, MediaServerHistoryPage> = { _, _, _, _ -> MediaServerHistoryPage(emptyList()).right() },
) : MediaServerAdapter {
    var lastAllowedExternalUserIds: Set<String>? = null
    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> =
        ServerIdentity("mid-$serverType", "Stub $serverType", "1.0").right()

    override suspend fun fetchActiveSessions() = emptyList<app.hononeko.miru.adapter.ActiveStreamSnapshot>().right()

    override suspend fun fetchUsers(): Either<MiruError, List<MediaUser>> = emptyList<MediaUser>().right()

    override suspend fun fetchLibrarySections(): Either<MiruError, List<LibrarySectionInfo>> =
        emptyList<LibrarySectionInfo>().right()

    override suspend fun fetchLibraryCount(
        sectionKey: String,
        itemType: LibraryItemType?,
    ): Either<MiruError, Int> = 0.right()

    override suspend fun fetchLibraryItems(
        sectionKey: String,
        start: Int,
        size: Int,
        itemType: LibraryItemType?,
    ): Either<MiruError, LibraryItemsPage> = LibraryItemsPage(0, start, emptyList()).right()

    override suspend fun fetchMediaDetails(ratingKey: String): Either<MiruError, MediaItemDetails> =
        Either.Left(MiruError.NotFound("Media", ratingKey))

    override suspend fun fetchArtwork(
        path: String,
        width: Int?,
        height: Int?,
    ): Either<MiruError, ArtworkData> = Either.Left(MiruError.NotFound("Artwork", path))

    override fun mediaArtworkPath(
        ratingKey: String,
        isBackdrop: Boolean,
    ): String? = null

    override suspend fun terminateSession(
        sessionId: String,
        reason: String,
    ): Either<MiruError, Unit> = Unit.right()

    override suspend fun fetchPlaybackHistory(
        cursor: String?,
        pageSize: Int,
        sinceMs: Long?,
        excludedSectionKeys: Set<String>,
        allowedExternalUserIds: Set<String>?,
    ): Either<MiruError, MediaServerHistoryPage> {
        lastAllowedExternalUserIds = allowedExternalUserIds
        return pageHandler(cursor, pageSize, sinceMs, excludedSectionKeys)
    }
}

internal fun createServerHistoryTestService(
    handle: DatabaseHandle,
    adaptersByServerId: Map<String, MediaServerAdapter>,
    clock: () -> Long = { T0 + 100_000L },
    featurePolicy: MediaFeaturePolicy = MediaFeaturePolicy.ALL_ENABLED,
): MediaServerHistoryImporterService {
    val serverRepo = ExposedMediaServerRepository(handle)
    val userRepo = ExposedUserRepository(handle)
    val writeRepo = ExposedPlaybackWriteRepository(handle)
    val readRepo = ExposedHistoryReadRepository(handle)
    val accountRepo = ExposedAuthAccountRepository(handle)
    val importPort =
        MiruCanonicalHistoryImportPort(
            mediaServerRepository = serverRepo,
            userRepository = userRepo,
            playbackHistoryRepository = writeRepo,
            authAccountRepository = accountRepo,
            historyReadRepository = readRepo,
            clock = clock,
            featurePolicy = featurePolicy,
        )
    return MediaServerHistoryImporterService(
        mediaServerRepository = serverRepo,
        adapterResolver = ServerAdapterResolver.of(adapterForServer = { id -> adaptersByServerId[id] }),
        importPort = importPort,
        userRepository = userRepo,
        libraryRepository = ExposedLibraryRepository(handle),
        libraryExclusionRepository = ExposedLibraryExclusionRepository(handle),
        activeSessionRepository = ExposedActiveSessionRepository(handle),
        authAccountRepository = accountRepo,
        clock = clock,
        featurePolicy = featurePolicy,
    )
}

class MediaServerHistoryImporterServiceTest :
    FunSpec({
        fun openTempSqlite(): DatabaseHandle {
            val dir = Files.createTempDirectory("miru-server-hist-svc-test-")
            return DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").absolutePathString()))
                .shouldBeRight()
        }

        fun serverRecord(
            id: String,
            slug: String,
            name: String,
            type: String,
            baseUrl: String,
        ) = MediaServerRecord(
            id = id,
            slug = slug,
            name = name,
            serverType = type,
            machineId = "mid-$id",
            baseUrl = baseUrl,
            createdAtMs = 1L,
            updatedAtMs = 1L,
        )

        test("inspectPreflight validates serverRef, fails closed when disconnected/NONE, and reports readiness & hints") {
            openTempSqlite().use { handle ->
                val serverRepo = ExposedMediaServerRepository(handle)
                val userRepo = ExposedUserRepository(handle)
                val accountRepo = ExposedAuthAccountRepository(handle)
                val libRepo = ExposedLibraryRepository(handle)
                val exclRepo = ExposedLibraryExclusionRepository(handle)

                serverRepo.upsert(serverRecord("srv-plex", "main-plex", "Main Plex", "plex", "http://plex:32400"))
                    .shouldBeRight()
                serverRepo.upsert(serverRecord("srv-silo", "home-silo", "Home Silo", "silo", "http://silo:8080"))
                    .shouldBeRight()
                serverRepo.upsert(serverRecord("srv-off", "offline", "Offline Server", "plex", "http://off:32400"))
                    .shouldBeRight()
                serverRepo.upsert(
                    serverRecord(
                        "srv-none",
                        "no-export",
                        "Custom Server",
                        "custom",
                        "http://custom:8080"
                    )
                ).shouldBeRight()

                userRepo.upsert(
                    UserRecord(
                        "u-plex-alice",
                        "srv-plex",
                        "1001",
                        "alice",
                        "Alice",
                        null,
                        null,
                        true,
                        null,
                        1L,
                        1L
                    )
                )
                    .shouldBeRight()
                userRepo.upsert(
                    UserRecord(
                        "u-plex-bob",
                        "srv-plex",
                        "1002",
                        "bob",
                        "Bob",
                        null,
                        null,
                        false,
                        null,
                        1L,
                        1L
                    )
                )
                    .shouldBeRight()
                userRepo.upsert(
                    UserRecord(
                        "u-plex-old",
                        "srv-plex",
                        "1003",
                        "former",
                        null,
                        null,
                        null,
                        false,
                        null,
                        1L,
                        1L,
                        deactivatedAtMs = 5L
                    ),
                ).shouldBeRight()
                userRepo.upsert(
                    UserRecord(
                        "u-silo-kids",
                        "srv-silo",
                        "p-kids",
                        "kids",
                        "Kids",
                        null,
                        null,
                        false,
                        null,
                        1L,
                        1L
                    )
                )
                    .shouldBeRight()

                accountRepo.insert(
                    AuthAccountRecord(
                        id = "acct-alice",
                        username = "alice",
                        usernameNormalized = "alice",
                        role = "ADMIN",
                        authProvider = "LOCAL",
                        passwordHash = "hash",
                        createdAtMs = 1L,
                        updatedAtMs = 1L,
                    ),
                ).shouldBeRight()
                accountRepo.replaceLinkedMediaUserIds("acct-alice", setOf("u-plex-alice"), 1L).shouldBeRight()

                libRepo.upsertSection(LibrarySectionRecord("srv-plex", "1", "Movies", "movie", 1, 0, 1, 0L, 0L, 1L, 1L))
                    .shouldBeRight()
                libRepo.upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            "srv-plex",
                            "rk-1",
                            "1",
                            "movie",
                            "Dune",
                            year = 2021,
                            addedAtMs = 1L,
                            updatedAtMs = 1L
                        )
                    ),
                ).shouldBeRight()
                exclRepo.replaceForServer("srv-plex", setOf("9"), 1L).shouldBeRight()

                val perPlayCaps = MediaServerCapabilities.FULL.copy(historyExportMode = HistoryExportMode.PER_PLAY_LOG)
                val noneCaps = MediaServerCapabilities.FULL.copy(historyExportMode = HistoryExportMode.NONE)
                val plexAdapter = StubHistoryAdapter("plex", perPlayCaps)
                val siloAdapter = StubHistoryAdapter("silo", perPlayCaps)
                val noneAdapter = StubHistoryAdapter("custom", noneCaps)
                val adapters = mapOf("srv-plex" to plexAdapter, "srv-silo" to siloAdapter, "srv-none" to noneAdapter)
                val svc = createServerHistoryTestService(handle, adapters)

                svc.inspectPreflight("   ").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                svc.inspectPreflight("does-not-exist").shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
                svc.inspectPreflight("offline").shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
                svc.inspectPreflight("no-export").shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()

                val plexPre = svc.inspectPreflight("main-plex").shouldBeRight()
                plexPre.serverId shouldBe "srv-plex"
                plexPre.serverSlug shouldBe "main-plex"
                plexPre.historyExportMode shouldBe "PER_PLAY_LOG"
                plexPre.deepSynced shouldBe true
                plexPre.cachedItemCount shouldBe 1L
                plexPre.excludedSectionCount shouldBe 1
                plexPre.multiServerContext shouldBe true
                plexPre.configuredServerCount shouldBe 4
                plexPre.users.map { it.username } shouldContainExactly listOf("alice", "bob")
                plexPre.unlinkedUsers.map { it.username } shouldContainExactly listOf("bob")
                plexPre.fidelityNotice shouldContain "Plex"
                plexPre.orderingHints.any { it.contains("Tautulli") } shouldBe true

                val siloPre = svc.inspectPreflight("home-silo").shouldBeRight()
                siloPre.deepSynced shouldBe false
                siloPre.cachedItemCount shouldBe 0L
                siloPre.fidelityNotice shouldContain "profile store"
                siloPre.orderingHints.any { it.contains("sub-profiles") } shouldBe true
            }
        }

        test("inspectPreflight probes Silo /capabilities for 403 scope rejection, unavailable flag, and 404 fallback") {
            openTempSqlite().use { handle ->
                val serverRepo = ExposedMediaServerRepository(handle)
                serverRepo.upsert(serverRecord("srv-silo", "silo", "Silo", "silo", "http://silo.local:8080"))
                    .shouldBeRight()

                fun siloAdapterResponding(
                    status: HttpStatusCode,
                    body: String = "",
                ): SiloMediaServerAdapter =
                    SiloMediaServerAdapter(
                        config = SiloConfig(baseUrl = "http://silo.local:8080", apiKey = "sa_key"),
                        httpClient =
                            createSiloHttpClient(
                                engine =
                                    MockEngine {
                                        val headers =
                                            headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                                        respond(body, status = status, headers = headers)
                                    },
                            ),
                    )

                val err403 =
                    createServerHistoryTestService(
                        handle,
                        mapOf("srv-silo" to siloAdapterResponding(HttpStatusCode.Forbidden))
                    )
                        .inspectPreflight("silo")
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.UpstreamAuthError>()
                err403.message shouldContain "admin:monitor:read"

                val unavailableAdapter = siloAdapterResponding(HttpStatusCode.OK, """{"available":false}""")
                val unavailable =
                    createServerHistoryTestService(handle, mapOf("srv-silo" to unavailableAdapter))
                        .inspectPreflight("silo")
                        .shouldBeLeft()
                        .shouldBeInstanceOf<MiruError.Conflict>()
                unavailable.message shouldContain "not available"

                // Older Silo without /capabilities route returns 404 -> preflight succeeds gracefully
                createServerHistoryTestService(
                    handle,
                    mapOf("srv-silo" to siloAdapterResponding(HttpStatusCode.NotFound))
                )
                    .inspectPreflight("silo")
                    .shouldBeRight()
                    .historyExportMode shouldBe "PER_PLAY_LOG"
            }
        }

        test("importServerHistory hydrates cache metadata, skips active/excluded plays, deduplicates cross-server, and honors dryRun") {
            openTempSqlite().use { handle ->
                val serverRepo = ExposedMediaServerRepository(handle)
                val userRepo = ExposedUserRepository(handle)
                val accountRepo = ExposedAuthAccountRepository(handle)
                val libRepo = ExposedLibraryRepository(handle)
                val exclRepo = ExposedLibraryExclusionRepository(handle)
                val activeRepo = ExposedActiveSessionRepository(handle)
                val writeRepo = ExposedPlaybackWriteRepository(handle)
                val readRepo = ExposedHistoryReadRepository(handle)

                serverRepo.upsert(serverRecord("srv-plex", "plex", "Plex", "plex", "http://plex:32400")).shouldBeRight()
                serverRepo.upsert(serverRecord("srv-jf", "jf", "Jellyfin", "jellyfin", "http://jf:8096"))
                    .shouldBeRight()
                userRepo.upsert(
                    UserRecord(
                        "u-p-alice",
                        "srv-plex",
                        "1001",
                        "alice",
                        null,
                        null,
                        null,
                        true,
                        null,
                        1L,
                        1L
                    )
                ).shouldBeRight()
                userRepo.upsert(
                    UserRecord(
                        "u-j-alice",
                        "srv-jf",
                        "jf-u1",
                        "alice",
                        null,
                        null,
                        null,
                        true,
                        null,
                        1L,
                        1L
                    )
                ).shouldBeRight()
                userRepo.upsert(UserRecord("u-p-bob", "srv-plex", "1002", "bob", null, null, null, false, null, 1L, 1L))
                    .shouldBeRight()
                accountRepo.insert(
                    AuthAccountRecord(
                        id = "acct-alice",
                        username = "alice",
                        usernameNormalized = "alice",
                        role = "ADMIN",
                        authProvider = "LOCAL",
                        passwordHash = "hash",
                        createdAtMs = 1L,
                        updatedAtMs = 1L,
                    ),
                ).shouldBeRight()
                accountRepo.replaceLinkedMediaUserIds("acct-alice", setOf("u-p-alice", "u-j-alice"), 1L).shouldBeRight()

                libRepo.upsertSection(LibrarySectionRecord("srv-plex", "1", "Movies", "movie", 2, 0, 2, 0L, 0L, 1L, 1L))
                    .shouldBeRight()
                libRepo.upsertSection(LibrarySectionRecord("srv-plex", "2", "Shows", "show", 1, 1, 1, 0L, 0L, 1L, 1L))
                    .shouldBeRight()
                libRepo.upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = "srv-plex",
                            ratingKey = "rk-dune",
                            sectionKey = "1",
                            mediaType = "movie",
                            title = "Dune",
                            year = 2021,
                            durationMs = 9_000_000L,
                            thumbPath = "/t/dune",
                            addedAtMs = 1L,
                            updatedAtMs = 1L,
                            providerGuid = "tmdb://438631",
                            externalGuids = listOf("tmdb://438631"),
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-plex",
                            ratingKey = "rk-arrival",
                            sectionKey = "1",
                            mediaType = "movie",
                            title = "Arrival",
                            year = 2016,
                            durationMs = 6_960_000L,
                            thumbPath = "/t/arr",
                            addedAtMs = 1L,
                            updatedAtMs = 1L,
                            providerGuid = "tmdb://329865",
                        ),
                        MediaItemCacheRecord(
                            serverId = "srv-plex",
                            ratingKey = "rk-andor-ep1",
                            sectionKey = "2",
                            mediaType = "episode",
                            title = "Kassa",
                            grandparentTitle = "Andor",
                            grandparentRatingKey = "rk-andor",
                            parentIndex = 1,
                            mediaIndex = 1,
                            year = 2022,
                            durationMs = 2_400_000L,
                            addedAtMs = 1L,
                            updatedAtMs = 1L,
                            grandparentProviderGuid = "tvdb://393189",
                            grandparentExternalGuids = listOf("tvdb://393189", "tmdb://83867"),
                        ),
                    ),
                ).shouldBeRight()
                exclRepo.replaceForServer("srv-plex", setOf("9"), 1L).shouldBeRight()
                activeRepo.upsert(
                    ActiveSessionRecord(
                        serverId = "srv-plex",
                        sessionKey = "sess-live",
                        sessionId = "sid-1",
                        userId = "u-p-alice",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "rk-active",
                                mediaType = "movie",
                                title = "Active Film",
                                year = 2025,
                                librarySectionKey = "1",
                                durationMs = 6_000_000L,
                            ),
                        viewOffsetMs = 300_000L,
                        state = "playing",
                        streamTech = StreamTechRecord("direct_play"),
                        player = PlayerRecord(playerName = "Apple TV"),
                        startedAtMs = T0,
                        lastSeenAtMs = T0,
                    ),
                ).shouldBeRight()

                // Seed existing Jellyfin play of Dune by linked Alice
                writeRepo.insert(
                    PlaybackHistoryRecord(
                        id = "ph-jf-dune",
                        serverId = "srv-jf",
                        userId = "u-j-alice",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "jf-dune",
                                mediaType = "movie",
                                title = "Dune",
                                year = 2021,
                                durationMs = 9_000_000L,
                                providerGuid = "tmdb://438631",
                            ),
                        viewOffsetMs = 9_000_000L,
                        watchedDurationSec = 9_000,
                        completionPercent = 100.0,
                        isWatched = true,
                        streamTech = StreamTechRecord("direct_play"),
                        player = PlayerRecord(playerName = "Jellyfin Web"),
                        startedAtMs = T0,
                        stoppedAtMs = T0 + 150 * MIN_MS,
                    ),
                ).shouldBeRight()

                val plexCaps = MediaServerCapabilities.FULL.copy(historyExportMode = HistoryExportMode.PER_PLAY_LOG)
                val plexAdapter =
                    StubHistoryAdapter("plex", plexCaps) { cursor, _, _, _ ->
                        when (cursor) {
                            null ->
                                MediaServerHistoryPage(
                                    items =
                                        listOf(
                                            // 1. Overlapping cross-server Dune for Alice -> semantic duplicate
                                            MediaServerHistoryEntry(
                                                sourcePlayId = "h-1",
                                                userExternalId = "1001",
                                                userName = "alice",
                                                media = StreamMedia(
                                                    "rk-dune",
                                                    MediaType.MOVIE,
                                                    "Dune",
                                                    librarySectionId = "1"
                                                ),
                                                startedAtMs = T0 + 149 * MIN_MS,
                                                stoppedAtMs = T0 + 149 * MIN_MS,
                                                reportedWatched = true,
                                            ),
                                            // 2. Active session -> skipped as active
                                            MediaServerHistoryEntry(
                                                sourcePlayId = "h-active",
                                                userExternalId = "1001",
                                                userName = "alice",
                                                media = StreamMedia(
                                                    "rk-active",
                                                    MediaType.MOVIE,
                                                    "Active Film",
                                                    librarySectionId = "1"
                                                ),
                                                startedAtMs = T0,
                                                stoppedAtMs = T0 + 5 * MIN_MS,
                                            ),
                                            // 3. New Arrival play (point-in-time -> hydrated with 6_960_000ms cache duration)
                                            MediaServerHistoryEntry(
                                                sourcePlayId = "h-2",
                                                userExternalId = "1001",
                                                userName = "alice",
                                                media = StreamMedia(
                                                    "rk-arrival",
                                                    MediaType.MOVIE,
                                                    "Arrival",
                                                    librarySectionId = "1"
                                                ),
                                                player =
                                                    MediaServerHistoryPlayer(
                                                        name = "Apple TV",
                                                        platform = "tvOS",
                                                        location = StreamLocation.LAN,
                                                    ),
                                                technical =
                                                    StreamTechnicalInfo(
                                                        decision = StreamDecision.DIRECT_PLAY,
                                                        videoCodec = "hevc",
                                                    ),
                                                startedAtMs = T0 + 500 * MIN_MS,
                                                stoppedAtMs = T0 + 500 * MIN_MS,
                                                reportedWatched = true,
                                            ),
                                            // 4. Bob's play (filtered out when userIds=[u-p-alice])
                                            MediaServerHistoryEntry(
                                                sourcePlayId = "h-bob",
                                                userExternalId = "1002",
                                                userName = "bob",
                                                media = StreamMedia(
                                                    "rk-arrival",
                                                    MediaType.MOVIE,
                                                    "Arrival",
                                                    librarySectionId = "1"
                                                ),
                                                startedAtMs = T0 + 600 * MIN_MS,
                                                stoppedAtMs = T0 + 600 * MIN_MS,
                                                reportedWatched = true,
                                            ),
                                        ),
                                    nextCursor = "page-2",
                                    totalEstimated = 5,
                                    skippedExcludedLibrary = 1,
                                    skippedUnsupportedMedia = 2,
                                ).right()

                            "page-2" ->
                                MediaServerHistoryPage(
                                    items =
                                        listOf(
                                            MediaServerHistoryEntry(
                                                sourcePlayId = "h-nodate",
                                                userExternalId = "1001",
                                                userName = "alice",
                                                media = StreamMedia(
                                                    "rk-nodate",
                                                    MediaType.MOVIE,
                                                    "Undated",
                                                    librarySectionId = "1"
                                                ),
                                                missingTimestamp = true,
                                            ),
                                            // Episode omitting parentIndex/index upstream -> hydrated from media_items_cache
                                            MediaServerHistoryEntry(
                                                sourcePlayId = "h-ep-1",
                                                userExternalId = "1001",
                                                userName = "alice",
                                                media =
                                                    StreamMedia(
                                                        ratingKey = "rk-andor-ep1",
                                                        mediaType = MediaType.EPISODE,
                                                        title = "Kassa",
                                                        grandparentTitle = "Andor",
                                                        librarySectionId = "2",
                                                    ),
                                                startedAtMs = T0 + 700 * MIN_MS,
                                                stoppedAtMs = T0 + 700 * MIN_MS,
                                                reportedWatched = true,
                                            ),
                                        ),
                                    nextCursor = null,
                                ).right()

                            else -> MediaServerHistoryPage(emptyList()).right()
                        }
                    }

                val svc = createServerHistoryTestService(handle, mapOf("srv-plex" to plexAdapter))
                val phases = mutableListOf<ServerHistoryImportPhase>()

                val aliceFilter = setOf("u-p-alice")
                val dryReport =
                    svc
                        .importServerHistory(
                            serverRef = "plex",
                            options = ServerHistoryImportOptions(
                                dryRun = true,
                                userIds = aliceFilter,
                                deduplicateCrossServer = true
                            ),
                            onProgress = { phases += it.phase },
                        ).shouldBeRight()
                dryReport.dryRun shouldBe true
                dryReport.playsRead shouldBe 4
                dryReport.playsImported shouldBe 2
                dryReport.playsSkippedSemanticDuplicate shouldBe 1
                dryReport.playsSkippedMissingTimestamp shouldBe 1
                dryReport.playsSkippedExcludedLibrary shouldBe 1
                dryReport.playsSkippedActiveSession shouldBe 1
                dryReport.playsSkippedUnsupportedMedia shouldBe 2
                dryReport.users shouldHaveSize 1
                dryReport.users.single().linkedAccountId shouldBe "acct-alice"
                plexAdapter.lastAllowedExternalUserIds shouldBe setOf("1001")
                readRepo.query(HistoryFilter(serverId = "srv-plex")).shouldBeRight().totalCount shouldBe 0L
                phases.first() shouldBe ServerHistoryImportPhase.PREFLIGHT
                phases.last() shouldBe ServerHistoryImportPhase.DONE

                val realReport =
                    svc
                        .importServerHistory(
                            serverRef = "plex",
                            options = ServerHistoryImportOptions(
                                dryRun = false,
                                userIds = aliceFilter,
                                deduplicateCrossServer = true
                            ),
                        ).shouldBeRight()
                realReport.playsImported shouldBe 2
                realReport.playsSkippedSemanticDuplicate shouldBe 1

                val storedItems = readRepo.query(HistoryFilter(serverId = "srv-plex")).shouldBeRight().items
                storedItems shouldHaveSize 2
                val stored = storedItems.single { it.media.ratingKey == "rk-arrival" }
                stored.media.title shouldBe "Arrival"
                stored.media.year shouldBe 2016
                stored.media.durationMs shouldBe 6_960_000L
                stored.watchedDurationSec shouldBe 6_960
                stored.startedAtMs shouldBe (T0 + 500 * MIN_MS - 6_960_000L)
                stored.stoppedAtMs shouldBe (T0 + 500 * MIN_MS)
                stored.externalImportKey shouldBe "plex-native:srv-plex:h-2"

                val storedEp = storedItems.single { it.media.ratingKey == "rk-andor-ep1" }
                storedEp.media.parentIndex shouldBe 1
                storedEp.media.mediaIndex shouldBe 1
                storedEp.media.durationMs shouldBe 2_400_000L

                // Disabling cross-server dedup imports the overlapping Dune play too
                val noDedup =
                    svc
                        .importServerHistory(
                            serverRef = "plex",
                            options = ServerHistoryImportOptions(
                                dryRun = false,
                                userIds = aliceFilter,
                                deduplicateCrossServer = false
                            ),
                        ).shouldBeRight()
                noDedup.playsImported shouldBe 1
                noDedup.playsSkippedExactDuplicate shouldBe 2
            }
        }

        test("enforces minPlayDurationSeconds on measured-duration plays while preserving point-in-time plays") {
            val dir = Files.createTempDirectory("miru-server-history-min-duration")
            val dbPath = dir.resolve("miru.db").absolutePathString()
            DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight().use { handle ->
                val serverRepo = ExposedMediaServerRepository(handle)
                val readRepo = ExposedHistoryReadRepository(handle)
                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-silo",
                            slug = "silo",
                            name = "Home Silo",
                            serverType = "silo",
                            machineId = "mid-silo",
                            baseUrl = "http://silo.local:8080",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-plex",
                            slug = "plex",
                            name = "Home Plex",
                            serverType = "plex",
                            machineId = "mid-plex",
                            baseUrl = "http://plex.local:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                val siloAdapter =
                    StubHistoryAdapter(
                        serverType = "silo",
                        capabilities = MediaServerCapabilities(historyExportMode = HistoryExportMode.PER_PLAY_LOG),
                    ) { _, _, _, _ ->
                        MediaServerHistoryPage(
                            items =
                                listOf(
                                    // 0-second aborted start -> skipped
                                    MediaServerHistoryEntry(
                                        sourcePlayId = "silo-zero",
                                        userExternalId = "prof-1",
                                        userName = "alice",
                                        media = StreamMedia(
                                            "m-zero",
                                            MediaType.MOVIE,
                                            "Aborted Start",
                                            durationMs = 7_200_000L
                                        ),
                                        startedAtMs = T0,
                                        stoppedAtMs = T0 + 30_000L,
                                        watchedDurationSec = 0,
                                        reportedWatched = false,
                                        hasMeasuredDuration = true,
                                    ),
                                    // 90-second episode peek (even if marked completed) -> skipped under 120s
                                    MediaServerHistoryEntry(
                                        sourcePlayId = "silo-short-ep",
                                        userExternalId = "prof-1",
                                        userName = "alice",
                                        media = StreamMedia(
                                            "ep-short",
                                            MediaType.EPISODE,
                                            "Short Peek",
                                            grandparentTitle = "Show",
                                            durationMs = 2_400_000L
                                        ),
                                        startedAtMs = T0 + 2 * MIN_MS,
                                        stoppedAtMs = T0 + 2 * MIN_MS + 90_000L,
                                        watchedDurationSec = 90,
                                        reportedWatched = true,
                                        hasMeasuredDuration = true,
                                    ),
                                    // 180-second movie play -> imported
                                    MediaServerHistoryEntry(
                                        sourcePlayId = "silo-long",
                                        userExternalId = "prof-1",
                                        userName = "alice",
                                        media = StreamMedia(
                                            "m-long",
                                            MediaType.MOVIE,
                                            "Real Watch",
                                            durationMs = 7_200_000L
                                        ),
                                        startedAtMs = T0 + 10 * MIN_MS,
                                        stoppedAtMs = T0 + 13 * MIN_MS,
                                        watchedDurationSec = 180,
                                        reportedWatched = false,
                                        hasMeasuredDuration = true,
                                    ),
                                    // 35-second music track -> imported via track exemption (>= 30s)
                                    MediaServerHistoryEntry(
                                        sourcePlayId = "silo-track-ok",
                                        userExternalId = "prof-1",
                                        userName = "alice",
                                        media = StreamMedia("tr-ok", MediaType.TRACK, "Song", durationMs = 180_000L),
                                        startedAtMs = T0 + 20 * MIN_MS,
                                        stoppedAtMs = T0 + 20 * MIN_MS + 35_000L,
                                        watchedDurationSec = 35,
                                        reportedWatched = false,
                                        hasMeasuredDuration = true,
                                    ),
                                    // 15-second completed interlude track -> imported via completed track exemption (>= 10s)
                                    MediaServerHistoryEntry(
                                        sourcePlayId = "silo-track-interlude",
                                        userExternalId = "prof-1",
                                        userName = "alice",
                                        media = StreamMedia(
                                            "tr-int",
                                            MediaType.TRACK,
                                            "Interlude",
                                            durationMs = 18_000L
                                        ),
                                        startedAtMs = T0 + 25 * MIN_MS,
                                        stoppedAtMs = T0 + 25 * MIN_MS + 15_000L,
                                        viewOffsetMs = 17_000L,
                                        watchedDurationSec = 15,
                                        reportedWatched = true,
                                        hasMeasuredDuration = true,
                                    ),
                                    // 5-second aborted track -> skipped (< 10s)
                                    MediaServerHistoryEntry(
                                        sourcePlayId = "silo-track-skip",
                                        userExternalId = "prof-1",
                                        userName = "alice",
                                        media = StreamMedia(
                                            "tr-skip",
                                            MediaType.TRACK,
                                            "Skipped Song",
                                            durationMs = 180_000L
                                        ),
                                        startedAtMs = T0 + 30 * MIN_MS,
                                        stoppedAtMs = T0 + 30 * MIN_MS + 5_000L,
                                        watchedDurationSec = 5,
                                        reportedWatched = false,
                                        hasMeasuredDuration = true,
                                    ),
                                ),
                        ).right()
                    }
                val plexAdapter =
                    StubHistoryAdapter(
                        serverType = "plex",
                        capabilities = MediaServerCapabilities(historyExportMode = HistoryExportMode.PER_PLAY_LOG),
                    ) { _, _, _, _ ->
                        MediaServerHistoryPage(
                            items =
                                listOf(
                                    // Deleted Plex item with unknown duration (0s) and hasMeasuredDuration = false -> must NOT be skipped
                                    MediaServerHistoryEntry(
                                        sourcePlayId = "plex-deleted-1",
                                        userExternalId = "1001",
                                        userName = "alice",
                                        media = StreamMedia("plex-deleted:1", MediaType.MOVIE, "Deleted Movie"),
                                        startedAtMs = T0 + 50 * MIN_MS,
                                        stoppedAtMs = T0 + 50 * MIN_MS,
                                        watchedDurationSec = null,
                                        reportedWatched = true,
                                        hasMeasuredDuration = false,
                                    ),
                                ),
                        ).right()
                    }

                val svc =
                    createServerHistoryTestService(handle, mapOf("srv-silo" to siloAdapter, "srv-plex" to plexAdapter))

                svc.inspectPreflight("silo").shouldBeRight().defaultMinPlayDurationSeconds shouldBe 120

                val negErr =
                    svc
                        .importServerHistory(
                            "silo",
                            ServerHistoryImportOptions(dryRun = true, minPlayDurationSeconds = -1)
                        )
                        .shouldBeLeft()
                negErr.shouldBeInstanceOf<MiruError.ValidationError>()

                val dry =
                    svc
                        .importServerHistory("silo", ServerHistoryImportOptions(dryRun = true))
                        .shouldBeRight()
                dry.playsRead shouldBe 6
                dry.playsImported shouldBe 3
                dry.playsSkippedShort shouldBe 3
                dry.users.single().playsSkippedShort shouldBe 3

                val real =
                    svc
                        .importServerHistory("silo", ServerHistoryImportOptions(dryRun = false))
                        .shouldBeRight()
                real.playsImported shouldBe 3
                real.playsSkippedShort shouldBe 3
                readRepo.query(HistoryFilter(serverId = "srv-silo")).shouldBeRight().totalCount shouldBe 3L

                // Passing minPlayDurationSeconds = 0 disables filtering and imports the remaining 3 short plays
                val includeShort =
                    svc
                        .importServerHistory(
                            "silo",
                            ServerHistoryImportOptions(dryRun = false, minPlayDurationSeconds = 0)
                        )
                        .shouldBeRight()
                includeShort.playsImported shouldBe 3
                includeShort.playsSkippedExactDuplicate shouldBe 3
                includeShort.playsSkippedShort shouldBe 0
                readRepo.query(HistoryFilter(serverId = "srv-silo")).shouldBeRight().totalCount shouldBe 6L

                // Point-in-time Plex play with unknown 0s duration is unaffected by 120s minimum
                val plexReport =
                    svc
                        .importServerHistory("plex", ServerHistoryImportOptions(dryRun = false))
                        .shouldBeRight()
                plexReport.playsImported shouldBe 1
                plexReport.playsSkippedShort shouldBe 0
            }
        }

        test("createBuiltInMediaServerProviders registers all cataloged built-in and feature-gated providers") {
            SharedMediaServerHttpEngine().use { engine ->
                val providers = createBuiltInMediaServerProviders(engine)
                providers.keys shouldBe app.hononeko.miru.adapter.MediaServerProviderCatalog.ALL_SERVER_TYPES
            }
        }

        test("skips MediaType.TRACK entries in native server backfill when ENABLE_MUSIC is false") {
            val dbHandle =
                DatabaseFactory
                    .createAndMigrate(DatabaseConfig.Sqlite("file:server-history-music-gate?mode=memory&cache=shared"))
                    .shouldBeRight()
            dbHandle.use { handle ->
                val serverRepo = ExposedMediaServerRepository(handle)
                val readRepo = ExposedHistoryReadRepository(handle)
                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-plex",
                            slug = "plex",
                            name = "Home Plex",
                            serverType = "plex",
                            machineId = "mach-plex",
                            baseUrl = "http://plex.local:32400",
                            createdAtMs = 1L,
                            updatedAtMs = 1L,
                        ),
                    ).shouldBeRight()

                val entries =
                    listOf(
                        MediaServerHistoryEntry(
                            sourcePlayId = "plex-mov-1",
                            userExternalId = "u-ext-1",
                            userName = "alice",
                            media =
                                StreamMedia(
                                    ratingKey = "mov-1",
                                    mediaType = MediaType.MOVIE,
                                    title = "Dune",
                                    durationMs = 7_200_000L,
                                ),
                            startedAtMs = T0,
                            stoppedAtMs = T0 + 7_200_000L,
                            watchedDurationSec = 7_200,
                            reportedWatched = true,
                        ),
                        MediaServerHistoryEntry(
                            sourcePlayId = "plex-trk-1",
                            userExternalId = "u-ext-1",
                            userName = "alice",
                            media =
                                StreamMedia(
                                    ratingKey = "trk-1",
                                    mediaType = MediaType.TRACK,
                                    title = "Feather",
                                    parentTitle = "Modal Soul",
                                    grandparentTitle = "Nujabes",
                                    durationMs = 175_000L,
                                ),
                            startedAtMs = T0 + 8_000_000L,
                            stoppedAtMs = T0 + 8_175_000L,
                            watchedDurationSec = 175,
                            reportedWatched = true,
                        ),
                    )
                val plexAdapter =
                    StubHistoryAdapter(
                        serverType = "plex",
                        capabilities = MediaServerCapabilities.FULL.copy(historyExportMode = HistoryExportMode.PER_PLAY_LOG),
                    ) { _, _, _, _ ->
                        MediaServerHistoryPage(items = entries, nextCursor = null, totalEstimated = entries.size).right()
                    }

                val disabledSvc =
                    createServerHistoryTestService(
                        handle = handle,
                        adaptersByServerId = mapOf("srv-plex" to plexAdapter),
                        featurePolicy = MediaFeaturePolicy(emptySet()),
                    )
                val reportDisabled =
                    disabledSvc
                        .importServerHistory("plex", ServerHistoryImportOptions(dryRun = false))
                        .shouldBeRight()
                reportDisabled.playsImported shouldBe 1
                reportDisabled.playsSkippedUnsupportedMedia shouldBe 1
                readRepo.query(HistoryFilter(serverId = "srv-plex")).shouldBeRight().items.map { it.media.mediaType } shouldBe
                    listOf("movie")

                // Enabling ENABLE_MUSIC allows subsequent backfill to import the track
                val enabledSvc =
                    createServerHistoryTestService(
                        handle = handle,
                        adaptersByServerId = mapOf("srv-plex" to plexAdapter),
                        featurePolicy = MediaFeaturePolicy.ALL_ENABLED,
                    )
                val reportEnabled =
                    enabledSvc
                        .importServerHistory("plex", ServerHistoryImportOptions(dryRun = false))
                        .shouldBeRight()
                reportEnabled.playsImported shouldBe 1
                reportEnabled.playsSkippedExactDuplicate shouldBe 1
                reportEnabled.playsSkippedUnsupportedMedia shouldBe 0
            }
        }

        test("isBelowImportMinDuration applies live_tv duration threshold semantics") {
            val shortLivePlay =
                CanonicalImportRecord.Play(
                    sourcePlayId = "live-short",
                    userExternalId = "u-1",
                    userName = "alice",
                    media =
                        CanonicalImportMedia(
                            ratingKey = "ch-1",
                            mediaType = "live_tv",
                            title = "News",
                            grandparentTitle = "CNN",
                            durationMs = 1_800_000L,
                        ),
                    viewOffsetMs = 1_800_000L,
                    watchedDurationSec = 10,
                    reportedCompletionPercent = 100.0,
                    reportedWatched = true,
                    hasMeasuredDuration = true,
                    startedAtMs = T0,
                    stoppedAtMs = T0 + 10_000L,
                )
            val longLivePlay =
                shortLivePlay.copy(
                    sourcePlayId = "live-long",
                    viewOffsetMs = 0L,
                    watchedDurationSec = 600,
                    reportedCompletionPercent = 0.0,
                    reportedWatched = false,
                    stoppedAtMs = T0 + 600_000L,
                )

            isBelowImportMinDuration(shortLivePlay, minPlayDurationSeconds = 120, watchedThresholdPercent = 85) shouldBe true
            isBelowImportMinDuration(longLivePlay, minPlayDurationSeconds = 120, watchedThresholdPercent = 85) shouldBe false
            isBelowImportMinDuration(
                shortLivePlay.copy(hasMeasuredDuration = false),
                minPlayDurationSeconds = 120,
                watchedThresholdPercent = 85,
            ) shouldBe false
            isBelowImportMinDuration(shortLivePlay, minPlayDurationSeconds = 0, watchedThresholdPercent = 85) shouldBe false
        }

        test("importServerHistory enforces live_tv semantics and ENABLE_LIVE_TV gating") {

            val dbHandle =
                DatabaseFactory
                    .createAndMigrate(DatabaseConfig.Sqlite("file:server-history-livetv-semantics?mode=memory&cache=shared"))
                    .shouldBeRight()
            dbHandle.use { handle ->
                val serverRepo = ExposedMediaServerRepository(handle)
                val readRepo = ExposedHistoryReadRepository(handle)
                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-plex",
                            slug = "plex",
                            name = "Home Plex",
                            serverType = "plex",
                            machineId = "mach-plex",
                            baseUrl = "http://plex.local:32400",
                            createdAtMs = 1L,
                            updatedAtMs = 1L,
                        ),
                    ).shouldBeRight()

                val entries =
                    listOf(
                        MediaServerHistoryEntry(
                            sourcePlayId = "live-short-entry",
                            userExternalId = "u-ext-1",
                            userName = "alice",
                            media =
                                StreamMedia(
                                    ratingKey = "ch-1",
                                    mediaType = MediaType.LIVE_TV,
                                    title = "Channel Surf",
                                    grandparentTitle = "CNN",
                                    durationMs = 1_800_000L,
                                ),
                            startedAtMs = T0,
                            stoppedAtMs = T0 + 10_000L,
                            viewOffsetMs = 1_800_000L,
                            watchedDurationSec = 10,
                            reportedCompletionPercent = 100.0,
                            reportedWatched = true,
                            hasMeasuredDuration = true,
                        ),
                        MediaServerHistoryEntry(
                            sourcePlayId = "live-long-entry",
                            userExternalId = "u-ext-1",
                            userName = "alice",
                            media =
                                StreamMedia(
                                    ratingKey = "ch-2",
                                    mediaType = MediaType.LIVE_TV,
                                    title = "Prime Time",
                                    grandparentTitle = "ABC",
                                    durationMs = 3_600_000L,
                                ),
                            startedAtMs = T0 + 10 * MIN_MS,
                            stoppedAtMs = T0 + 20 * MIN_MS,
                            viewOffsetMs = 0L,
                            watchedDurationSec = 600,
                            reportedCompletionPercent = 95.0,
                            reportedWatched = false,
                            hasMeasuredDuration = true,
                        ),
                    )
                val plexAdapter =
                    StubHistoryAdapter(
                        serverType = "plex",
                        capabilities = MediaServerCapabilities.FULL.copy(historyExportMode = HistoryExportMode.PER_PLAY_LOG),
                    ) { _, _, _, _ ->
                        MediaServerHistoryPage(items = entries, nextCursor = null, totalEstimated = entries.size).right()
                    }

                // With ENABLE_LIVE_TV disabled, both Live TV entries are skipped as unsupported media
                val disabledSvc =
                    createServerHistoryTestService(
                        handle = handle,
                        adaptersByServerId = mapOf("srv-plex" to plexAdapter),
                        featurePolicy = MediaFeaturePolicy(emptySet()),
                    )
                val disabledReport =
                    disabledSvc
                        .importServerHistory("plex", ServerHistoryImportOptions(dryRun = false))
                        .shouldBeRight()
                disabledReport.playsImported shouldBe 0
                disabledReport.playsSkippedUnsupportedMedia shouldBe 2

                // With ENABLE_LIVE_TV enabled, short measured live_tv is skipped and long live_tv gets 0.0% / watched=true
                val progressSnapshots = mutableListOf<ServerHistoryImportProgress>()
                val enabledSvc =
                    createServerHistoryTestService(
                        handle = handle,
                        adaptersByServerId = mapOf("srv-plex" to plexAdapter),
                        featurePolicy = MediaFeaturePolicy.ALL_ENABLED,
                    )
                val enabledReport =
                    enabledSvc
                        .importServerHistory(
                            serverRef = "plex",
                            options = ServerHistoryImportOptions(dryRun = false),
                            onProgress = { progressSnapshots += it },
                        ).shouldBeRight()
                enabledReport.playsRead shouldBe 2
                enabledReport.playsImported shouldBe 1
                enabledReport.playsSkippedShort shouldBe 1
                progressSnapshots.last().playsSkippedShort shouldBe 1

                val stored = readRepo.query(HistoryFilter(serverId = "srv-plex")).shouldBeRight().items.single()
                stored.media.mediaType shouldBe "live_tv"
                stored.completionPercent shouldBe 0.0
                stored.isWatched shouldBe true
            }
        }
    })
