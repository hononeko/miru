package app.hononeko.miru.service

import app.hononeko.miru.adapter.FullMediaServerAdapter
import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.CanonicalMediaGuidMatchRecord
import app.hononeko.miru.persistence.model.CanonicalMediaGuidTargetRecord
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.LibrarySnapshotRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaItemDetailedStatsRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaPlaySummary
import app.hononeko.miru.persistence.model.MediaPlaySummaryWithRecent
import app.hononeko.miru.persistence.model.MediaUserWatchStatRecord
import app.hononeko.miru.persistence.model.MediaWatchWindowStatRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.repository.HistoryReadRepository
import app.hononeko.miru.persistence.repository.StubLibraryRepository
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import app.hononeko.miru.access.MediaSectionAccessChecker

class MediaDetailsDecomposedServicesTest :
    FunSpec({
        val admin =
            MiruPrincipal(
                accountId = "admin-1",
                username = "admin",
                role = MiruRole.ADMIN,
                linkedMediaUserIds = emptySet(),
            )

        test("MediaDetailsQueryService serves live details and falls back to archived history when upstream returns NotFound") {
            val adapter = mockk<FullMediaServerAdapter>()
            every { adapter.capabilities } returns MediaServerCapabilities(supportsMediaDetails = true)
            every { adapter.mediaDetails } returns adapter
            coEvery { adapter.fetchMediaDetails("rk-live") } returns
                MediaItemDetails(
                    ratingKey = "rk-live",
                    mediaType = MediaType.MOVIE,
                    title = "Arrival",
                    year = 2016,
                    librarySectionId = "1",
                ).right()
            coEvery { adapter.fetchMediaDetails("rk-gone") } returns
                MiruError.NotFound(resource = "Media item", id = "rk-gone").left()

            val historyRepo = mockk<HistoryReadRepository>()
            coEvery { historyRepo.summarizeAndListRecent(any(), any(), any(), any()) } returns
                MediaPlaySummaryWithRecent(
                    summary = MediaPlaySummary.EMPTY.copy(totalPlays = 2L, totalWatchDurationSec = 7_000L),
                    recentPlays = emptyList(),
                ).right()
            coEvery { historyRepo.findLatestByRatingKey("rk-gone", any(), any()) } returns
                PlaybackHistoryRecord(
                    id = "h-1",
                    serverId = "srv-1",
                    userId = "u-1",
                    media =
                        MediaMetadataRecord(
                            ratingKey = "rk-gone",
                            mediaType = "movie",
                            title = "Removed Film",
                            year = 1999,
                            durationMs = 5_400_000L,
                        ),
                    viewOffsetMs = 5_000_000L,
                    watchedDurationSec = 5_000,
                    completionPercent = 98.0,
                    isWatched = true,
                    streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                    player = PlayerRecord(playerName = "Web"),
                    startedAtMs = 1_000L,
                    stoppedAtMs = 6_000L,
                ).right()

            val libRepo =
                object : StubLibraryRepository() {
                    override suspend fun findMediaAvailability(
                        keys: Set<Pair<String?, String>>,
                    ): Either<MiruError.PersistenceError, Map<Pair<String?, String>, Boolean>> =
                        emptyMap<Pair<String?, String>, Boolean>().right()
                }
            val resolver = ServerAdapterResolver.single(adapter)
            val accessChecker =
                MediaSectionAccessChecker(
                    libraryAccessRepository = libRepo,
                    libraryCatalogRepository = libRepo,
                    adapterResolver = resolver,
                )
            val queryService =
                MediaDetailsQueryService(
                    adapterResolver = resolver,
                    playbackHistoryRepository = historyRepo,
                    libraryCatalogRepository = libRepo,
                    libraryAccessRepository = libRepo,
                    mediaGraphReadRepository = libRepo,
                    sectionAccessChecker = accessChecker,
                )

            val live = queryService.getMediaDetails(admin, "rk-live").shouldBeRight().shouldBeInstanceOf<MediaDetailsResult.Live>()
            live.title shouldBe "Arrival"
            live.playSummary.totalPlays shouldBe 2L

            val archived = queryService.getMediaDetails(admin, "rk-gone").shouldBeRight().shouldBeInstanceOf<MediaDetailsResult.Archived>()
            archived.title shouldBe "Removed Film"
            archived.removedFromServer shouldBe true
        }

        test("MediaChildrenService uses synced leaf fallback when adapter does not support direct child listing") {
            val adapter = mockk<FullMediaServerAdapter>()
            every { adapter.capabilities } returns
                MediaServerCapabilities(
                    supportsMediaDetails = true,
                    supportsMediaChildren = false,
                    supportsLibraries = true,
                )
            every { adapter.mediaDetails } returns adapter
            coEvery { adapter.fetchMediaDetails("show-1") } returns
                MediaItemDetails(
                    ratingKey = "show-1",
                    mediaType = MediaType.SHOW,
                    title = "Andor",
                    librarySectionId = "sec-tv",
                ).right()

            val resolver =
                object : ServerAdapterResolver {
                    override suspend fun adapterForServer(serverId: String?): MediaServerAdapter? =
                        if (serverId == "srv-1") adapter else null

                    override suspend fun activeServerAdapters(): List<Pair<String?, MediaServerAdapter>> = listOf("srv-1" to adapter)

                    override suspend fun capabilitiesForServer(serverId: String?): MediaServerCapabilities = adapter.capabilities
                }

            val libRepo =
                object : StubLibraryRepository() {
                    override suspend fun findSection(
                        serverId: String,
                        sectionKey: String,
                    ): Either<MiruError.PersistenceError, LibrarySectionRecord?> =
                        LibrarySectionRecord(
                            serverId = serverId,
                            sectionKey = sectionKey,
                            title = "TV",
                            sectionType = "show",
                            itemCount = 10,
                            totalSizeBytes = 100L,
                            updatedAtMs = 1_000L,
                        ).right()

                    override suspend fun findSnapshots(
                        serverId: String,
                        sectionKey: String,
                        limit: Int,
                        fromMs: Long?,
                        toMs: Long?,
                    ): Either<MiruError.PersistenceError, List<LibrarySnapshotRecord>> =
                        listOf(
                            LibrarySnapshotRecord(
                                id = "snap-1",
                                serverId = serverId,
                                sectionKey = sectionKey,
                                capturedAtMs = 1_000L,
                                itemCount = 10,
                                childCount = 0,
                                leafCount = 0,
                                totalSizeBytes = 100L,
                                totalDurationMs = 0L,
                            ),
                        ).right()

                    override suspend fun findCachedChildrenByGrandparent(
                        serverId: String,
                        grandparentRatingKey: String,
                        mediaType: String,
                        allowedSectionKeys: Set<String>?,
                        limit: Int,
                    ): Either<MiruError.PersistenceError, List<MediaItemCacheRecord>> =
                        listOf(
                            MediaItemCacheRecord(
                                serverId = serverId,
                                ratingKey = "ep-1",
                                sectionKey = "sec-tv",
                                mediaType = "episode",
                                title = "Kassa",
                                grandparentRatingKey = grandparentRatingKey,
                                grandparentTitle = "Andor",
                                parentIndex = 1,
                                mediaIndex = 1,
                                addedAtMs = 1_000_000L,
                                updatedAtMs = 2_000_000L,
                            ),
                        ).right()
                }
            val accessChecker =
                MediaSectionAccessChecker(
                    libraryAccessRepository = libRepo,
                    libraryCatalogRepository = libRepo,
                    adapterResolver = resolver,
                )
            val childrenService =
                MediaChildrenService(
                    adapterResolver = resolver,
                    libraryCatalogRepository = libRepo,
                    libraryAccessRepository = libRepo,
                    mediaGraphReadRepository = libRepo,
                    sectionAccessChecker = accessChecker,
                )

            // Direct children (allLeaves = false) returns 409 Conflict instructing caller to pass allLeaves=true.
            childrenService
                .getMediaChildren(admin, "show-1", serverId = "srv-1", allLeaves = false)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()

            // Synced leaf fallback returns cached episodes.
            val result = childrenService.getMediaChildren(admin, "show-1", serverId = "srv-1", allLeaves = true).shouldBeRight()
            assertSoftly(result) {
                parentRatingKey shouldBe "show-1"
                allLeaves shouldBe true
                children.shouldHaveSize(1)
                children.first().title shouldBe "Kassa"
            }
        }

        test("MediaGuidResolveService and MediaItemStatsService validate inputs and resolve via narrow ports") {
            val adapter = mockk<FullMediaServerAdapter>()
            every { adapter.capabilities } returns MediaServerCapabilities(supportsMediaDetails = true)
            every { adapter.mediaDetails } returns adapter
            coEvery { adapter.fetchMediaDetails("rk-1") } returns
                MediaItemDetails(
                    ratingKey = "rk-1",
                    mediaType = MediaType.MOVIE,
                    title = "Interstellar",
                    librarySectionId = "1",
                ).right()

            val libRepo =
                object : StubLibraryRepository() {
                    override suspend fun findMediaByExternalGuid(
                        providerGuid: String,
                        mediaType: String?,
                        serverId: String?,
                    ): Either<MiruError.PersistenceError, List<CanonicalMediaGuidMatchRecord>> =
                        listOf(
                            CanonicalMediaGuidMatchRecord(
                                entityId = 1L,
                                mediaType = "movie",
                                title = "Interstellar",
                                year = 2014,
                                isAvailable = true,
                                guids = listOf(providerGuid),
                                targets =
                                    listOf(
                                        CanonicalMediaGuidTargetRecord(
                                            serverId = "srv-1",
                                            ratingKey = "rk-1",
                                            sectionKey = "1",
                                            isLive = true,
                                            thumbPath = "/thumb/1",
                                        ),
                                    ),
                            ),
                        ).right()
                }
            val resolver = ServerAdapterResolver.single(adapter)
            val accessChecker =
                MediaSectionAccessChecker(
                    libraryAccessRepository = libRepo,
                    libraryCatalogRepository = libRepo,
                    adapterResolver = resolver,
                )

            val guidService =
                MediaGuidResolveService(
                    adapterResolver = resolver,
                    mediaGraphReadRepository = libRepo,
                    sectionAccessChecker = accessChecker,
                )
            guidService.resolveMediaByGuid(admin, "invalid-guid").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            val resolved = guidService.resolveMediaByGuid(admin, "tmdb://157336", mediaTypeRaw = "movie").shouldBeRight()
            resolved.matches.shouldHaveSize(1)
            resolved.matches.first().title shouldBe "Interstellar"

            val historyRepo = mockk<HistoryReadRepository>()
            coEvery { historyRepo.summarizeMediaDetailedStats(any(), any(), any(), any(), any()) } returns
                MediaItemDetailedStatsRecord(
                    windows = listOf(MediaWatchWindowStatRecord(days = 7, totalPlays = 2L, totalWatchDurationSec = 6_000L)),
                    users =
                        listOf(
                            MediaUserWatchStatRecord(
                                userId = "u-1",
                                totalPlays = 2L,
                                totalWatchDurationSec = 6_000L,
                                lastWatchedAtMs = 5_000L,
                            ),
                        ),
                ).right()

            val queryService =
                MediaDetailsQueryService(
                    adapterResolver = resolver,
                    playbackHistoryRepository = historyRepo,
                    libraryCatalogRepository = libRepo,
                    libraryAccessRepository = libRepo,
                    mediaGraphReadRepository = libRepo,
                    sectionAccessChecker = accessChecker,
                )
            val statsService =
                MediaItemStatsService(
                    mediaDetailsQueryService = queryService,
                    playbackHistoryRepository = historyRepo,
                )

            statsService
                .getMediaStats(admin, "rk-1", daysRaw = "not-a-number")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
            val stats = statsService.getMediaStats(admin, "rk-1", daysRaw = "7").shouldBeRight()
            assertSoftly(stats) {
                title shouldBe "Interstellar"
                windows.shouldHaveSize(1)
                windows.first().totalPlays shouldBe 2L
                users.shouldHaveSize(1)
            }
        }

        test("MediaItemStatsService resolves live and archived targets without invoking recentPlays, seriesPlaySummary, or seerr") {
            val adapter = mockk<FullMediaServerAdapter>()
            every { adapter.capabilities } returns MediaServerCapabilities(supportsMediaDetails = true)
            every { adapter.mediaDetails } returns adapter
            coEvery { adapter.fetchMediaDetails("ep-live") } returns
                MediaItemDetails(
                    ratingKey = "ep-live",
                    mediaType = MediaType.EPISODE,
                    title = "Pilot",
                    grandparentTitle = "Andor",
                    parentIndex = 1,
                    index = 1,
                    librarySectionId = "sec-tv",
                ).right()
            coEvery { adapter.fetchMediaDetails("mov-archived") } returns
                MiruError.NotFound(resource = "Media item", id = "mov-archived").left()

            val historyRepo = mockk<HistoryReadRepository>()
            coEvery { historyRepo.findLatestByRatingKey("mov-archived", any(), any()) } returns
                PlaybackHistoryRecord(
                    id = "h-arch",
                    serverId = "srv-1",
                    userId = "u-1",
                    media =
                        MediaMetadataRecord(
                            ratingKey = "mov-archived",
                            mediaType = "movie",
                            title = "Archived Movie",
                            year = 2005,
                            durationMs = 5_000_000L,
                        ),
                    viewOffsetMs = 5_000_000L,
                    watchedDurationSec = 5_000,
                    completionPercent = 100.0,
                    isWatched = true,
                    streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                    player = PlayerRecord(playerName = "Web"),
                    startedAtMs = 1_000L,
                    stoppedAtMs = 6_000L,
                ).right()
            coEvery { historyRepo.summarizeMediaDetailedStats(any(), any(), any(), any(), any()) } returns
                MediaItemDetailedStatsRecord(
                    windows = listOf(MediaWatchWindowStatRecord(days = 30, totalPlays = 4L, totalWatchDurationSec = 12_000L)),
                    users = emptyList(),
                ).right()

            var findSectionCalls = 0
            val libRepo =
                object : StubLibraryRepository() {
                    override suspend fun findSection(
                        serverId: String,
                        sectionKey: String,
                    ): Either<MiruError.PersistenceError, LibrarySectionRecord?> {
                        findSectionCalls += 1
                        return null.right()
                    }
                }
            val seerrResolver = mockk<MediaSeerrContextResolver>()
            val resolver = ServerAdapterResolver.single(adapter)
            val accessChecker =
                MediaSectionAccessChecker(
                    libraryAccessRepository = libRepo,
                    libraryCatalogRepository = libRepo,
                    adapterResolver = resolver,
                )
            val queryService =
                MediaDetailsQueryService(
                    adapterResolver = resolver,
                    playbackHistoryRepository = historyRepo,
                    libraryCatalogRepository = libRepo,
                    libraryAccessRepository = libRepo,
                    mediaGraphReadRepository = libRepo,
                    sectionAccessChecker = accessChecker,
                    seerrContextResolver = seerrResolver,
                )
            val statsService =
                MediaItemStatsService(
                    mediaDetailsQueryService = queryService,
                    playbackHistoryRepository = historyRepo,
                )

            val liveStats = statsService.getMediaStats(admin, "ep-live", daysRaw = "30").shouldBeRight()
            liveStats.title shouldBe "Pilot"
            liveStats.mediaType shouldBe "episode"
            liveStats.removedFromServer shouldBe false

            val archivedStats = statsService.getMediaStats(admin, "mov-archived", daysRaw = "30").shouldBeRight()
            archivedStats.title shouldBe "Archived Movie"
            archivedStats.mediaType shouldBe "movie"
            archivedStats.removedFromServer shouldBe true

            findSectionCalls shouldBe 0
            coVerify(exactly = 0) { historyRepo.summarizeAndListRecent(any(), any(), any(), any()) }
            coVerify(exactly = 0) { historyRepo.summarizeSeriesByTitle(any(), any(), any()) }
            coVerify(exactly = 0) { seerrResolver.resolveForLive(any(), any(), any(), any()) }
            coVerify(exactly = 0) { seerrResolver.resolveForArchived(any(), any(), any()) }
        }

        test("MediaDetailsQueryService rejects archived track and live_tv lookups with 409 when MUSIC/LIVE_TV is disabled") {
            val adapter = mockk<FullMediaServerAdapter>()
            every { adapter.capabilities } returns MediaServerCapabilities(supportsMediaDetails = true)
            every { adapter.mediaDetails } returns adapter
            coEvery { adapter.fetchMediaDetails(any()) } returns
                MiruError.NotFound(resource = "Media item", id = "missing").left()

            fun archivedPlay(
                ratingKey: String,
                mediaType: String,
            ) = PlaybackHistoryRecord(
                id = "h-$ratingKey",
                serverId = "srv-1",
                userId = "u-1",
                media =
                    MediaMetadataRecord(
                        ratingKey = ratingKey,
                        mediaType = mediaType,
                        title = "Archived $mediaType",
                        durationMs = 60_000L,
                    ),
                viewOffsetMs = 60_000L,
                watchedDurationSec = 60,
                completionPercent = 100.0,
                isWatched = true,
                streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                player = PlayerRecord(playerName = "Web"),
                startedAtMs = 1_000L,
                stoppedAtMs = 61_000L,
            )

            val historyRepo = mockk<HistoryReadRepository>()
            coEvery { historyRepo.findLatestByRatingKey("rk-track", any(), any()) } returns archivedPlay("rk-track", "track").right()
            coEvery { historyRepo.findLatestByRatingKey("rk-live", any(), any()) } returns archivedPlay("rk-live", "live_tv").right()
            coEvery { historyRepo.summarizeAndListRecent(any(), any(), any(), any()) } returns
                MediaPlaySummaryWithRecent(summary = MediaPlaySummary.EMPTY, recentPlays = emptyList()).right()

            val libRepo =
                object : StubLibraryRepository() {
                    override suspend fun findMediaAvailability(
                        keys: Set<Pair<String?, String>>,
                    ): Either<MiruError.PersistenceError, Map<Pair<String?, String>, Boolean>> =
                        emptyMap<Pair<String?, String>, Boolean>().right()
                }
            val resolver = ServerAdapterResolver.single(adapter)
            val accessChecker =
                MediaSectionAccessChecker(
                    libraryAccessRepository = libRepo,
                    libraryCatalogRepository = libRepo,
                    adapterResolver = resolver,
                )

            val gatedService =
                MediaDetailsQueryService(
                    adapterResolver = resolver,
                    playbackHistoryRepository = historyRepo,
                    libraryCatalogRepository = libRepo,
                    libraryAccessRepository = libRepo,
                    mediaGraphReadRepository = libRepo,
                    sectionAccessChecker = accessChecker,
                    featurePolicy = MediaFeaturePolicy.NONE,
                )
            gatedService.getMediaDetails(admin, "rk-track", archivedOnly = true).shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
            gatedService.getMediaDetails(admin, "rk-live", archivedOnly = true).shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
            gatedService
                .resolveAccessibleMediaTarget(admin, "rk-track", archivedOnly = true)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()

            val enabledService =
                MediaDetailsQueryService(
                    adapterResolver = resolver,
                    playbackHistoryRepository = historyRepo,
                    libraryCatalogRepository = libRepo,
                    libraryAccessRepository = libRepo,
                    mediaGraphReadRepository = libRepo,
                    sectionAccessChecker = accessChecker,
                    featurePolicy = MediaFeaturePolicy(setOf(MiruFeature.MUSIC, MiruFeature.LIVE_TV)),
                )
            enabledService
                .getMediaDetails(admin, "rk-track", archivedOnly = true)
                .shouldBeRight()
                .shouldBeInstanceOf<MediaDetailsResult.Archived>()
            enabledService
                .getMediaDetails(admin, "rk-live", archivedOnly = true)
                .shouldBeRight()
                .shouldBeInstanceOf<MediaDetailsResult.Archived>()
        }
    })
