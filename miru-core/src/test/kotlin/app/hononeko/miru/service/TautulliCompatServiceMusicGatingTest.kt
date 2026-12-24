package app.hononeko.miru.service

import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.persistence.model.GrandparentItemRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.repository.HistoryReadRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.MediaServerRepository
import app.hononeko.miru.persistence.repository.UserRepository
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldNotContain
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk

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
    })
