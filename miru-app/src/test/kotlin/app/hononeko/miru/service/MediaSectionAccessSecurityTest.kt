package app.hononeko.miru.service

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.ArtworkData
import app.hononeko.miru.adapter.LibraryItemType
import app.hononeko.miru.adapter.LibraryItemsPage
import app.hononeko.miru.adapter.LibrarySectionInfo
import app.hononeko.miru.adapter.LibraryCatalogCapability
import app.hononeko.miru.adapter.MediaDetailsCapability
import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.RealtimeEventSource
import app.hononeko.miru.adapter.SessionControlCapability
import app.hononeko.miru.adapter.UserRosterCapability
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.adapter.MediaServerEvent
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.MediaUser
import app.hononeko.miru.adapter.MediaUserLibraryAccess
import app.hononeko.miru.adapter.MediaUserRoster
import app.hononeko.miru.adapter.ServerIdentity
import app.hononeko.miru.artwork.ArtworkKind
import app.hononeko.miru.artwork.runtime.ArtworkProxyService
import app.hononeko.miru.artwork.BoundedArtworkCache
import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserLibraryAccessRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicInteger

private class StubSecurityAdapter(
    override val serverType: String = "plex",
    private val sectionLookup: (String) -> Either<MiruError, String?> = { MiruError.NotFound("Media", it).left() },
    private val detailsLookup: (String) -> Either<MiruError, MediaItemDetails> = { MiruError.NotFound("Media", it).left() },
    private val artworkLookup: (String) -> Either<MiruError, ArtworkData> = {
        ArtworkData(bytes = byteArrayOf(1, 2, 3, 4), contentType = "image/jpeg").right()
    },
    private val rosterProvider: () -> Either<MiruError, MediaUserRoster> = {
        MediaUserRoster(emptyList(), complete = true).right()
    },
) : MediaServerAdapter,
    LibraryCatalogCapability,
    UserRosterCapability,
    SessionControlCapability,
    MediaDetailsCapability,
    RealtimeEventSource {
    val sectionCalls = AtomicInteger(0)
    val detailsCalls = AtomicInteger(0)
    val artworkCalls = AtomicInteger(0)

    override suspend fun fetchMediaChildren(
        ratingKey: String,
        allLeaves: Boolean,
    ): Either<MiruError, List<MediaItemDetails>> =
        super<MediaDetailsCapability>.fetchMediaChildren(ratingKey, allLeaves)

    override fun events(): Flow<MediaServerEvent> = emptyFlow()

    override suspend fun checkHealth(): Either<MiruError, ServerIdentity> =
        ServerIdentity("mach-$serverType", "Stub", "1.0", "Linux").right()

    override suspend fun fetchActiveSessions(): Either<MiruError, List<ActiveStreamSnapshot>> =
        emptyList<ActiveStreamSnapshot>().right()

    override suspend fun fetchUsers(): Either<MiruError, List<MediaUser>> = rosterProvider().map { it.users }

    override suspend fun fetchUserRoster(): Either<MiruError, MediaUserRoster> = rosterProvider()

    override suspend fun fetchUserLibraryAccess(): Either<MiruError, List<MediaUserLibraryAccess>> =
        emptyList<MediaUserLibraryAccess>().right()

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
    ): Either<MiruError, LibraryItemsPage> = LibraryItemsPage(totalSize = 0, offset = start, items = emptyList()).right()

    override suspend fun terminateSession(
        sessionId: String,
        reason: String,
    ): Either<MiruError, Unit> = Unit.right()

    override suspend fun fetchMediaDetails(ratingKey: String): Either<MiruError, MediaItemDetails> {
        detailsCalls.incrementAndGet()
        return detailsLookup(ratingKey)
    }

    override suspend fun fetchMediaSectionKey(ratingKey: String): Either<MiruError, String?> {
        sectionCalls.incrementAndGet()
        return sectionLookup(ratingKey)
    }

    override fun mediaArtworkPath(
        ratingKey: String,
        isBackdrop: Boolean,
    ): String = "/library/metadata/$ratingKey/${if (isBackdrop) "art" else "thumb"}"

    override suspend fun fetchArtwork(
        path: String,
        width: Int?,
        height: Int?,
    ): Either<MiruError, ArtworkData> {
        artworkCalls.incrementAndGet()
        return artworkLookup(path)
    }
}

class MediaSectionAccessSecurityTest :
    FunSpec({
        test("blocks cross-server artwork RBAC cache bypass when serverId is omitted and restricted server artwork is cached") {
            val dir = Files.createTempDirectory("miru-mru-184-artwork-")
            val db = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            try {
                val serverRepo = ExposedMediaServerRepository(db)
                val userRepo = ExposedUserRepository(db)
                val libraryRepo = ExposedLibraryRepository(db)
                val historyRepo = ExposedPlaybackHistoryRepository(db)

                // S1 is a historical/disconnected server Alice had access to; S2 is active and restricted
                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-1",
                            name = "Old Plex",
                            serverType = "plex",
                            machineId = "mach-1",
                            baseUrl = "http://old:32400",
                            createdAtMs = 1L,
                            updatedAtMs = 1L,
                        ),
                    ).shouldBeRight()
                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-2",
                            name = "Private Plex",
                            serverType = "plex",
                            machineId = "mach-2",
                            baseUrl = "http://priv:32400",
                            createdAtMs = 2L,
                            updatedAtMs = 2L,
                        ),
                    ).shouldBeRight()
                userRepo.upsert(UserRecord("u-alice", "srv-1", "ext-alice", "alice", createdAtMs = 1L, updatedAtMs = 1L)).shouldBeRight()
                libraryRepo.upsertSection(LibrarySectionRecord("srv-1", "sec-1", "Movies", "movie", 1, updatedAtMs = 1L)).shouldBeRight()
                libraryRepo.upsertSection(LibrarySectionRecord("srv-2", "sec-2", "Private", "movie", 1, updatedAtMs = 2L)).shouldBeRight()
                libraryRepo
                    .replaceUserLibraryAccess(
                        "srv-1",
                        listOf(
                            UserLibraryAccessRecord(
                                "srv-1",
                                "ext-alice",
                                allLibraries = false,
                                sectionKeys = setOf("sec-1"),
                                updatedAtMs = 1L,
                            ),
                        ),
                    ).shouldBeRight()

                // Same ratingKey "rk-collision" exists in history on S1 (accessible) and live cache on S2 (restricted)
                historyRepo
                    .insert(
                        PlaybackHistoryRecord(
                            id = "h-1",
                            serverId = "srv-1",
                            userId = "u-alice",
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "rk-collision",
                                    mediaType = "movie",
                                    title = "Old Movie",
                                    durationMs = 120_000L,
                                    librarySectionKey = "sec-1",
                                ),
                            viewOffsetMs = 120_000L,
                            watchedDurationSec = 120,
                            completionPercent = 100.0,
                            isWatched = true,
                            streamTech = StreamTechRecord("direct_play"),
                            player = PlayerRecord("Web"),
                            startedAtMs = 1_000L,
                            stoppedAtMs = 2_000L,
                        ),
                    ).shouldBeRight()
                libraryRepo
                    .upsertMediaItems(
                        listOf(
                            MediaItemCacheRecord(
                                serverId = "srv-2",
                                ratingKey = "rk-collision",
                                sectionKey = "sec-2",
                                mediaType = "movie",
                                title = "Secret Movie",
                                addedAtMs = 2_000L,
                                updatedAtMs = 2_000L,
                            ),
                        ),
                    ).shouldBeRight()

                val restrictedAdapter =
                    StubSecurityAdapter(
                        serverType = "plex",
                        artworkLookup = { ArtworkData(byteArrayOf(9, 9, 9, 9), "image/jpeg").right() },
                    )
                val restrictedResolver =
                    ServerAdapterResolver.of(
                        adapterForServer = { sid -> if (sid == "srv-2") restrictedAdapter else null },
                        activeServerAdapters = { listOf("srv-2" to restrictedAdapter) },
                    )
                val checker =
                    MediaSectionAccessChecker(
                        libraryRepository = libraryRepo,
                        adapterResolver = restrictedResolver,
                    )
                val proxy =
                    ArtworkProxyService(
                        adapterResolver = restrictedResolver,
                        userRepository = userRepo,
                        cache = BoundedArtworkCache(maxBytes = 1024 * 1024),
                        sectionAccessChecker = checker,
                        libraryRepository = libraryRepo,
                    )

                val admin = MiruPrincipal("acc-admin", "admin", null, MiruRole.ADMIN, emptySet(), AuthSource.SESSION_COOKIE)
                val alice = MiruPrincipal("acc-alice", "alice", null, MiruRole.USER, setOf("u-alice"), AuthSource.SESSION_COOKIE)

                // Admin warms S2's restricted artwork in BoundedArtworkCache
                val adminArt = proxy.getMediaArtwork(admin, "rk-collision", ArtworkKind.THUMB, serverId = "srv-2").shouldBeRight()
                adminArt.bytes.toList() shouldContainExactly listOf(9.toByte(), 9.toByte(), 9.toByte(), 9.toByte())

                // Alice omits serverId: MUST NOT receive S2's cached artwork
                proxy
                    .getMediaArtwork(alice, "rk-collision", ArtworkKind.THUMB, serverId = null)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.Forbidden>()
            } finally {
                db.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("prefers live media_items_cache over stale playback_history, invalidates sectionCache, and revokes deactivated admins") {
            val dir = Files.createTempDirectory("miru-mru-184-section-")
            val db = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            try {
                val serverRepo = ExposedMediaServerRepository(db)
                val userRepo = ExposedUserRepository(db)
                val libraryRepo = ExposedLibraryRepository(db)
                val historyRepo = ExposedPlaybackHistoryRepository(db)

                serverRepo
                    .upsert(MediaServerRecord("srv-1", "Plex", "plex", "mach-1", "http://plex:32400", createdAtMs = 1L, updatedAtMs = 1L))
                    .shouldBeRight()
                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-jf",
                            name = "Jellyfin",
                            serverType = "jellyfin",
                            machineId = "mach-jf",
                            baseUrl = "http://jf:8096",
                            createdAtMs = 1L,
                            updatedAtMs = 1L,
                        ),
                    ).shouldBeRight()
                userRepo.upsert(UserRecord("u-alice", "srv-1", "ext-alice", "alice", createdAtMs = 1L, updatedAtMs = 1L)).shouldBeRight()
                userRepo
                    .upsert(
                        UserRecord(
                            id = "u-deact-admin",
                            serverId = "srv-jf",
                            externalUserId = "jf-admin-1",
                            username = "former-admin",
                            isAdmin = true,
                            deactivatedAtMs = 5_000L,
                            createdAtMs = 1L,
                            updatedAtMs = 5_000L,
                        ),
                    ).shouldBeRight()
                libraryRepo
                    .upsertSection(LibrarySectionRecord("srv-1", "sec-shared", "Shared", "movie", 1, updatedAtMs = 1L))
                    .shouldBeRight()
                libraryRepo
                    .upsertSection(LibrarySectionRecord("srv-1", "sec-private", "Private", "movie", 1, updatedAtMs = 1L))
                    .shouldBeRight()
                libraryRepo
                    .replaceUserLibraryAccess(
                        "srv-1",
                        listOf(
                            UserLibraryAccessRecord(
                                "srv-1",
                                "ext-alice",
                                allLibraries = false,
                                sectionKeys = setOf("sec-shared"),
                                updatedAtMs = 1L,
                            ),
                        ),
                    ).shouldBeRight()

                // Deactivated isAdmin user gets zero library access
                val deactivatedAccess = libraryRepo.findAccessibleLibrariesForMediaUsers(setOf("u-deact-admin")).shouldBeRight()
                deactivatedAccess.allLibrariesServerIds shouldBe emptySet()
                deactivatedAccess.allowedSections shouldBe emptySet()

                // Item watched in shared section, later moved/recycled into restricted section
                historyRepo
                    .insert(
                        PlaybackHistoryRecord(
                            id = "h-moved",
                            serverId = "srv-1",
                            userId = "u-alice",
                            media =
                                MediaMetadataRecord(
                                    ratingKey = "rk-moved",
                                    mediaType = "movie",
                                    title = "Moved Film",
                                    durationMs = 120_000L,
                                    librarySectionKey = "sec-shared",
                                ),
                            viewOffsetMs = 120_000L,
                            watchedDurationSec = 120,
                            completionPercent = 100.0,
                            isWatched = true,
                            streamTech = StreamTechRecord("direct_play"),
                            player = PlayerRecord("Web"),
                            startedAtMs = 1_000L,
                            stoppedAtMs = 2_000L,
                        ),
                    ).shouldBeRight()
                libraryRepo
                    .upsertMediaItems(
                        listOf(
                            MediaItemCacheRecord(
                                serverId = "srv-1",
                                ratingKey = "rk-moved",
                                sectionKey = "sec-private",
                                mediaType = "movie",
                                title = "Now Private",
                                addedAtMs = 3_000L,
                                updatedAtMs = 3_000L,
                            ),
                        ),
                    ).shouldBeRight()

                libraryRepo.findSectionKeysByRatingKey("rk-moved").shouldBeRight() shouldBe setOf("srv-1" to "sec-private")

                var currentLiveSection = "sec-shared"
                val adapter = StubSecurityAdapter(sectionLookup = { currentLiveSection.right() })
                val checker =
                    MediaSectionAccessChecker(
                        libraryRepository = libraryRepo,
                        adapterResolver =
                            ServerAdapterResolver.of(
                                adapterForServer = { sid -> if (sid == "srv-1") adapter else null },
                                activeServerAdapters = { listOf("srv-1" to adapter) },
                            ),
                    )
                val alice = MiruPrincipal("acc-alice", "alice", null, MiruRole.USER, setOf("u-alice"), AuthSource.SESSION_COOKIE)

                // Stale history does not grant access once live cache places item in restricted section
                checker
                    .requireAccessForRatingKey(alice, "rk-moved", serverId = "srv-1")
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.Forbidden>()

                // Uncached lookup populates sectionCache; invalidateCache() clears stale entry on sync
                checker.requireAccessForRatingKey(alice, "rk-uncached", serverId = "srv-1").shouldBeRight()
                currentLiveSection = "sec-private"
                checker.invalidateCache()
                checker
                    .requireAccessForRatingKey(alice, "rk-uncached", serverId = "srv-1")
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.Forbidden>()

                // Jellyfin sync deactivates removed isAdmin users, while Plex preserves local owner "1"
                userRepo
                    .upsert(
                        UserRecord(
                            id = "u-jf-admin-active",
                            serverId = "srv-jf",
                            externalUserId = "jf-admin-2",
                            username = "jf-admin-2",
                            isAdmin = true,
                            createdAtMs = 1L,
                            updatedAtMs = 1L,
                        ),
                    ).shouldBeRight()
                val jfSync =
                    MediaUserSyncService(
                        adapter = StubSecurityAdapter(serverType = "jellyfin"),
                        serverIdProvider = { "srv-jf".right() },
                        userRepository = userRepo,
                        clock = { 9_000L },
                    )
                jfSync.syncOnce().shouldBeRight()
                userRepo.findByExternalId("srv-jf", "jf-admin-2").shouldBeRight()?.deactivatedAtMs.shouldNotBeNull()

                userRepo
                    .upsert(
                        UserRecord(
                            id = "u-plex-owner-1",
                            serverId = "srv-1",
                            externalUserId = "1",
                            username = "owner",
                            isAdmin = true,
                            createdAtMs = 1L,
                            updatedAtMs = 1L,
                        ),
                    ).shouldBeRight()
                val plexSync =
                    MediaUserSyncService(
                        adapter = StubSecurityAdapter(serverType = "plex"),
                        serverIdProvider = { "srv-1".right() },
                        userRepository = userRepo,
                        clock = { 9_000L },
                    )
                plexSync.syncOnce().shouldBeRight()
                userRepo.findByExternalId("srv-1", "1").shouldBeRight()?.deactivatedAtMs.shouldBeNull()
            } finally {
                db.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("blocks cross-server existence oracle and upstream amplification for inaccessible servers and uncached 404 probes") {
            val dir = Files.createTempDirectory("miru-mru-184-oracle-")
            val db = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString())).shouldBeRight()
            try {
                val serverRepo = ExposedMediaServerRepository(db)
                val userRepo = ExposedUserRepository(db)
                val libraryRepo = ExposedLibraryRepository(db)
                val historyRepo = ExposedPlaybackHistoryRepository(db)

                serverRepo
                    .upsert(MediaServerRecord("srv-1", "Plex 1", "plex", "mach-1", "http://p1:32400", createdAtMs = 1L, updatedAtMs = 1L))
                    .shouldBeRight()
                serverRepo
                    .upsert(MediaServerRecord("srv-2", "Plex 2", "plex", "mach-2", "http://p2:32400", createdAtMs = 1L, updatedAtMs = 1L))
                    .shouldBeRight()
                userRepo.upsert(UserRecord("u-alice", "srv-1", "ext-alice", "alice", createdAtMs = 1L, updatedAtMs = 1L)).shouldBeRight()
                libraryRepo.upsertSection(LibrarySectionRecord("srv-1", "sec-1", "Movies", "movie", 1, updatedAtMs = 1L)).shouldBeRight()
                libraryRepo
                    .replaceUserLibraryAccess(
                        "srv-1",
                        listOf(
                            UserLibraryAccessRecord(
                                "srv-1",
                                "ext-alice",
                                allLibraries = false,
                                sectionKeys = setOf("sec-1"),
                                updatedAtMs = 1L,
                            ),
                        ),
                    ).shouldBeRight()

                val adapter1 =
                    StubSecurityAdapter(
                        serverType = "plex",
                        sectionLookup = { MiruError.NotFound("Media", it).left() },
                        detailsLookup = { MiruError.NotFound("Media", it).left() },
                    )
                val adapter2 =
                    StubSecurityAdapter(
                        serverType = "plex",
                        sectionLookup = { "sec-2".right() },
                        detailsLookup = {
                            MediaItemDetails(
                                ratingKey = it,
                                mediaType = MediaType.MOVIE,
                                title = "Secret S2 Film",
                                librarySectionId = "sec-2",
                            ).right()
                        },
                    )
                val twoServerResolver =
                    ServerAdapterResolver.of(
                        adapterForServer = { sid ->
                            when (sid) {
                                "srv-1" -> adapter1
                                "srv-2" -> adapter2
                                else -> null
                            }
                        },
                        activeServerAdapters = { listOf("srv-1" to adapter1, "srv-2" to adapter2) },
                    )
                val checker =
                    MediaSectionAccessChecker(
                        libraryRepository = libraryRepo,
                        adapterResolver = twoServerResolver,
                    )
                val detailsService =
                    MediaDetailsService(
                        adapterResolver = twoServerResolver,
                        playbackHistoryRepository = historyRepo,
                        libraryRepository = libraryRepo,
                        sectionAccessChecker = checker,
                    )
                val alice = MiruPrincipal("acc-alice", "alice", null, MiruRole.USER, setOf("u-alice"), AuthSource.SESSION_COOKIE)

                // Probing srv-2 (inaccessible) or srv-unknown returns uniform 403 Forbidden with ZERO upstream calls
                checker
                    .requireAccessForRatingKey(alice, "999", serverId = "srv-2")
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.Forbidden>()
                checker
                    .requireAccessForRatingKey(alice, "999", serverId = "srv-unknown")
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.Forbidden>()
                detailsService
                    .getMediaDetails(alice, "999", serverId = "srv-2")
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.Forbidden>()
                detailsService
                    .getMediaDetails(alice, "999", serverId = "srv-unknown")
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.Forbidden>()
                adapter2.sectionCalls.get() shouldBe 0
                adapter2.detailsCalls.get() shouldBe 0

                // Omitting serverId on detailsService never probes inaccessible adapter2
                detailsService.getMediaDetails(alice, "999", serverId = null).shouldBeLeft()
                adapter2.detailsCalls.get() shouldBe 0

                // Uncached 404 probe on srv-1 maps to uniform 403 Forbidden in MediaSectionAccessChecker
                checker
                    .requireAccessForRatingKey(alice, "nonexistent-key", serverId = "srv-1")
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.Forbidden>()
            } finally {
                db.close()
                dir.toFile().deleteRecursively()
            }
        }
    })
