package app.hononeko.miru.analytics.service

import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.analytics.persistence.AnalyticsQueryRepository
import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.persistence.model.DailyDimensionStatsRollup
import app.hononeko.miru.persistence.model.DailyPlaybackStatsRollup
import app.hononeko.miru.persistence.model.RewatchedMediaRollupCandidate
import app.hononeko.miru.persistence.model.TopMediaStatsRollup
import app.hononeko.miru.persistence.model.TopMusicStatsRollup
import app.hononeko.miru.persistence.model.TopTrackRollupCandidate
import app.hononeko.miru.persistence.repository.UserRepository
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk

class WrappedStatsServiceMusicGatingTest :
    FunSpec({
        val admin =
            MiruPrincipal(
                accountId = "acc-admin",
                username = "admin",
                role = MiruRole.ADMIN,
                authSource = AuthSource.SESSION_COOKIE,
            )

        test("skips aggregateTopMusicStats and zeroes music fields when ENABLE_MUSIC is false, and includes them when enabled") {
            val analyticsRepo = mockk<AnalyticsQueryRepository>(relaxed = true)
            val userRepo = mockk<UserRepository>(relaxed = true)

            coEvery { analyticsRepo.aggregateDailyPlaybackStats(any(), any(), any(), any(), any(), any()) } returns
                DailyPlaybackStatsRollup(decisions = emptyList(), dailyBuckets = emptyList()).right()
            coEvery { analyticsRepo.aggregateDailyDimensionStats(any(), any(), any(), any(), any(), any()) } returns
                DailyDimensionStatsRollup(platforms = emptyMap(), clients = emptyMap(), libraries = emptyMap()).right()
            coEvery {
                analyticsRepo.aggregateTopMediaStats(any(), any(), any(), any(), any(), any(), any(), any(), any())
            } returns TopMediaStatsRollup(0, 0, emptyList(), emptyList()).right()
            coEvery { analyticsRepo.aggregateMostRewatched(any(), any(), any(), any(), any(), any()) } returns
                emptyList<RewatchedMediaRollupCandidate>().right()
            coEvery { analyticsRepo.aggregateTopMusicStats(any(), any(), any(), any(), any()) } returns
                TopMusicStatsRollup(
                    totalPlays = 15L,
                    totalListenDurationSec = 3_000L,
                    uniqueTracksCount = 4,
                    topTracks =
                        listOf(
                            TopTrackRollupCandidate(
                                ratingKey = "trk-1",
                                title = "Feather",
                                artist = "Nujabes",
                                album = "Modal Soul",
                                playCount = 7L,
                                listenDurationSec = 1_260L,
                                thumbPath = null,
                                serverId = "srv-1",
                            ),
                        ),
                ).right()

            val disabledSvc =
                WrappedStatsService(
                    analyticsQueryRepository = analyticsRepo,
                    userRepository = userRepo,
                    featurePolicy = MediaFeaturePolicy(emptySet()),
                )
            val disabledStats = disabledSvc.getWrappedStats(admin, yearRaw = "2026").shouldBeRight()
            disabledStats.uniqueTracksCount shouldBe 0
            disabledStats.totalMusicPlays shouldBe 0L
            disabledStats.totalListenDurationSec shouldBe 0L
            disabledStats.topTracks.shouldBeEmpty()
            coVerify(exactly = 0) { analyticsRepo.aggregateTopMusicStats(any(), any(), any(), any(), any()) }

            val enabledSvc =
                WrappedStatsService(
                    analyticsQueryRepository = analyticsRepo,
                    userRepository = userRepo,
                    featurePolicy = MediaFeaturePolicy(setOf(MiruFeature.MUSIC)),
                )
            val enabledStats = enabledSvc.getWrappedStats(admin, yearRaw = "2026").shouldBeRight()
            enabledStats.uniqueTracksCount shouldBe 4
            enabledStats.totalMusicPlays shouldBe 15L
            enabledStats.totalListenDurationSec shouldBe 3_000L
            enabledStats.topTracks shouldHaveSize 1
            coVerify(exactly = 1) { analyticsRepo.aggregateTopMusicStats(any(), any(), any(), any(), any()) }
        }
    })
