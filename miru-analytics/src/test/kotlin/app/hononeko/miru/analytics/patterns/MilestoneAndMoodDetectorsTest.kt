package app.hononeko.miru.analytics.patterns

import app.hononeko.miru.persistence.model.PersonalPatternPlayRow
import app.hononeko.miru.persistence.model.PriorMediaPlayRow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset

@Suppress("LongParameterList")
private fun mdPlay(
    ratingKey: String,
    title: String,
    stoppedAtIso: String,
    mediaType: String = "movie",
    grandparentTitle: String? = null,
    grandparentRatingKey: String? = null,
    parentIndex: Int? = null,
    mediaIndex: Int? = null,
    year: Int? = 2020,
    watchedSec: Int = 7_200,
    durationMs: Long = 7_200_000L,
    isWatched: Boolean = true,
    videoResolution: String? = null,
    playerPlatform: String? = null,
    playerName: String? = null,
    playerProduct: String? = null,
    location: String? = null,
    startedAtIso: String? = null,
): PersonalPatternPlayRow {
    val stoppedMs = Instant.parse(stoppedAtIso).toEpochMilli()
    val startedMs = startedAtIso?.let { Instant.parse(it).toEpochMilli() } ?: (stoppedMs - watchedSec * 1_000L)
    return PersonalPatternPlayRow(
        serverId = "srv-1",
        ratingKey = ratingKey,
        mediaType = mediaType,
        title = title,
        parentTitle = if (mediaType == "episode") "Season ${parentIndex ?: 1}" else null,
        grandparentTitle = grandparentTitle,
        parentIndex = parentIndex,
        mediaIndex = mediaIndex,
        year = year,
        thumbPath = "/thumb/$ratingKey",
        durationMs = durationMs,
        watchedDurationSec = watchedSec,
        pausedDurationSec = 0,
        completionPercent = if (isWatched) 98.0 else 30.0,
        isWatched = isWatched,
        bandwidthKbps = 20_000,
        startedAtMs = startedMs,
        stoppedAtMs = stoppedMs,
        grandparentRatingKey = grandparentRatingKey,
        videoResolution = videoResolution,
        playerPlatform = playerPlatform,
        playerName = playerName,
        location = location,
        playerProduct = playerProduct,
    )
}

private fun mdPrior(
    mediaType: String = "movie",
    title: String = "Prior Title",
    stoppedAtIso: String = "2024-06-01T20:00:00Z",
    watchedSec: Int = 7_200,
    isWatched: Boolean = true,
): PriorMediaPlayRow =
    PriorMediaPlayRow(
        mediaType = mediaType,
        title = title,
        grandparentTitle = if (mediaType == "episode") "Prior Show" else null,
        year = 2020,
        parentIndex = if (mediaType == "episode") 1 else null,
        mediaIndex = if (mediaType == "episode") 1 else null,
        durationMs = watchedSec * 1_000L,
        watchedDurationSec = watchedSec,
        isWatched = isWatched,
        stoppedAtMs = Instant.parse(stoppedAtIso).toEpochMilli(),
    )

class MilestoneAndMoodDetectorsTest :
    FunSpec({
        val utc = ZoneOffset.UTC
        val nyZone = ZoneId.of("America/New_York")

        test("AllTimeMilestoneDetector detects movie, episode, and hour milestones and names the crossing title") {
            val priorMovies = (1..99).map { i -> mdPrior(title = "Prior $i", stoppedAtIso = "2024-01-01T10:00:00Z") }
            val currentPlays =
                listOf(
                    mdPlay("rk-100", "Arrival", "2025-03-10T20:00:00Z"),
                    mdPlay("rk-101", "Dune", "2025-03-11T20:00:00Z"),
                )
            val movieCard =
                AllTimeMilestoneDetector
                    .detect(WrappedPatternContext(2025, utc, plays = currentPlays, priorPlays = priorMovies))
                    .single()
            movieCard.kind shouldBe "all_time_milestone"
            movieCard.eyebrow shouldBe "Milestone"
            movieCard.headline shouldBe "100th Movie Milestone"
            movieCard.subtitle shouldContain "Arrival"
            movieCard.mediaRef.shouldNotBeNull().thumbPath shouldBe "/thumb/rk-100"

            // Episode 1,000th milestone
            val priorEps =
                (1..999).map { i ->
                    mdPrior(mediaType = "episode", title = "Ep $i", stoppedAtIso = "2024-01-01T10:00:00Z", watchedSec = 1_200)
                }
            val epPlay =
                mdPlay(
                    ratingKey = "ep-1000",
                    title = "Ozymandias",
                    stoppedAtIso = "2025-04-01T20:00:00Z",
                    mediaType = "episode",
                    grandparentTitle = "Breaking Bad",
                    parentIndex = 5,
                    mediaIndex = 14,
                    watchedSec = 1_200,
                )
            val epCard =
                AllTimeMilestoneDetector
                    .detect(WrappedPatternContext(2025, utc, plays = listOf(epPlay), priorPlays = priorEps))
                    .single()
            epCard.headline shouldBe "1,000th Episode Milestone"
            epCard.subtitle shouldContain "Breaking Bad"

            // Hour 500th milestone via detectRecent (Evergreen 30d)
            val priorHoursPlays =
                (1..249).map { i ->
                    mdPlay("old-$i", "Old $i", "2025-01-10T10:00:00Z", watchedSec = 7_200, isWatched = false)
                }
            val recentHourCross =
                mdPlay("rk-500h", "Interstellar", "2025-05-20T20:00:00Z", watchedSec = 10_800, isWatched = false)
            val recentStartMs = Instant.parse("2025-05-01T00:00:00Z").toEpochMilli()
            val hourCard =
                AllTimeMilestoneDetector
                    .detectRecent(priorHoursPlays + recentHourCross, recentStartMs)
                    .shouldNotBeNull()
            hourCard.headline shouldBe "500 Hours Watched"
            hourCard.subtitle shouldContain "Interstellar"
            hourCard.eyebrow shouldBe "Milestone"
        }

        test("RecordYearPaceDetector detects personal record year and YoY pace shifts with >= 2 prior years") {
            val prior2023 = (1..20).map { mdPrior(stoppedAtIso = "2023-05-01T20:00:00Z", watchedSec = 7_200) } // 40h
            val prior2024 = (1..25).map { mdPrior(stoppedAtIso = "2024-05-01T20:00:00Z", watchedSec = 7_200) } // 50h

            // Fewer than 2 prior years -> abstains
            val currentRecord = (1..35).map { i -> mdPlay("r-$i", "Film $i", "2025-05-01T20:00:00Z", watchedSec = 7_200) } // 70h
            RecordYearPaceDetector.detect(WrappedPatternContext(2025, utc, plays = currentRecord, priorPlays = prior2024)).shouldBeEmpty()

            // New Record Year (70h vs 50h best = +40%)
            val recordCard =
                RecordYearPaceDetector
                    .detect(WrappedPatternContext(2025, utc, plays = currentRecord, priorPlays = prior2023 + prior2024))
                    .single()
            recordCard.kind shouldBe "record_year"
            recordCard.eyebrow shouldBe "Record Year"
            recordCard.metricLabel shouldBe "+40% vs 2024"

            // Quieter YoY Pace (30h vs 50h in 2024 = -40%)
            val quieterPlays = (1..15).map { i -> mdPlay("q-$i", "Film $i", "2025-05-01T20:00:00Z", watchedSec = 7_200) }
            val yoyCard =
                RecordYearPaceDetector
                    .detect(WrappedPatternContext(2025, utc, plays = quieterPlays, priorPlays = prior2023 + prior2024))
                    .single()
            yoyCard.kind shouldBe "yoy_pace"
            yoyCard.eyebrow shouldBe "Year-over-Year"
            yoyCard.metricLabel shouldBe "-40% vs 2024"
        }

        test("BusiestSingleDayDetector, SeasonFinisherDetector, and MovieCompletionRateDetector fire cleanly") {
            // Busiest day: 3 plays totaling 6h on Mar 15
            val busyPlays =
                listOf(
                    mdPlay("b1", "LOTR 1", "2025-03-15T12:00:00Z", watchedSec = 7_200),
                    mdPlay("b2", "LOTR 2", "2025-03-15T16:00:00Z", watchedSec = 7_200),
                    mdPlay("b3", "LOTR 3", "2025-03-15T20:00:00Z", watchedSec = 7_200),
                )
            val busyCard = BusiestSingleDayDetector.detect(WrappedPatternContext(2025, utc, plays = busyPlays)).single()
            busyCard.kind shouldBe "busiest_single_day"
            busyCard.eyebrow shouldBe "Busiest Day"
            busyCard.metricLabel shouldContain "6.0h"

            // Season Finisher: 3 distinct seasons with >= 6 completed episodes
            val seasonPlays =
                (1..3).flatMap { s ->
                    (1..6).map { ep ->
                        mdPlay(
                            ratingKey = "s${s}e$ep",
                            title = "Ep $ep",
                            stoppedAtIso = "2025-04-${(ep + s).toString().padStart(2, '0')}T20:00:00Z",
                            mediaType = "episode",
                            grandparentTitle = "Show $s",
                            parentIndex = 1,
                            mediaIndex = ep,
                            watchedSec = 2_400,
                        )
                    }
                }
            val finisherCard = SeasonFinisherDetector.detect(WrappedPatternContext(2025, utc, plays = seasonPlays)).single()
            finisherCard.kind shouldBe "season_finisher"
            finisherCard.eyebrow shouldBe "Season Finisher"
            finisherCard.headline shouldBe "Finished 3 TV Seasons"

            // Movie Completion Rate: 15 of 16 started movies completed (94%)
            val completionPlays =
                (1..15).map { i ->
                    val d = i.toString().padStart(2, '0')
                    mdPlay("c-$i", "Movie $i", "2025-05-${d}T20:00:00Z", watchedSec = 6_000, isWatched = true)
                } +
                    mdPlay("c-16", "Abandoned", "2025-05-20T20:00:00Z", watchedSec = 1_200, isWatched = false)
            val completionCard =
                MovieCompletionRateDetector.detect(WrappedPatternContext(2025, utc, plays = completionPlays)).single()
            completionCard.kind shouldBe "movie_completion_rate"
            completionCard.eyebrow shouldBe "Completionist"
            completionCard.metricLabel shouldBe "94% finished"

            // Below 92% -> abstains
            val lowCompletionPlays =
                (1..13).map { i ->
                    val d = i.toString().padStart(2, '0')
                    mdPlay("lc-$i", "Movie $i", "2025-05-${d}T20:00:00Z", watchedSec = 6_000, isWatched = true)
                } +
                    (14..16).map { i ->
                        val d = i.toString().padStart(2, '0')
                        mdPlay("lc-$i", "Movie $i", "2025-05-${d}T20:00:00Z", watchedSec = 1_200, isWatched = false)
                    }
            MovieCompletionRateDetector.detect(WrappedPatternContext(2025, utc, plays = lowCompletionPlays)).shouldBeEmpty()
        }

        test("Cinema4KRatioDetector, DeviceLoyaltyDetector, and AwayFromHomeDetector enforce telemetry guards") {
            // 4K Cinema Ratio: 7 of 10 movies in 4K/2160p (70%)
            val resPlays =
                (1..7).map { i ->
                    val d = i.toString().padStart(2, '0')
                    val res = if (i % 2 == 0) "4k" else "2160p"
                    mdPlay("k4-$i", "4K Film $i", "2025-06-${d}T20:00:00Z", videoResolution = res)
                } +
                    (8..10).map { i ->
                        mdPlay("hd-$i", "HD Film $i", "2025-06-${i.toString().padStart(2, '0')}T20:00:00Z", videoResolution = "1080p")
                    }
            val cinemaCard = Cinema4KRatioDetector.detect(WrappedPatternContext(2025, utc, plays = resPlays)).single()
            cinemaCard.kind shouldBe "cinema_4k_ratio"
            cinemaCard.eyebrow shouldBe "4K Cinema"
            cinemaCard.headline shouldBe "70% 4K Cinema"
            cinemaCard.mediaRef.shouldNotBeNull().thumbPath.shouldNotBeNull()

            // Living Room Loyal: 23/25 plays on Apple TV (92%)
            val loyalPlays =
                (1..23).map { i -> mdPlay("tv-$i", "Film $i", "2025-07-01T20:00:00Z", playerPlatform = "tvOS", playerName = "Apple TV") } +
                    (24..25).map { i -> mdPlay("mob-$i", "Film $i", "2025-07-02T20:00:00Z", playerPlatform = "iOS") }
            val loyalCard = DeviceLoyaltyDetector.detect(WrappedPatternContext(2025, utc, plays = loyalPlays)).single()
            loyalCard.kind shouldBe "device_loyalty"
            loyalCard.eyebrow shouldBe "Device Habit"
            loyalCard.headline shouldBe "Living Room Loyal"

            // Screen Hopper: 4 platforms x 7 plays each (28 plays)
            val platforms = listOf("tvOS", "iOS", "Chrome", "Android")
            val hopperPlays =
                platforms.flatMapIndexed { pIdx, plat ->
                    (1..7).map { i -> mdPlay("sh-$pIdx-$i", "Film $pIdx-$i", "2025-07-03T20:00:00Z", playerPlatform = plat) }
                }
            val hopperCard = DeviceLoyaltyDetector.detect(WrappedPatternContext(2025, utc, plays = hopperPlays)).single()
            hopperCard.kind shouldBe "device_screen_hopper"
            hopperCard.headline shouldBe "Screen Hopper"
            hopperCard.eyebrow shouldBe "Device Habit"

            // Away From Home: reverse-proxy guard rejects 100% wan
            val allWan = (1..10).map { i -> mdPlay("w-$i", "Remote $i", "2025-08-01T20:00:00Z", watchedSec = 3_600, location = "wan") }
            AwayFromHomeDetector.detect(WrappedPatternContext(2025, utc, plays = allWan)).shouldBeEmpty()

            // Balanced LAN + WAN (>= 10% each, >= 5h wan) fires cleanly
            val balanced =
                (1..12).map { i -> mdPlay("lan-$i", "Home $i", "2025-08-01T20:00:00Z", watchedSec = 3_600, location = "lan") } +
                    (1..6).map { i -> mdPlay("wan-$i", "Road $i", "2025-08-02T20:00:00Z", watchedSec = 3_600, location = "wan") }
            val awayCard = AwayFromHomeDetector.detect(WrappedPatternContext(2025, utc, plays = balanced)).single()
            awayCard.kind shouldBe "away_from_home"
            awayCard.eyebrow shouldBe "On the Road"
            awayCard.headline shouldBe "Away From Home"
            awayCard.metricLabel shouldBe "6h remote"

            // Remote WAN track & live_tv plays must NOT trigger AwayFromHomeDetector
            val nonVodBalanced =
                (1..12).map { i ->
                    mdPlay("t-lan-$i", "Track $i", "2025-08-01T20:00:00Z", mediaType = "track", watchedSec = 3_600, location = "lan")
                } +
                    (1..6).map { i ->
                        mdPlay(
                            "t-wan-$i",
                            "Road Track $i",
                            "2025-08-02T20:00:00Z",
                            mediaType = "track",
                            watchedSec = 3_600,
                            location = "wan",
                        )
                    } +
                    (1..6).map { i ->
                        mdPlay("tv-wan-$i", "ESPN $i", "2025-08-03T20:00:00Z", mediaType = "live_tv", watchedSec = 3_600, location = "wan")
                    }
            AwayFromHomeDetector.detect(WrappedPatternContext(2025, utc, plays = nonVodBalanced)).shouldBeEmpty()

            // Heavy LAN track & live_tv volume must NOT dilute or suppress genuine VOD travel cards
            val heavyLanNonVod =
                (1..200).map { i ->
                    mdPlay("lan-trk-$i", "Track $i", "2025-08-04T12:00:00Z", mediaType = "track", watchedSec = 240, location = "lan")
                } +
                    (1..20).map { i ->
                        mdPlay("lan-tv-$i", "News $i", "2025-08-05T12:00:00Z", mediaType = "live_tv", watchedSec = 1_800, location = "lan")
                    }
            val undilutedCard =
                AwayFromHomeDetector.detect(WrappedPatternContext(2025, utc, plays = balanced + heavyLanNonVod)).single()
            undilutedCard.kind shouldBe "away_from_home"
            undilutedCard.metricLabel shouldBe "6h remote"
        }

        test("Evergreen rolling helpers detect Watch Pace vs Usual, Movie vs Show Mood Phase, and Recent Genre Shift") {
            val today = LocalDate.of(2026, 5, 15)

            // Watch Pace: 20h in last 30d vs 30h across prior 6m (5h/mo avg -> 4.0x)
            val prior6m =
                (1..15).map { i ->
                    mdPlay("p6-$i", "Prior $i", "2026-01-${i.toString().padStart(2, '0')}T20:00:00Z", watchedSec = 7_200)
                }
            val recent30d =
                (1..10).map { i ->
                    mdPlay("r30-$i", "Recent $i", "2026-05-${i.toString().padStart(2, '0')}T20:00:00Z", watchedSec = 7_200)
                }
            val paceCard = detectWatchPaceVsUsual(prior6m + recent30d, today, nyZone).shouldNotBeNull()
            paceCard.kind shouldBe "evergreen_watch_pace"
            paceCard.eyebrow shouldBe "Watch Pace"
            paceCard.headline shouldBe "Busy Watch Month"

            // Movie vs Show Mood Phase: 12m baseline mostly shows, last 30d mostly movies
            val baseShows =
                (1..20).map { i ->
                    val d = i.toString().padStart(2, '0')
                    mdPlay(
                        ratingKey = "bs-$i",
                        title = "Ep $i",
                        stoppedAtIso = "2025-11-${d}T20:00:00Z",
                        mediaType = "episode",
                        grandparentTitle = "Sitcom",
                        watchedSec = 3_600,
                    )
                }
            val moodCard = detectMovieVsShowMoodPhase(recent30d, baseShows + recent30d).shouldNotBeNull()
            moodCard.kind shouldBe "evergreen_mood_phase"
            moodCard.eyebrow shouldBe "Mood Shift"
            moodCard.headline shouldBe "Movie Mood Phase"

            // Series Binge Phase branch
            val recentShows =
                (1..10).map { i ->
                    val d = i.toString().padStart(2, '0')
                    mdPlay(
                        ratingKey = "rs-$i",
                        title = "Ep $i",
                        stoppedAtIso = "2026-05-${d}T20:00:00Z",
                        mediaType = "episode",
                        grandparentTitle = "Drama Show",
                        watchedSec = 3_600,
                    )
                }
            val baseMovies =
                (1..15).map { i ->
                    mdPlay("bm-$i", "Base Movie $i", "2025-11-${i.toString().padStart(2, '0')}T20:00:00Z", watchedSec = 7_200)
                }
            val showMoodCard = detectMovieVsShowMoodPhase(recentShows, baseMovies + recentShows).shouldNotBeNull()
            showMoodCard.headline shouldBe "Series Binge Phase"

            // Recent Genre Shift: prior 9m Drama -> last 90d Sci-Fi
            val priorDrama =
                (1..4).map { i -> mdPlay("gd-$i", "Drama $i", "2025-10-0${i}T20:00:00Z") }
            val recentSciFi =
                (1..4).map { i -> mdPlay("gs-$i", "SciFi $i", "2026-04-0${i}T20:00:00Z") }
            val meta =
                (1..4).associate { i -> MediaItemKey("srv-1", "gd-$i") to EnrichedMediaMetadata(genres = listOf("Drama")) } +
                    (1..4).associate { i -> MediaItemKey("srv-1", "gs-$i") to EnrichedMediaMetadata(genres = listOf("Sci-Fi")) }
            val shiftCard =
                detectRecentGenreShift(
                    orderedPlays = priorDrama + recentSciFi,
                    today = today,
                    zone = utc,
                    enrichedMetadata = meta,
                    watchedThresholdPercent = 85,
                ).shouldNotBeNull()
            shiftCard.kind shouldBe "evergreen_genre_shift"
            shiftCard.eyebrow shouldBe "Mood Shift"
            shiftCard.metricLabel shouldBe "Drama → Sci-Fi"

            // Same top genre in both windows -> null
            val sameMeta =
                (1..4).associate { i -> MediaItemKey("srv-1", "gd-$i") to EnrichedMediaMetadata(genres = listOf("Drama")) } +
                    (1..4).associate { i -> MediaItemKey("srv-1", "gs-$i") to EnrichedMediaMetadata(genres = listOf("Drama")) }
            detectRecentGenreShift(priorDrama + recentSciFi, today, utc, sameMeta, 85).shouldBeNull()
        }

        test("sanitizedWatchedDurationSec caps stuck sessions and legacy zero-duration rows") {
            // Non-positive durations -> 0
            sanitizedWatchedDurationSec(0, 1_440_000L) shouldBe 0L
            sanitizedWatchedDurationSec(-120, 1_440_000L) shouldBe 0L

            // Stuck 24m anime episode with 70,000s (~19.4h) -> capped to 1.25x runtime (30m = 1,800s)
            sanitizedWatchedDurationSec(70_000, 1_440_000L) shouldBe 1_800L

            // Normal watch with brief rewind within 1.25x is preserved
            sanitizedWatchedDurationSec(1_600, 1_440_000L) shouldBe 1_600L

            // Legacy row missing durationMs (0L) -> capped at 4h (14,400s), shorter plays preserved
            sanitizedWatchedDurationSec(70_000, 0L) shouldBe 14_400L
            sanitizedWatchedDurationSec(3_600, 0L) shouldBe 3_600L
        }

        test("mergedLocalDayWatchSec and BusiestSingleDayDetector neutralize stuck sessions, concurrent streams, and midnight spillover") {
            val day = LocalDate.of(2025, 3, 15)
            mergedLocalDayWatchSec(emptyList(), day, utc) shouldBe 0L

            // 1. Stuck 24m anime episode (70,000s) + two normal 24m episodes cannot produce a 23.5h Busiest Day
            val stuckAnimeDay =
                listOf(
                    mdPlay(
                        ratingKey = "ep-stuck",
                        title = "Episode 1",
                        stoppedAtIso = "2025-03-15T20:00:00Z",
                        startedAtIso = "2025-03-15T00:33:20Z",
                        mediaType = "episode",
                        grandparentTitle = "Stuck Anime",
                        watchedSec = 70_000,
                        durationMs = 1_440_000L,
                    ),
                    mdPlay(
                        ratingKey = "ep-2",
                        title = "Episode 2",
                        stoppedAtIso = "2025-03-15T21:00:00Z",
                        mediaType = "episode",
                        grandparentTitle = "Stuck Anime",
                        watchedSec = 1_440,
                        durationMs = 1_440_000L,
                    ),
                    mdPlay(
                        ratingKey = "ep-3",
                        title = "Episode 3",
                        stoppedAtIso = "2025-03-15T22:00:00Z",
                        mediaType = "episode",
                        grandparentTitle = "Stuck Anime",
                        watchedSec = 1_440,
                        durationMs = 1_440_000L,
                    ),
                )
            // Capped to 1,800 + 1,440 + 1,440 = 4,680s (1.3h), well below the 5h Busiest Day threshold
            mergedLocalDayWatchSec(stuckAnimeDay, day, utc) shouldBe 4_680L
            BusiestSingleDayDetector.detect(WrappedPatternContext(2025, utc, plays = stuckAnimeDay)).shouldBeEmpty()

            // When paired with real movies totaling 6h, BusiestSingleDayDetector picks a real movie as rep (not the stuck episode)
            val mixedDay =
                listOf(
                    stuckAnimeDay.first(),
                    mdPlay("m-1", "Real Epic 1", "2025-03-15T12:00:00Z", watchedSec = 10_800, durationMs = 10_800_000L),
                    mdPlay("m-2", "Real Epic 2", "2025-03-15T16:00:00Z", watchedSec = 10_800, durationMs = 10_800_000L),
                )
            val mixedCard = BusiestSingleDayDetector.detect(WrappedPatternContext(2025, utc, plays = mixedDay)).single()
            mixedCard.metricLabel shouldBe "6.5h • 3 plays"
            mixedCard.mediaRef.shouldNotBeNull().title shouldBe "Real Epic 1"

            // 2. Concurrent overlapping streams on the same day are merged and not double-counted
            val concurrentPlays =
                listOf(
                    mdPlay("ov-1", "Movie A", "2025-03-15T14:00:00Z", startedAtIso = "2025-03-15T12:00:00Z", watchedSec = 7_200),
                    mdPlay("ov-2", "Movie B", "2025-03-15T14:30:00Z", startedAtIso = "2025-03-15T12:30:00Z", watchedSec = 7_200),
                    mdPlay("ov-3", "Movie C", "2025-03-15T13:30:00Z", startedAtIso = "2025-03-15T12:45:00Z", watchedSec = 2_700),
                )
            // Union of [12:00, 14:00], [12:30, 14:30], [12:45, 13:30] is [12:00, 14:30] = 9,000s (2.5h)
            mergedLocalDayWatchSec(concurrentPlays, day, utc) shouldBe 9_000L

            // 3. Cross-midnight session is clamped cleanly to the local calendar day
            val crossMidnight =
                listOf(
                    mdPlay(
                        ratingKey = "cm-1",
                        title = "Late Night Movie",
                        stoppedAtIso = "2025-03-15T00:30:00Z",
                        startedAtIso = "2025-03-14T22:30:00Z",
                        watchedSec = 7_200,
                        durationMs = 7_200_000L,
                    ),
                )
            // Only 00:00..00:30 belongs to 2025-03-15 -> 1,800s (30m)
            mergedLocalDayWatchSec(crossMidnight, day, utc) shouldBe 1_800L
        }

        test("DeviceLoyaltyDetector resolves Flutter clients via playerProduct and playerName instead of surfacing Flutter") {
            // Plezy on Linux: platform = "Flutter", product = "Plezy", playerName = "Plezy Linux" -> "Linux"
            val plezyLinuxPlays =
                (1..25).map { i ->
                    mdPlay(
                        ratingKey = "pl-$i",
                        title = "Film $i",
                        stoppedAtIso = "2025-07-01T20:00:00Z",
                        playerPlatform = "Flutter",
                        playerProduct = "Plezy",
                        playerName = "Plezy Linux",
                    )
                }
            val plezyCard = DeviceLoyaltyDetector.detect(WrappedPatternContext(2025, utc, plays = plezyLinuxPlays)).single()
            plezyCard.kind shouldBe "device_loyalty"
            plezyCard.headline shouldBe "Linux Loyal"
            plezyCard.metricLabel shouldBe "100% on Linux"

            // Generic Flutter platform with OS hint only in playerProduct -> resolves cleanly via playerProduct
            val productResolvedPlays =
                (1..25).map { i ->
                    mdPlay(
                        ratingKey = "atv-$i",
                        title = "Film $i",
                        stoppedAtIso = "2025-07-02T20:00:00Z",
                        playerPlatform = "Flutter",
                        playerProduct = "Plex for Android (TV)",
                        playerName = "Living Room",
                    )
                }
            val productCard = DeviceLoyaltyDetector.detect(WrappedPatternContext(2025, utc, plays = productResolvedPlays)).single()
            productCard.kind shouldBe "device_loyalty"
            productCard.headline shouldBe "Living Room Loyal"
            productCard.metricLabel shouldBe "100% on Android TV"
        }
    })
