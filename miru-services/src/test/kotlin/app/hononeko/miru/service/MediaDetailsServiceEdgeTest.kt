package app.hononeko.miru.service

import app.hononeko.miru.adapter.FullMediaServerAdapter
import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.MediaServerCapabilities
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.CanonicalMediaGuidMatchRecord
import app.hononeko.miru.persistence.model.CanonicalMediaGuidTargetRecord
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.LibrarySnapshotRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaPlaySummaryWithRecent
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.ResolvedLibraryAccess
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.repository.HistoryReadRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import app.hononeko.miru.access.MediaSectionAccessChecker

class MediaDetailsServiceEdgeTest :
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

        fun server(
            id: String = "srv-1",
            slug: String = "plex-1",
            name: String = "Plex",
        ) = MediaServerRecord(
            id = id,
            slug = slug,
            name = name,
            serverType = "PLEX",
            machineId = "mach-1",
            baseUrl = "http://plex.local:32400",
            createdAtMs = 1L,
            updatedAtMs = 1L,
        )

        test("resolveMediaByGuid validates guid/mediaType, enforces RBAC, handles empty matches, and maps live vs archived targets") {
            val adapter = mockk<MediaServerAdapter>(relaxed = true)
            val libRepo = mockk<LibraryRepository>(relaxed = true)
            val histRepo = mockk<HistoryReadRepository>(relaxed = true)
            val serverRepo = mockk<MediaServerRepository>(relaxed = true)

            val match =
                CanonicalMediaGuidMatchRecord(
                    entityId = 10L,
                    mediaType = "movie",
                    title = "Dune",
                    year = 2021,
                    isAvailable = true,
                    guids = listOf("tmdb://438631"),
                    targets =
                        listOf(
                            CanonicalMediaGuidTargetRecord("srv-1", "rk-live", "sec-1", true, "/t1.jpg"),
                            CanonicalMediaGuidTargetRecord("srv-2", "rk-arch", "sec-2", false, null),
                        ),
                )
            coEvery { libRepo.findMediaByExternalGuid("tmdb://438631", any(), any()) } returns listOf(match).right()
            coEvery { libRepo.findMediaByExternalGuid("tmdb://999", any(), any()) } returns
                emptyList<CanonicalMediaGuidMatchRecord>().right()
            coEvery { libRepo.findAccessibleLibrariesForMediaUsers(setOf("u-alice")) } returns
                ResolvedLibraryAccess(emptySet(), setOf("srv-1" to "sec-1")).right()
            coEvery { serverRepo.findAll() } returns listOf(server("srv-1"), server("srv-2", slug = " ", name = " ")).right()

            val service = MediaDetailsService(adapter, histRepo, libRepo, mediaServerRepository = serverRepo)

            // Validation errors
            service.resolveMediaByGuid(admin, "not-a-guid", mediaTypeRaw = "bogus").shouldBeLeft()
                .shouldBeInstanceOf<MiruError.ValidationError>()
                .fieldErrors.keys shouldBe setOf("guid", "mediaType")

            // Unlinked non-admin -> empty
            service.resolveMediaByGuid(unlinked, "tmdb://438631").shouldBeRight().matches.shouldBeEmpty()

            // No matches -> empty
            service.resolveMediaByGuid(admin, "tmdb://999").shouldBeRight().matches.shouldBeEmpty()

            // Admin sees both targets (live + archived with null externalUrl & blank server metadata)
            val adminRes = service.resolveMediaByGuid(admin, "tmdb://438631", mediaTypeRaw = "movie").shouldBeRight()
            adminRes.matches shouldHaveSize 1
            adminRes.matches.single().targets shouldHaveSize 2
            adminRes.matches.single().targets[1].externalUrl.shouldBeNull()
            adminRes.matches.single().targets[1].serverName.shouldBeNull()

            // Linked user only sees accessible target (srv-1 / sec-1)
            val userRes = service.resolveMediaByGuid(linked, "tmdb://438631").shouldBeRight()
            userRes.matches.single().targets.map { it.ratingKey } shouldBe listOf("rk-live")
        }

        test("getMediaChildren covers capability conflicts, RBAC, and synced leaf fallback including track mediaType") {
            val adapter = mockk<FullMediaServerAdapter>(relaxed = true)
            every { adapter.capabilities } returns
                MediaServerCapabilities(supportsMediaChildren = false, supportsLibraries = true)
            every { adapter.mediaDetails } returns adapter
            coEvery { adapter.fetchMediaDetails("art-1") } returns
                MediaItemDetails(
                    ratingKey = "art-1",
                    mediaType = MediaType.ARTIST,
                    title = "Bjork",
                    librarySectionId = "sec-music",
                ).right()

            val libRepo = mockk<LibraryRepository>(relaxed = true)
            val histRepo = mockk<HistoryReadRepository>(relaxed = true)
            val serverRepo = mockk<MediaServerRepository>(relaxed = true)
            coEvery { serverRepo.findById("srv-1") } returns server("srv-1").right()
            coEvery { serverRepo.findByIdOrSlug("srv-1") } returns server("srv-1").right()
            coEvery { libRepo.findSection("srv-1", "sec-music") } returns
                LibrarySectionRecord("srv-1", "sec-music", "Music", "artist", 1, updatedAtMs = 1L).right()
            coEvery { libRepo.findSnapshots("srv-1", "sec-music", limit = 1) } returns
                listOf(LibrarySnapshotRecord("snap-1", "srv-1", "sec-music", 1L, 1, 1, 1, 100L, 100L)).right()
            coEvery { libRepo.findCachedChildrenByGrandparent("srv-1", "art-1", "track", any(), any()) } returns
                listOf(
                    MediaItemCacheRecord(
                        serverId = "srv-1",
                        ratingKey = "trk-1",
                        sectionKey = "sec-music",
                        mediaType = "track",
                        title = "Joga",
                        parentTitle = "Homogenic",
                        grandparentTitle = null,
                        grandparentRatingKey = null,
                        addedAtMs = 5_000L,
                        updatedAtMs = 5_000L,
                    ),
                ).right()

            val resolver = ServerAdapterResolver.single(adapter, serverId = "srv-1")
            val service =
                MediaDetailsService(
                    resolver,
                    histRepo,
                    libRepo,
                    mediaServerRepository = serverRepo,
                    featurePolicy = MediaFeaturePolicy.ALL_ENABLED,
                )

            // Invalid ratingKey & unlinked user
            service.getMediaChildren(admin, "bad key!").shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
            service.getMediaChildren(unlinked, "art-1").shouldBeLeft().shouldBeInstanceOf<MiruError.Forbidden>()

            // supportsMediaChildren=false with allLeaves=false -> Conflict advising allLeaves=true
            service.getMediaChildren(admin, "art-1", serverId = "srv-1", allLeaves = false).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()

            // supportsMediaChildren=false with allLeaves=true -> synced leaf fallback maps Track cleanly
            val childrenRes = service.getMediaChildren(admin, "art-1", serverId = "srv-1", allLeaves = true).shouldBeRight()
            childrenRes.children shouldHaveSize 1
            childrenRes.children.single().mediaType shouldBe MediaType.TRACK
            childrenRes.children.single().grandparentTitle shouldBe "Bjork"
            childrenRes.children.single().grandparentRatingKey shouldBe "art-1"

            // supportsMediaChildren=false AND supportsLibraries=false -> Conflict even with allLeaves=true
            val bareAdapter = mockk<MediaServerAdapter>(relaxed = true)
            every { bareAdapter.capabilities } returns
                MediaServerCapabilities(supportsMediaChildren = false, supportsLibraries = false)
            val bareService =
                MediaDetailsService(
                    ServerAdapterResolver.single(bareAdapter, serverId = "srv-1"),
                    histRepo,
                    libRepo,
                    mediaServerRepository = serverRepo,
                )
            bareService.getMediaChildren(admin, "art-1", serverId = "srv-1", allLeaves = true).shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()
        }

        test("returns 409 Conflict for live artist/album/track details, children, and GUID resolve when ENABLE_MUSIC is false") {
            val adapter = mockk<FullMediaServerAdapter>(relaxed = true)
            val libRepo = mockk<LibraryRepository>(relaxed = true)
            val histRepo = mockk<HistoryReadRepository>(relaxed = true)
            val serverRepo = mockk<MediaServerRepository>(relaxed = true)

            every { adapter.capabilities } returns MediaServerCapabilities.FULL
            every { adapter.mediaDetails } returns adapter
            coEvery { serverRepo.findByIdOrSlug("srv-1") } returns server("srv-1").right()
            coEvery { serverRepo.findById("srv-1") } returns server("srv-1").right()
            coEvery { serverRepo.findAll() } returns listOf(server("srv-1")).right()
            coEvery { libRepo.findMediaAvailability(any()) } returns emptyMap<Pair<String?, String>, Boolean>().right()
            coEvery { libRepo.findSectionKeysByRatingKey(any()) } returns emptySet<Pair<String, String>>().right()
            coEvery { libRepo.findSection(any(), any()) } returns (null as LibrarySectionRecord?).right()
            coEvery { histRepo.summarizeAndListRecent(any(), any(), any(), any()) } returns MediaPlaySummaryWithRecent.EMPTY.right()
            coEvery { adapter.fetchMediaDetails("art-1") } returns
                MediaItemDetails(ratingKey = "art-1", mediaType = MediaType.ARTIST, title = "Nujabes", librarySectionId = "3").right()
            coEvery { adapter.fetchMediaDetails("alb-1") } returns
                MediaItemDetails(ratingKey = "alb-1", mediaType = MediaType.ALBUM, title = "Modal Soul", librarySectionId = "3").right()
            coEvery { adapter.fetchMediaDetails("trk-1") } returns
                MediaItemDetails(ratingKey = "trk-1", mediaType = MediaType.TRACK, title = "Feather", librarySectionId = "3").right()
            coEvery { adapter.fetchMediaDetails("mov-1") } returns
                MediaItemDetails(ratingKey = "mov-1", mediaType = MediaType.MOVIE, title = "Dune", librarySectionId = "1").right()
            coEvery { histRepo.findLatestByRatingKey("trk-1", any(), any()) } returns
                PlaybackHistoryRecord(
                    id = "play-1",
                    serverId = "srv-1",
                    userId = "u-1",
                    media =
                        MediaMetadataRecord(
                            ratingKey = "trk-1",
                            mediaType = "track",
                            title = "Feather",
                            parentTitle = "Modal Soul",
                            grandparentTitle = "Nujabes",
                            librarySectionKey = "3",
                            durationMs = 175_000L,
                        ),
                    viewOffsetMs = 175_000L,
                    player = PlayerRecord(playerName = "Plexamp"),
                    streamTech = StreamTechRecord(streamDecision = "direct_play"),
                    startedAtMs = 1_000L,
                    stoppedAtMs = 176_000L,
                    watchedDurationSec = 175,
                    completionPercent = 100.0,
                    isWatched = true,
                ).right()
            coEvery { libRepo.findMediaByExternalGuid("mbid://11111111-1111-1111-1111-111111111111", any(), any()) } returns
                listOf(
                    CanonicalMediaGuidMatchRecord(
                        entityId = 99L,
                        mediaType = "track",
                        title = "Feather",
                        year = 2005,
                        isAvailable = true,
                        guids = listOf("mbid://11111111-1111-1111-1111-111111111111"),
                        targets = listOf(CanonicalMediaGuidTargetRecord("srv-1", "trk-1", "3", true, null)),
                    ),
                ).right()

            val resolver = ServerAdapterResolver.single(adapter, serverId = "srv-1")
            val disabledService =
                MediaDetailsService(
                    adapterResolver = resolver,
                    playbackHistoryRepository = histRepo,
                    libraryRepository = libRepo,
                    mediaServerRepository = serverRepo,
                    featurePolicy = MediaFeaturePolicy(emptySet()),
                )

            // Live artist/album/track details return 409 Conflict
            for (rk in listOf("art-1", "alb-1", "trk-1")) {
                disabledService
                    .getMediaDetails(admin, rk, serverId = "srv-1")
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.Conflict>()
            }
            // Live artist children return 409 Conflict
            disabledService
                .getMediaChildren(admin, "art-1", serverId = "srv-1")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()
            // Explicit music mediaType GUID resolve returns 409 Conflict; untyped filters out music matches
            disabledService
                .resolveMediaByGuid(admin, "mbid://11111111-1111-1111-1111-111111111111", mediaTypeRaw = "track")
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()
            disabledService
                .resolveMediaByGuid(admin, "mbid://11111111-1111-1111-1111-111111111111")
                .shouldBeRight()
                .matches
                .shouldBeEmpty()
            // Archived historical track lookup also returns 409 Conflict when MUSIC is disabled, while live movies continue working
            disabledService
                .getMediaDetails(admin, "trk-1", serverId = "srv-1", archivedOnly = true)
                .shouldBeLeft()
                .shouldBeInstanceOf<MiruError.Conflict>()
            disabledService
                .getMediaDetails(admin, "mov-1", serverId = "srv-1")
                .shouldBeRight()
                .shouldBeInstanceOf<MediaDetailsResult.Live>()
        }

        test("allows non-admin USER without allLibraries to view live details of their own Plex/Jellyfin Live TV play") {
            val adapter = mockk<FullMediaServerAdapter>(relaxed = true)
            val libRepo = mockk<LibraryRepository>(relaxed = true)
            val histRepo = mockk<HistoryReadRepository>(relaxed = true)
            val serverRepo = mockk<MediaServerRepository>(relaxed = true)

            every { adapter.capabilities } returns MediaServerCapabilities.FULL
            every { adapter.mediaDetails } returns adapter
            coEvery { serverRepo.findByIdOrSlug("srv-1") } returns server("srv-1").right()
            coEvery { serverRepo.findById("srv-1") } returns server("srv-1").right()
            coEvery { libRepo.findMediaAvailability(any()) } returns emptyMap<Pair<String?, String>, Boolean>().right()
            coEvery { libRepo.findSectionKeysByRatingKey(any()) } returns emptySet<Pair<String, String>>().right()
            coEvery { histRepo.summarizeAndListRecent(any(), any(), any(), any()) } returns MediaPlaySummaryWithRecent.EMPTY.right()
            coEvery { libRepo.findAccessibleLibrariesForMediaUsers(setOf("u-alice")) } returns
                ResolvedLibraryAccess(emptySet(), setOf("srv-1" to "1")).right()
            coEvery { adapter.fetchMediaDetails("epg-1") } returns
                MediaItemDetails(ratingKey = "epg-1", mediaType = MediaType.LIVE_TV, title = "Evening News", librarySectionId = null)
                    .right()
            coEvery { adapter.fetchMediaDetails("epg-other") } returns
                MediaItemDetails(ratingKey = "epg-other", mediaType = MediaType.LIVE_TV, title = "Other Channel", librarySectionId = null)
                    .right()

            val resolver = ServerAdapterResolver.single(adapter, serverId = "srv-1")
            val checker =
                MediaSectionAccessChecker(
                    libraryRepository = libRepo,
                    adapterResolver = resolver,
                    ownsLiveTvRatingKey = { sid, rk, userIds ->
                        (sid == null || sid == "srv-1") && rk == "epg-1" && "u-alice" in userIds
                    },
                )
            val service =
                MediaDetailsService(
                    adapterResolver = resolver,
                    playbackHistoryRepository = histRepo,
                    libraryRepository = libRepo,
                    sectionAccessChecker = checker,
                    mediaServerRepository = serverRepo,
                    featurePolicy = MediaFeaturePolicy.ALL_ENABLED,
                )

            // Partial-share user sees their own live TV item (both scoped and unscoped)
            val scopedLive = service.getMediaDetails(linked, "epg-1", serverId = "srv-1").shouldBeRight()
            scopedLive.shouldBeInstanceOf<MediaDetailsResult.Live>().title shouldBe "Evening News"
            service.getMediaDetails(linked, "epg-1", serverId = null).shouldBeRight().shouldBeInstanceOf<MediaDetailsResult.Live>()

            // Another Live TV item they don't own stays 403 Forbidden
            service.getMediaDetails(linked, "epg-other", serverId = "srv-1").shouldBeLeft().shouldBeInstanceOf<MiruError.Forbidden>()

            // User with zero VOD library shares still sees their own Live TV item
            coEvery { libRepo.findAccessibleLibrariesForMediaUsers(setOf("u-alice")) } returns ResolvedLibraryAccess.EMPTY.right()
            checker.invalidateCache()
            service.getMediaDetails(linked, "epg-1", serverId = "srv-1").shouldBeRight().shouldBeInstanceOf<MediaDetailsResult.Live>()
        }
    })
