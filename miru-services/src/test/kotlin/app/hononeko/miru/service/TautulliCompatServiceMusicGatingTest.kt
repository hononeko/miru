package app.hononeko.miru.service

import app.hononeko.miru.adapter.FullMediaServerAdapter
import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.adapter.MediaItemDetails
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.GrandparentItemRecord
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.HistoryPage
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.LibrarySectionPlaySummary
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserLibraryAccessRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.HistoryReadRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.UserRepository
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.slot

class TautulliCompatServiceMusicGatingTest :
    FunSpec({
        val plexServer =
            MediaServerRecord(
                id = "srv-plex",
                slug = "home",
                name = "Home Plex",
                serverType = "plex",
                machineId = "mach-plex",
                baseUrl = "http://plex:32400",
                createdAtMs = 1L,
                updatedAtMs = 1L,
            )

        test("omits top_music and popular_music from homeStats without erroring when ENABLE_MUSIC is false") {
            val historyRepo = mockk<HistoryReadRepository>(relaxed = true)
            val userRepo = mockk<UserRepository>(relaxed = true)
            val libRepo = mockk<LibraryRepository>(relaxed = true)
            val serverRepo = mockk<MediaServerRepository>(relaxed = true)

            coEvery { serverRepo.findByIdOrSlug("home") } returns plexServer.right()
            coEvery { libRepo.findGrandparents("srv-plex") } returns emptyList<GrandparentItemRecord>().right()
            coEvery { historyRepo.forEachMediaPlay(any(), any(), any(), any(), any()) } returns Unit.right()

            val disabledSvc =
                TautulliCompatService(
                    playbackHistoryRepository = historyRepo,
                    userRepository = userRepo,
                    libraryRepository = libRepo,
                    mediaServerRepository = serverRepo,
                    featurePolicy = MediaFeaturePolicy(emptySet()),
                )

            // Default home stats cleanly omit top_music and popular_music while keeping movies, TV, and users
            val allStats = disabledSvc.homeStats("home", TautulliHomeStatsQuery()).shouldBeRight()
            allStats.map { it.stat } shouldContainExactly
                listOf(
                    TautulliStat.TOP_MOVIES,
                    TautulliStat.POPULAR_MOVIES,
                    TautulliStat.TOP_TV,
                    TautulliStat.POPULAR_TV,
                    TautulliStat.TOP_USERS,
                )
            allStats.map { it.stat } shouldNotContain TautulliStat.TOP_MUSIC
            allStats.map { it.stat } shouldNotContain TautulliStat.POPULAR_MUSIC

            // Requesting ONLY music stats returns empty list cleanly without 409 or DB scan
            val onlyMusic =
                disabledSvc
                    .homeStats("home", TautulliHomeStatsQuery(stats = listOf(TautulliStat.TOP_MUSIC, TautulliStat.POPULAR_MUSIC)))
                    .shouldBeRight()
            onlyMusic.shouldBeEmpty()
            coVerify(exactly = 1) { historyRepo.forEachMediaPlay(any(), any(), any(), any(), any()) }

            // Re-enabling ENABLE_MUSIC includes top_music and popular_music again
            val enabledSvc =
                TautulliCompatService(
                    playbackHistoryRepository = historyRepo,
                    userRepository = userRepo,
                    libraryRepository = libRepo,
                    mediaServerRepository = serverRepo,
                    featurePolicy = MediaFeaturePolicy(setOf(MiruFeature.MUSIC)),
                )
            val enabledStats =
                enabledSvc
                    .homeStats("home", TautulliHomeStatsQuery(stats = listOf(TautulliStat.TOP_MOVIES, TautulliStat.TOP_MUSIC)))
                    .shouldBeRight()
            enabledStats.map { it.stat } shouldContainExactly listOf(TautulliStat.TOP_MOVIES, TautulliStat.TOP_MUSIC)
        }

        test("omits track mediaType from TOP_USERS and filters preserved artist sections and gated metadata/children") {
            val historyRepo = mockk<HistoryReadRepository>(relaxed = true)
            val userRepo = mockk<UserRepository>(relaxed = true)
            val libRepo = mockk<LibraryRepository>(relaxed = true)
            val serverRepo = mockk<MediaServerRepository>(relaxed = true)
            val adapter = mockk<FullMediaServerAdapter>(relaxed = true)
            every { adapter.mediaDetails } returns adapter

            val movies = LibrarySectionRecord("srv-plex", "1", "Movies", "movie", 10, updatedAtMs = 1L)
            val music = LibrarySectionRecord("srv-plex", "3", "Music", "artist", 50, updatedAtMs = 1L)
            val alice = UserRecord("u-1", "srv-plex", "ext-1", "alice", "Alice", createdAtMs = 1L, updatedAtMs = 1L)
            val bob = UserRecord("u-2", "srv-plex", "ext-2", "bob", "Bob", createdAtMs = 1L, updatedAtMs = 1L)

            val capturedMediaTypes = mutableListOf<Set<String>>()
            coEvery { serverRepo.findByIdOrSlug("home") } returns plexServer.right()
            coEvery { libRepo.findGrandparents("srv-plex") } returns emptyList<GrandparentItemRecord>().right()
            coEvery { libRepo.findSectionsByServer("srv-plex") } returns listOf(movies, music).right()
            coEvery { libRepo.findSectionsByServerIncludingExcluded("srv-plex") } returns listOf(movies, music).right()
            coEvery { historyRepo.summarizeByLibrarySection("srv-plex") } returns
                emptyMap<String, LibrarySectionPlaySummary>().right()
            coEvery { userRepo.findByServer("srv-plex") } returns listOf(alice, bob).right()
            coEvery { userRepo.findByIds(any()) } returns listOf(alice, bob).right()
            coEvery { libRepo.findUserLibraryAccessByServer("srv-plex") } returns
                listOf(
                    UserLibraryAccessRecord("srv-plex", "ext-1", allLibraries = true, sectionKeys = emptySet(), updatedAtMs = 1L),
                    UserLibraryAccessRecord("srv-plex", "ext-2", allLibraries = false, sectionKeys = setOf("1", "3"), updatedAtMs = 1L),
                ).right()
            val typesSlot = slot<Set<String>>()
            coEvery { historyRepo.forEachMediaPlay(any(), capture(typesSlot), any(), any(), any()) } answers {
                capturedMediaTypes += typesSlot.captured
                Unit.right()
            }
            coEvery { adapter.fetchMediaDetails("rk-track") } returns
                MediaItemDetails("rk-track", MediaType.TRACK, "Feather").right()
            coEvery { adapter.fetchMediaDetails("rk-live") } returns
                MediaItemDetails("rk-live", MediaType.LIVE_TV, "News").right()
            coEvery { adapter.fetchMediaDetails("rk-movie") } returns
                MediaItemDetails("rk-movie", MediaType.MOVIE, "Dune").right()
            coEvery { adapter.fetchMediaChildren("rk-artist") } returns
                listOf(MediaItemDetails("rk-alb", MediaType.ALBUM, "Modal Soul")).right()
            coEvery { adapter.fetchMediaChildren("rk-mixed") } returns
                listOf(
                    MediaItemDetails("rk-ep", MediaType.EPISODE, "Pilot"),
                    MediaItemDetails("rk-trk", MediaType.TRACK, "Bonus Track"),
                ).right()

            val resolver = ServerAdapterResolver.single(adapter, serverId = "srv-plex")
            val disabledSvc =
                TautulliCompatService(
                    playbackHistoryRepository = historyRepo,
                    userRepository = userRepo,
                    libraryRepository = libRepo,
                    mediaServerRepository = serverRepo,
                    adapterResolver = resolver,
                    featurePolicy = MediaFeaturePolicy(emptySet()),
                )

            // TOP_USERS omits "track" when ENABLE_MUSIC=false
            disabledSvc.homeStats("home", TautulliHomeStatsQuery(stats = listOf(TautulliStat.TOP_USERS))).shouldBeRight()
            capturedMediaTypes.last() shouldNotContain "track"
            capturedMediaTypes.last() shouldContain "movie"

            // libraries and librariesTable omit preserved artist sections
            disabledSvc.libraries("home").shouldBeRight().map { it.sectionKey } shouldContainExactly listOf("1")
            val table = disabledSvc.librariesTable("home", TautulliLibrariesTableQuery()).shouldBeRight()
            table.rows.map { it.section.sectionKey } shouldContainExactly listOf("1")
            table.totalCount shouldBe 1

            // users omits artist sections from both allLibraries and explicit sectionKeys
            val users = disabledSvc.users("home").shouldBeRight().associateBy { it.user.id }
            users.getValue("u-1").sharedLibraries shouldContainExactly listOf("1")
            users.getValue("u-2").sharedLibraries shouldContainExactly listOf("1")

            // metadata & children reject disabled music/live_tv types and filter mixed children
            disabledSvc.metadata("home", "rk-track").shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
            disabledSvc.metadata("home", "rk-live").shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
            disabledSvc.metadata("home", "rk-movie").shouldBeRight().title shouldBe "Dune"
            disabledSvc.children("home", "rk-artist").shouldBeLeft().shouldBeInstanceOf<MiruError.Conflict>()
            disabledSvc.children("home", "rk-mixed").shouldBeRight().map { it.ratingKey } shouldContainExactly listOf("rk-ep")

            // When ENABLE_MUSIC=true, TOP_USERS includes "track" and music sections/metadata succeed
            val musicEnabledSvc =
                TautulliCompatService(
                    playbackHistoryRepository = historyRepo,
                    userRepository = userRepo,
                    libraryRepository = libRepo,
                    mediaServerRepository = serverRepo,
                    adapterResolver = resolver,
                    featurePolicy = MediaFeaturePolicy(setOf(MiruFeature.MUSIC)),
                )
            musicEnabledSvc.homeStats("home", TautulliHomeStatsQuery(stats = listOf(TautulliStat.TOP_USERS))).shouldBeRight()
            capturedMediaTypes.last() shouldContain "track"
            musicEnabledSvc.libraries("home").shouldBeRight().map { it.sectionKey } shouldContainExactly listOf("1", "3")
            musicEnabledSvc.metadata("home", "rk-track").shouldBeRight().title shouldBe "Feather"
        }

        test("history and userWatchTimeStats exclude disabled music and live_tv plays") {
            val historyRepo = mockk<HistoryReadRepository>(relaxed = true)
            val userRepo = mockk<UserRepository>(relaxed = true)
            val libRepo = mockk<LibraryRepository>(relaxed = true)
            val serverRepo = mockk<MediaServerRepository>(relaxed = true)

            coEvery { serverRepo.findByIdOrSlug("home") } returns plexServer.right()
            val alice = UserRecord("u-1", "srv-plex", "ext-1", "alice", "Alice", createdAtMs = 1L, updatedAtMs = 1L)
            coEvery { userRepo.findByIds(any()) } returns listOf(alice).right()
            coEvery { userRepo.findByServer("srv-plex") } returns listOf(alice).right()
            coEvery { userRepo.findByExternalId("srv-plex", "ext-1") } returns alice.right()
            coEvery { libRepo.findGrandparentKeys("srv-plex", any()) } returns emptyMap<String, String>().right()

            val moviePlay =
                PlaybackHistoryRecord(
                    id = "h-mov",
                    serverId = "srv-plex",
                    userId = "u-1",
                    media = MediaMetadataRecord(ratingKey = "rk-mov", mediaType = "movie", title = "Dune", durationMs = 7_200_000L),
                    viewOffsetMs = 7_000_000L,
                    watchedDurationSec = 7_000,
                    completionPercent = 97.0,
                    isWatched = true,
                    streamTech = StreamTechRecord(streamDecision = "direct_play"),
                    player = PlayerRecord(playerName = "Web"),
                    startedAtMs = 10_000L,
                    stoppedAtMs = 17_000L,
                )
            val trackPlay =
                moviePlay.copy(
                    id = "h-trk",
                    media = MediaMetadataRecord(ratingKey = "rk-trk", mediaType = "track", title = "Feather", durationMs = 200_000L),
                )
            val livePlay =
                moviePlay.copy(
                    id = "h-live",
                    media = MediaMetadataRecord(ratingKey = "rk-live", mediaType = "live_tv", title = "News", durationMs = 1_800_000L),
                )
            val allPlays = listOf(moviePlay, trackPlay, livePlay)

            coEvery { historyRepo.query(any()) } answers {
                val filter = firstArg<HistoryFilter>()
                val filtered =
                    allPlays.filter { rec ->
                        val typeOk = filter.mediaType == null || rec.media.mediaType == filter.mediaType
                        val allowedOk = filter.mediaTypes == null || rec.media.mediaType in filter.mediaTypes!!
                        typeOk && allowedOk
                    }
                HistoryPage(
                    items = if (filter.limit == 0) emptyList() else filtered,
                    totalCount = filtered.size.toLong(),
                    limit = filter.limit,
                    offset = filter.offset,
                ).right()
            }

            val watchTypes = mutableListOf<Set<String>>()
            val watchTypesSlot = slot<Set<String>>()
            coEvery {
                historyRepo.forEachWatchTimePlay(any(), any(), any(), any(), capture(watchTypesSlot), any())
            } answers {
                watchTypes += watchTypesSlot.captured
                Unit.right()
            }

            val disabledSvc =
                TautulliCompatService(
                    playbackHistoryRepository = historyRepo,
                    userRepository = userRepo,
                    libraryRepository = libRepo,
                    mediaServerRepository = serverRepo,
                    featurePolicy = MediaFeaturePolicy(emptySet()),
                )

            // Unfiltered history excludes track and live_tv from both items and total
            val page = disabledSvc.history("home", TautulliHistoryQuery()).shouldBeRight()
            page.rows.map { it.play.id } shouldContainExactly listOf("h-mov")
            page.filteredCount shouldBe 1L
            page.totalCount shouldBe 1L

            // Explicitly requesting disabled media_type=track returns empty cleanly
            val trackPage = disabledSvc.history("home", TautulliHistoryQuery(mediaTypes = setOf("track"))).shouldBeRight()
            trackPage.rows.shouldBeEmpty()
            trackPage.filteredCount shouldBe 0L

            // userWatchTimeStats omits "track" when MUSIC is disabled
            disabledSvc.userWatchTimeStats("home", externalUserId = "ext-1").shouldBeRight()
            watchTypes.last() shouldNotContain "track"
            watchTypes.last() shouldContain "movie"
        }
    })
