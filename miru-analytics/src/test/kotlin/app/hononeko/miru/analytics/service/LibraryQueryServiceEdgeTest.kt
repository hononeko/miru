package app.hononeko.miru.analytics.service

import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.analytics.cache.StatsHttpResponse
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.domain.TenantScope
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.BundledLibrarySummaryRecord
import app.hononeko.miru.persistence.model.BundledRecentMediaItemRecord
import app.hononeko.miru.persistence.model.BundledStaleMediaReportRecord
import app.hononeko.miru.persistence.model.LibraryBundleMemberRecord
import app.hononeko.miru.persistence.model.LibraryBundleRecord
import app.hononeko.miru.persistence.model.LibrarySectionPlaySummary
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.ResolvedLibraryAccess
import app.hononeko.miru.persistence.model.StorageRoiBucketRecord
import app.hononeko.miru.persistence.repository.HistoryReadRepository
import app.hononeko.miru.persistence.repository.LibraryBundleRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger

class LibraryQueryServiceEdgeTest :
    FunSpec({
        val admin = MiruPrincipal(accountId = "acc-1", username = "admin", role = MiruRole.ADMIN, authSource = AuthSource.SESSION_COOKIE)
        val unlinked =
            MiruPrincipal(
                accountId = "acc-2",
                username = "u",
                role = MiruRole.USER,
                linkedMediaUserIds = emptySet(),
                authSource = AuthSource.SESSION_COOKIE,
            )
        val linked =
            MiruPrincipal(
                accountId = "acc-3",
                username = "alice",
                role = MiruRole.USER,
                linkedMediaUserIds = setOf("u-alice"),
                authSource = AuthSource.SESSION_COOKIE,
            )

        fun section(
            serverId: String,
            key: String,
            type: String = "movie",
        ) = LibrarySectionRecord(
            serverId = serverId,
            sectionKey = key,
            title = "Movies $serverId",
            sectionType = type,
            itemCount = 10,
            updatedAtMs = 1_000L,
        )

        fun bundle() =
            LibraryBundleRecord(
                id = "b-1",
                name = "All Movies",
                sectionType = "movie",
                members =
                    listOf(
                        LibraryBundleMemberRecord("b-1", "srv-1", "1", 1L),
                        LibraryBundleMemberRecord("b-1", "srv-2", "2", 1L),
                    ),
                createdAtMs = 1L,
                updatedAtMs = 1L,
            )

        fun server(
            id: String,
            name: String = "Plex $id",
        ) = MediaServerRecord(
            id = id,
            slug = id,
            name = name,
            serverType = "PLEX",
            machineId = "m-$id",
            baseUrl = "http://plex.local:32400",
            createdAtMs = 1L,
            updatedAtMs = 1L,
        )

        test("listLibrariesWithBundles aggregates bundle playStats, validates getBundleRecent limits, and enforces bundle RBAC") {
            val libRepo = mockk<LibraryRepository>(relaxed = true)
            val bundleRepo = mockk<LibraryBundleRepository>(relaxed = true)
            val historyRepo = mockk<HistoryReadRepository>(relaxed = true)
            val serverRepo = mockk<MediaServerRepository>(relaxed = true)

            val s1 = section("srv-1", "1")
            val s2 = section("srv-2", "2")
            coEvery { libRepo.findAllSections() } returns listOf(s1, s2).right()
            coEvery { libRepo.findAccessibleLibrariesForMediaUsers(setOf("u-alice")) } returns
                ResolvedLibraryAccess(emptySet(), setOf("srv-1" to "1")).right()
            coEvery { bundleRepo.findAll() } returns listOf(bundle()).right()
            coEvery { bundleRepo.findById("b-1") } returns bundle().right()
            coEvery { bundleRepo.findById("missing") } returns (null as LibraryBundleRecord?).right()
            coEvery { serverRepo.findAll() } returns listOf(server("srv-1"), server("srv-2")).right()
            coEvery { serverRepo.findById("srv-1") } returns server("srv-1").right()
            coEvery { serverRepo.findByIdOrSlug("srv-1") } returns server("srv-1").right()
            coEvery { libRepo.summarizeBundledCatalog(any()) } returns
                mapOf("b-1" to BundledLibrarySummaryRecord("b-1", 20, 0, 20, 1_000L, 100L, 0)).right()
            coEvery { libRepo.findBundledRecentlyAdded(any(), any(), any()) } returns emptyList<BundledRecentMediaItemRecord>().right()
            coEvery { historyRepo.summarizeByLibrarySections(TenantScope.AllUsers, any()) } returns
                mapOf(
                    ("srv-1" to "1") to LibrarySectionPlaySummary("1", 5L, 500L, 1_000L, "rk-1", "episode", "Pilot", "Show X"),
                    ("srv-2" to "2") to LibrarySectionPlaySummary("2", 3L, 200L, 2_000L, "rk-2", "movie", "Dune", "  "),
                ).right()

            val service =
                LibraryQueryService(
                    libraryRepository = libRepo,
                    mediaServerRepository = serverRepo,
                    libraryBundleRepository = bundleRepo,
                    historyReadRepository = historyRepo,
                )

            val withStats = service.listLibrariesWithBundles(admin, includeStats = true).shouldBeRight()
            withStats.bundles shouldHaveSize 1
            val stats = withStats.bundles.single().playStats!!
            stats.totalPlays shouldBe 8L
            stats.totalWatchDurationSec shouldBe 700L
            stats.lastPlayedAtMs shouldBe 2_000L
            stats.lastPlayedTitle shouldBe "Dune"
            withStats.playStatsBySection["srv-1" to "1"]?.lastPlayedTitle shouldBe "Show X - Pilot"

            // getBundleRecent validation + success
            service.getBundleRecent(admin, "b-1", limit = 0).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            service.getBundleRecent(admin, "b-1", limit = 9999).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            service.getBundleRecent(admin, "b-1", limit = 5).shouldBeRight()

            // resolveAccessibleActiveBundle errors: blank id, unknown id, unlinked user, <2 active members for user vs admin
            service.getBundleDetail(admin, "  ").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            service.getBundleDetail(admin, "missing").shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
            service.getBundleDetail(unlinked, "b-1").shouldBeLeft().shouldBeInstanceOf<MiruError.Forbidden>()
            service.getBundleDetail(linked, "b-1").shouldBeLeft().shouldBeInstanceOf<MiruError.Forbidden>()

            // No bundle repo configured -> NotFound
            val noBundleSvc = LibraryQueryService(libraryRepository = libRepo)
            noBundleSvc.getBundleDetail(admin, "b-1").shouldBeLeft().shouldBeInstanceOf<MiruError.NotFound>()
        }

        test("covers stale media parameter validation/sorts and Storage ROI resolution tiers with and without cache") {
            val libRepo = mockk<LibraryRepository>(relaxed = true)
            val bundleRepo = mockk<LibraryBundleRepository>(relaxed = true)
            val serverRepo = mockk<MediaServerRepository>(relaxed = true)
            val s1 = section("srv-1", "1")
            val s2 = section("srv-2", "2")
            coEvery { libRepo.findAllSections() } returns listOf(s1, s2).right()
            coEvery { libRepo.findSectionsByKey("1") } returns listOf(s1).right()
            coEvery { libRepo.findSection("srv-1", "1") } returns s1.right()
            coEvery { bundleRepo.findById("b-1") } returns bundle().right()
            coEvery { serverRepo.findAll() } returns listOf(server("srv-1"), server("srv-2")).right()
            coEvery { serverRepo.findById("srv-1") } returns server("srv-1").right()
            coEvery { serverRepo.findByIdOrSlug("srv-1") } returns server("srv-1").right()
            coEvery { libRepo.findBundledStaleMedia(any(), any(), any(), any(), any()) } returns
                BundledStaleMediaReportRecord(emptyList(), 0, 0L, 0).right()
            coEvery { libRepo.summarizeStorageRoi(any(), any(), any()) } returns
                listOf(
                    StorageRoiBucketRecord("srv-1", "1", "uhd", 1, 1000, 500, 500, 0, 0, 2, 100, 1, 0),
                    StorageRoiBucketRecord("srv-1", "1", "8k", 1, 1000, 500, 500, 0, 0, 1, 50, 0, 0),
                    StorageRoiBucketRecord("srv-1", "1", "1080", 1, 500, 250, 250, 0, 0, 1, 50, 0, 0),
                    StorageRoiBucketRecord("srv-1", "1", "720", 1, 300, 150, 150, 0, 0, 1, 30, 0, 0),
                    StorageRoiBucketRecord("srv-1", "1", "576", 1, 200, 100, 100, 0, 0, 0, 0, 0, 0),
                    StorageRoiBucketRecord("srv-1", "1", "480", 1, 100, 0, 0, 100, 0, 0, 0, 0, 0),
                    StorageRoiBucketRecord("srv-1", "1", "sd", 0, 0, 0, 0, 0, 0, 0, 0, 0, 0),
                    StorageRoiBucketRecord("srv-1", "1", null, 1, 50, 0, 0, 50, 0, 0, 0, 0, 0),
                ).right()

            val noCacheSvc =
                LibraryQueryService(
                    libraryRepository = libRepo,
                    mediaServerRepository = serverRepo,
                    libraryBundleRepository = bundleRepo,
                )

            // Invalid stale params accumulate all field errors
            noCacheSvc
                .getBundleStaleMedia(admin, "b-1", unwatchedDays = -5, sortRaw = "bogus", limit = 0, offset = -1)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
                .fieldErrors.keys shouldBe setOf("unwatchedDays", "limit", "offset", "sort")

            // Exercise all stale sort aliases + neverPlayedOnly
            for (sortRaw in listOf(null, "size_desc", "size_asc", "age_desc", "oldest", "added_asc", "age_asc", "newest", "added_desc")) {
                noCacheSvc.getBundleStaleMedia(admin, "b-1", unwatchedDays = 0, sortRaw = sortRaw).shouldBeRight()
            }

            // Section Storage ROI without cache + with cache + invalid sectionId / range
            val roi = noCacheSvc.getSectionStorageRoi(admin, "1", serverId = "srv-1", rangeRaw = "all").shouldBeRight()
            roi.qualityTiers.map { it.tier }.toSet().containsAll(setOf("4K", "1080p", "720p", "SD")) shouldBe true
            noCacheSvc.getSectionStorageRoiEncoded(admin, "1", serverId = "srv-1", rangeRaw = "30d").shouldBeRight()
            noCacheSvc.getSectionStorageRoi(admin, "  ", serverId = "srv-1").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            noCacheSvc.getSectionStorageRoi(admin, "1", serverId = "srv-1", rangeRaw = "bad").shouldBeLeft()

            val cache = StatsResultCache()
            val cachedSvc =
                LibraryQueryService(
                    libraryRepository = libRepo,
                    mediaServerRepository = serverRepo,
                    statsCache = cache,
                    libraryBundleRepository = bundleRepo,
                )
            cachedSvc.getSectionStorageRoi(admin, "1", serverId = "srv-1", rangeRaw = "90d").shouldBeRight()
            cachedSvc.getSectionStorageRoiEncoded(admin, "1", serverId = "srv-1", rangeRaw = "90d").shouldBeRight()
            cache.close()
        }

        test("hides artist sections and music bundles when ENABLE_MUSIC is false and restores them when enabled") {
            val libRepo = mockk<LibraryRepository>(relaxed = true)
            val bundleRepo = mockk<LibraryBundleRepository>(relaxed = true)
            val serverRepo = mockk<MediaServerRepository>(relaxed = true)

            val movies1 = section("srv-1", "1", type = "movie")
            val music1 = section("srv-1", "3", type = "artist")
            val music2 = section("srv-2", "4", type = "artist")
            val musicBundle =
                LibraryBundleRecord(
                    id = "b-music",
                    name = "Music",
                    sectionType = "artist",
                    members =
                        listOf(
                            LibraryBundleMemberRecord("b-music", "srv-1", "3", 1L),
                            LibraryBundleMemberRecord("b-music", "srv-2", "4", 1L),
                        ),
                    createdAtMs = 1L,
                    updatedAtMs = 1L,
                )

            coEvery { libRepo.findAllSections() } returns listOf(movies1, music1, music2).right()
            coEvery { libRepo.findSectionsByServer("srv-1") } returns listOf(movies1, music1).right()
            coEvery { libRepo.findSection("srv-1", "3") } returns music1.right()
            coEvery { libRepo.findSectionsByKey("3") } returns listOf(music1).right()
            coEvery { bundleRepo.findAll() } returns listOf(musicBundle).right()
            coEvery { bundleRepo.findById("b-music") } returns musicBundle.right()
            coEvery { serverRepo.findAll() } returns listOf(server("srv-1"), server("srv-2")).right()
            coEvery { serverRepo.findByIdOrSlug("srv-1") } returns server("srv-1").right()
            coEvery { libRepo.summarizeBundledCatalog(any()) } returns
                mapOf("b-music" to BundledLibrarySummaryRecord("b-music", 10, 5, 100, 1_000L, 100L, 0)).right()

            val disabledSvc =
                LibraryQueryService(
                    libraryRepository = libRepo,
                    mediaServerRepository = serverRepo,
                    libraryBundleRepository = bundleRepo,
                    featurePolicy = MediaFeaturePolicy(emptySet()),
                )

            disabledSvc.listLibraries(admin).shouldBeRight().map { it.sectionKey } shouldBe listOf("1")
            disabledSvc.listLibraries(admin, serverId = "srv-1").shouldBeRight().map { it.sectionKey } shouldBe listOf("1")
            val listedDisabled = disabledSvc.listLibrariesWithBundles(admin).shouldBeRight()
            listedDisabled.sections.map { it.sectionKey } shouldBe listOf("1")
            listedDisabled.bundles shouldHaveSize 0
            disabledSvc.getLibrarySection(admin, "3", serverId = "srv-1").shouldBeLeft()
                .shouldBeInstanceOf<MiruError.NotFound>()
            disabledSvc.getBundleDetail(admin, "b-music").shouldBeLeft()
                .shouldBeInstanceOf<MiruError.NotFound>()

            val enabledSvc =
                LibraryQueryService(
                    libraryRepository = libRepo,
                    mediaServerRepository = serverRepo,
                    libraryBundleRepository = bundleRepo,
                    featurePolicy = MediaFeaturePolicy(setOf(MiruFeature.MUSIC)),
                )
            val listedEnabled = enabledSvc.listLibrariesWithBundles(admin).shouldBeRight()
            listedEnabled.sections.map { it.sectionKey } shouldBe listOf("1", "3", "4")
            listedEnabled.bundles.map { it.id } shouldBe listOf("b-music")
            enabledSvc.getLibrarySection(admin, "3", serverId = "srv-1").shouldBeRight().sectionType shouldBe "artist"
        }

        test("coalesces concurrent Storage ROI calls on standby follower cache without persisting entries") {
            val libRepo = mockk<LibraryRepository>(relaxed = true)
            val serverRepo = mockk<MediaServerRepository>(relaxed = true)
            val s1 = section("srv-1", "1")
            val computes = AtomicInteger(0)
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()

            coEvery { libRepo.findSection("srv-1", "1") } returns s1.right()
            coEvery { serverRepo.findAll() } returns listOf(server("srv-1")).right()
            coEvery { serverRepo.findByIdOrSlug("srv-1") } returns server("srv-1").right()
            coEvery { serverRepo.findById("srv-1") } returns server("srv-1").right()
            coEvery { libRepo.summarizeStorageRoi(any(), any(), any()) } coAnswers {
                computes.incrementAndGet()
                started.complete(Unit)
                gate.await()
                listOf(StorageRoiBucketRecord("srv-1", "1", "1080", 1, 500, 250, 250, 0, 0, 1, 50, 0, 0)).right()
            }

            val followerCache = StatsResultCache(isCacheActive = { false })
            try {
                val service =
                    LibraryQueryService(
                        libraryRepository = libRepo,
                        mediaServerRepository = serverRepo,
                        statsCache = followerCache,
                    )
                val results =
                    coroutineScope {
                        val deferreds =
                            (1..6).map {
                                async(Dispatchers.Default) {
                                    service.getSectionStorageRoiEncoded(admin, "1", serverId = "srv-1", rangeRaw = "90d")
                                }
                            }
                        withTimeout(5_000L) { started.await() }
                        delay(50L)
                        gate.complete(Unit)
                        deferreds.awaitAll()
                    }
                computes.get() shouldBe 1
                followerCache.entryCount() shouldBe 0
                results.forEach { res ->
                    res.shouldBeRight().shouldBeInstanceOf<StatsHttpResponse.Direct<*>>()
                }
            } finally {
                followerCache.close()
            }
        }
    })
