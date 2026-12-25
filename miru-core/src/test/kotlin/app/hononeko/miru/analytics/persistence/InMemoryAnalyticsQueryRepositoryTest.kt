package app.hononeko.miru.analytics.persistence

import app.hononeko.miru.persistence.model.PlaybackHistoryStatsRow
import app.hononeko.miru.persistence.model.TopMediaSortMetric
import app.hononeko.miru.persistence.model.TopStatsEntity
import app.hononeko.miru.persistence.model.TopStatsQuery
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe

class InMemoryAnalyticsQueryRepositoryTest :
    FunSpec({
        fun sampleRow(
            userId: String = "user-1",
            mediaType: String = "movie",
            title: String = "Dune",
            ratingKey: String = "rk-dune",
            grandparentTitle: String? = null,
            parentTitle: String? = null,
            watchedDurationSec: Int = 3_600,
            isWatched: Boolean = true,
            decision: String = "direct_play",
            hwTranscode: Boolean = false,
            stoppedAtMs: Long = 1_700_000_000_000L,
        ): PlaybackHistoryStatsRow =
            PlaybackHistoryStatsRow(
                userId = userId,
                mediaType = mediaType,
                ratingKey = ratingKey,
                title = title,
                parentTitle = parentTitle,
                grandparentTitle = grandparentTitle,
                thumbPath = "/thumb/$ratingKey",
                librarySectionKey = "1",
                watchedDurationSec = watchedDurationSec,
                streamDecision = decision,
                hwTranscode = hwTranscode,
                playerPlatform = "tvOS",
                playerProduct = "Plex for Apple TV",
                stoppedAtMs = stoppedAtMs,
                completionPercent = if (isWatched) 95.0 else 40.0,
                isWatched = isWatched,
                playerName = "Apple TV",
                startedAtMs = stoppedAtMs - watchedDurationSec * 1_000L,
                durationMs = 7_200_000L,
                year = 2021,
                serverId = "srv-1",
            )

        test("computes daily playback, hourly buckets, top media, rewatch, music, and top-stats in memory") {
            val rows =
                listOf(
                    sampleRow(title = "Dune", ratingKey = "rk-1", watchedDurationSec = 7_200, stoppedAtMs = 1_700_000_000_000L),
                    sampleRow(
                        title = "Dune",
                        ratingKey = "rk-1",
                        watchedDurationSec = 7_200,
                        decision = "transcode",
                        hwTranscode = true,
                        stoppedAtMs = 1_700_086_400_000L,
                    ),
                    sampleRow(
                        userId = "user-2",
                        mediaType = "episode",
                        title = "Pilot",
                        ratingKey = "rk-ep-1",
                        grandparentTitle = "Severance",
                        watchedDurationSec = 2_400,
                        stoppedAtMs = 1_700_086_400_000L,
                    ),
                    sampleRow(
                        mediaType = "track",
                        title = "Time",
                        ratingKey = "rk-trk-1",
                        grandparentTitle = "Hans Zimmer",
                        parentTitle = "Inception OST",
                        watchedDurationSec = 275,
                        stoppedAtMs = 1_700_086_500_000L,
                    ),
                )
            val repo = InMemoryAnalyticsQueryRepository(rows)

            val daily = repo.aggregateDailyPlaybackStats().shouldBeRight()
            val hourly = repo.aggregatePlaysByUtcHour().shouldBeRight()
            val topMedia = repo.aggregateTopMediaStats(metric = TopMediaSortMetric.PLAYS, limit = 10).shouldBeRight()
            val rewatches = repo.aggregateMostRewatched(limit = 10).shouldBeRight()
            val music = repo.aggregateTopMusicStats(limit = 10).shouldBeRight()
            val topUsers = repo.queryTopStats(TopStatsQuery(entity = TopStatsEntity.USERS, limit = 10)).shouldBeRight()
            val activeUsers = repo.listActiveUserIds().shouldBeRight()

            assertSoftly {
                daily.dailyBuckets.shouldHaveSize(3)
                daily.dailyBuckets.sumOf { it.playCount } shouldBe 4L
                daily.dailyBuckets.sumOf { it.watchDurationSec } shouldBe 17_075L
                hourly.sumOf { it.playCount } shouldBe 4L
                activeUsers shouldBe setOf("user-1", "user-2")
                topMedia.topMovies.shouldHaveSize(1)
                topMedia.topMovies.first().playCount shouldBe 2L
                topMedia.topShows.shouldHaveSize(1)
                rewatches.shouldHaveSize(1)
                rewatches.first().playCount shouldBe 2L
                music.topTracks.shouldHaveSize(1)
                music.topTracks.first().title shouldBe "Time"
                topUsers.items.shouldHaveSize(2)
            }
        }

        test("empty userIds filter short-circuits cleanly without returning rows") {
            val repo = InMemoryAnalyticsQueryRepository(listOf(sampleRow()))

            assertSoftly {
                repo.aggregateDailyPlaybackStats(userIds = emptySet()).shouldBeRight().dailyBuckets.shouldBeEmpty()
                repo.aggregatePlaysByUtcHour(userIds = emptySet()).shouldBeRight().shouldBeEmpty()
                repo.aggregateTopMediaStats(userIds = emptySet()).shouldBeRight().topMovies.shouldBeEmpty()
                repo.listActiveUserIds(userIds = emptySet()).shouldBeRight().shouldBeEmpty()
            }
        }
    })
