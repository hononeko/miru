package app.hononeko.miru.analytics.service

import app.hononeko.miru.analytics.persistence.AnalyticsQueryRepository
import app.hononeko.miru.auth.AuthSource
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.persistence.model.DailyMediaPlayRow
import app.hononeko.miru.persistence.model.DailyUserRollupBucket
import app.hononeko.miru.persistence.model.HistoryPage
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.HistoryReadRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.UserRepository
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.mockk
import java.time.Instant
import java.time.ZoneOffset

class HistoryAndDailyLiveTvAvailabilityTest :
    FunSpec({
        val admin =
            MiruPrincipal(
                accountId = "acc-admin",
                username = "admin",
                role = MiruRole.ADMIN,
                authSource = AuthSource.SESSION_COOKIE,
            )
        val stoppedMs = Instant.parse("2026-06-15T20:00:00Z").toEpochMilli()

        val liveTvPlay =
            PlaybackHistoryRecord(
                id = "play-live-1",
                serverId = "srv-plex",
                userId = "u-alice",
                media =
                    MediaMetadataRecord(
                        ratingKey = "plex-live-epg-99",
                        mediaType = "live_tv",
                        title = "Evening News",
                        grandparentTitle = "NBC HD",
                        durationMs = 0L,
                    ),
                viewOffsetMs = 0L,
                watchedDurationSec = 1_800,
                completionPercent = 0.0,
                isWatched = true,
                streamTech = StreamTechRecord("direct_play"),
                player = PlayerRecord(playerName = "Apple TV", playerProduct = "Plex", playerPlatform = "tvOS"),
                startedAtMs = stoppedMs - 1_800_000L,
                stoppedAtMs = stoppedMs,
            )

        val removedMoviePlay =
            PlaybackHistoryRecord(
                id = "play-mov-1",
                serverId = "srv-plex",
                userId = "u-alice",
                media =
                    MediaMetadataRecord(
                        ratingKey = "rk-removed-movie",
                        mediaType = "movie",
                        title = "Removed Film",
                        year = 2020,
                        librarySectionKey = "1",
                        durationMs = 6_000_000L,
                    ),
                viewOffsetMs = 6_000_000L,
                watchedDurationSec = 6_000,
                completionPercent = 100.0,
                isWatched = true,
                streamTech = StreamTechRecord("direct_play"),
                player = PlayerRecord(playerName = "Apple TV", playerProduct = "Plex", playerPlatform = "tvOS"),
                startedAtMs = stoppedMs - 7_200_000L,
                stoppedAtMs = stoppedMs - 1_200_000L,
            )

        val alice =
            UserRecord(
                id = "u-alice",
                serverId = "srv-plex",
                externalUserId = "100",
                username = "alice",
                displayName = "Alice",
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L,
            )

        test("HistoryQueryService leaves mediaAvailable null for live_tv plays in history list and detail on deep-synced servers") {
            val historyReadRepo = mockk<HistoryReadRepository>()
            val analyticsRepo = mockk<AnalyticsQueryRepository>(relaxed = true)
            val userRepo = mockk<UserRepository>()
            val libraryRepo = mockk<LibraryRepository>(relaxed = true)

            coEvery { userRepo.findByIds(any()) } returns listOf(alice).right()
            coEvery { historyReadRepo.query(any()) } returns
                HistoryPage(items = listOf(liveTvPlay, removedMoviePlay), totalCount = 2L, limit = 50, offset = 0).right()
            coEvery { historyReadRepo.findById("play-live-1") } returns liveTvPlay.right()
            coEvery { historyReadRepo.findById("play-mov-1") } returns removedMoviePlay.right()
            coEvery { libraryRepo.findGrandparentKeysForItems(any()) } returns emptyMap<Pair<String, String>, String>().right()
            // Deep-synced server marks any key absent from media_items_cache as unavailable (false)
            coEvery { libraryRepo.findMediaAvailability(any()) } answers {
                val keys = firstArg<Set<Pair<String?, String>>>()
                keys.associateWith { false }.right()
            }

            val service =
                HistoryQueryService(
                    historyReadRepository = historyReadRepo,
                    analyticsQueryRepository = analyticsRepo,
                    userRepository = userRepo,
                    libraryRepository = libraryRepo,
                )

            val page = service.queryHistory(admin, HistoryQueryParams()).shouldBeRight()
            page.items shouldHaveSize 2
            page.items.first { it.record.id == "play-live-1" }.mediaAvailable.shouldBeNull()
            page.items.first { it.record.id == "play-mov-1" }.mediaAvailable shouldBe false
            coVerify(exactly = 1) {
                libraryRepo.findMediaAvailability(setOf("srv-plex" to "rk-removed-movie"))
            }

            // History detail for live_tv skips availability lookup altogether and returns mediaAvailable = null
            val liveDetail = service.getHistoryDetail(admin, "play-live-1").shouldBeRight()
            liveDetail.mediaAvailable.shouldBeNull()

            // History detail for a removed VOD movie still resolves mediaAvailable = false
            val movDetail = service.getHistoryDetail(admin, "play-mov-1").shouldBeRight()
            movDetail.mediaAvailable shouldBe false
            coVerify(exactly = 2) {
                libraryRepo.findMediaAvailability(setOf("srv-plex" to "rk-removed-movie"))
            }
        }

        test("DailyMediaAccumulator skips live_tv availability lookups and omits excluded synthetic users from daily breakdowns") {
            val epochDay = utcEpochDay(stoppedMs)
            val acc = DailyMediaAccumulator(canonicalUserIdFor = { it }, zone = ZoneOffset.UTC)
            acc.record(
                DailyMediaPlayRow(
                    userId = "u-alice",
                    mediaType = "movie",
                    ratingKey = "rk-removed-movie",
                    title = "Removed Film",
                    grandparentTitle = null,
                    thumbPath = "/thumb/mov",
                    watchedDurationSec = 6_000,
                    stoppedAtMs = stoppedMs,
                    serverId = "srv-plex",
                    id = "p-1",
                ),
            )
            acc.record(
                DailyMediaPlayRow(
                    userId = "u-synth",
                    mediaType = "live_tv",
                    ratingKey = "channel:espn",
                    title = "SportsCenter",
                    grandparentTitle = "ESPN HD",
                    thumbPath = "/logo/espn",
                    watchedDurationSec = 1_800,
                    stoppedAtMs = stoppedMs,
                    serverId = "srv-disp",
                    id = "p-2",
                ),
            )

            val availabilityKeys = HashSet<Pair<String?, String>>()
            acc.collectAvailabilityKeys(AnalyticsMetric.PLAYS, fallbackServerId = null, target = availabilityKeys)
            availabilityKeys shouldBe setOf("srv-plex" to "rk-removed-movie")

            val fakeAvailability: Map<Pair<String?, String>, Boolean> =
                mapOf(
                    ("srv-plex" to "rk-removed-movie") to false,
                    ("srv-disp" to "channel:espn") to false,
                )
            val dailyStats =
                buildDailyPlayStatsFromRollup(
                    dailyBuckets =
                        listOf(
                            DailyUserRollupBucket(epochDay, "u-alice", playCount = 1L, watchDurationSec = 6_000L),
                            DailyUserRollupBucket(epochDay, "u-synth", playCount = 1L, watchDurationSec = 1_800L),
                        ),
                    usersById = mapOf("u-alice" to alice),
                    metric = AnalyticsMetric.PLAYS,
                    dailyMedia = acc,
                    mediaAvailability = fakeAvailability,
                    excludedRawUserIds = setOf("u-synth"),
                )

            dailyStats shouldHaveSize 1
            val day = dailyStats.single()
            day.playCount shouldBe 2L
            day.watchDurationSec shouldBe 7_800L
            day.users.map { it.userId } shouldBe listOf("u-alice")

            val liveMedia = day.media.single { it.mediaType == "live_tv" }
            liveMedia.mediaAvailable.shouldBeNull()
            liveMedia.users.shouldBeEmpty()

            val movieMedia = day.media.single { it.mediaType == "movie" }
            movieMedia.mediaAvailable shouldBe false
            movieMedia.users shouldBe listOf("Alice")
        }
    })
