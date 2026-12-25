package app.hononeko.miru.analytics.patterns

import app.hononeko.miru.persistence.model.PersonalPatternPlayRow
import app.hononeko.miru.persistence.model.PriorHistoryPatternSummary
import app.hononeko.miru.persistence.model.PriorTitlePatternSummary
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

@Suppress("LongParameterList")
private fun timelyPlay(
    ratingKey: String,
    title: String,
    stoppedAtIso: String,
    mediaType: String = "movie",
    grandparentTitle: String? = null,
    grandparentRatingKey: String? = null,
    parentIndex: Int? = null,
    mediaIndex: Int? = null,
    year: Int? = 2020,
    watchedSec: Int = 7_000,
    durationMs: Long = 7_200_000L,
    isWatched: Boolean = true,
    addedAtMs: Long? = null,
    cachedSectionKey: String? = "sec-1",
    bandwidthKbps: Int? = 20_000,
    serverId: String = "srv-1",
    location: String? = null,
    startedAtIso: String? = null,
): PersonalPatternPlayRow {
    val stoppedMs = Instant.parse(stoppedAtIso).toEpochMilli()
    val startedMs = startedAtIso?.let { Instant.parse(it).toEpochMilli() } ?: (stoppedMs - watchedSec * 1_000L)
    return PersonalPatternPlayRow(
        serverId = serverId,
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
        completionPercent = if (isWatched) 97.0 else 40.0,
        isWatched = isWatched,
        bandwidthKbps = bandwidthKbps,
        startedAtMs = startedMs,
        stoppedAtMs = stoppedMs,
        addedAtMs = addedAtMs,
        cachedSectionKey = cachedSectionKey,
        fileSizeBytes = null,
        grandparentRatingKey = grandparentRatingKey,
        location = location,
    )
}

class TimelyHighlightsEngineTest :
    FunSpec({
        val engine = TimelyHighlightsEngine()
        val nyZone = ZoneId.of("America/New_York")
        val sydneyZone = ZoneId.of("Australia/Sydney")

        test("PeakSeasonDetector and SeasonalFormatShiftDetector are gated off for incomplete non-December years") {
            val winterMovies =
                (1..12).map { i ->
                    timelyPlay("wm-$i", "Winter Film $i", "2026-01-${(i + 1).toString().padStart(2, '0')}T20:00:00Z", watchedSec = 14_400)
                }
            val springShows =
                (1..12).map { i ->
                    timelyPlay(
                        "ss-$i",
                        "Episode $i",
                        "2026-04-${(i + 1).toString().padStart(2, '0')}T20:00:00Z",
                        mediaType = "episode",
                        grandparentTitle = "Spring Series",
                        parentIndex = 1,
                        mediaIndex = i,
                        watchedSec = 3_600,
                    )
                }
            val plays = winterMovies + springShows

            val midYearCtx =
                WrappedPatternContext(
                    year = 2026,
                    timeZone = nyZone,
                    plays = plays,
                    referenceDate = LocalDate.of(2026, 6, 15),
                )
            PeakSeasonDetector.detect(midYearCtx).shouldBeEmpty()
            SeasonalFormatShiftDetector.detect(midYearCtx).shouldBeEmpty()

            val novemberCtx = midYearCtx.copy(referenceDate = LocalDate.of(2026, 11, 30))
            PeakSeasonDetector.detect(novemberCtx).shouldBeEmpty()
            SeasonalFormatShiftDetector.detect(novemberCtx).shouldBeEmpty()

            val decemberCtx = midYearCtx.copy(referenceDate = LocalDate.of(2026, 12, 1))
            PeakSeasonDetector.detect(decemberCtx).shouldHaveSize(1)
            SeasonalFormatShiftDetector.detect(decemberCtx).shouldHaveSize(1)

            val completedPriorYearCtx = midYearCtx.copy(referenceDate = LocalDate.of(2027, 2, 1))
            PeakSeasonDetector.detect(completedPriorYearCtx).shouldHaveSize(1)
            SeasonalFormatShiftDetector.detect(completedPriorYearCtx).shouldHaveSize(1)
        }

        test("HALLOWEEN window detects October ritual, Horror/Thriller track record, top director, and last watch") {
            val plays =
                listOf(
                    timelyPlay("rk-h1", "Halloween", "2023-10-28T23:00:00Z", year = 1978),
                    timelyPlay("rk-h1", "Halloween", "2024-10-29T23:00:00Z", year = 1978),
                    timelyPlay("rk-h1", "Halloween", "2025-10-31T23:00:00Z", year = 1978),
                    timelyPlay("rk-h2", "The Thing", "2024-03-10T22:00:00Z", year = 1982),
                    timelyPlay("rk-h3", "Scream", "2025-10-31T21:00:00Z", year = 1996),
                )
            val meta =
                mapOf(
                    MediaItemKey("srv-1", "rk-h1") to
                        EnrichedMediaMetadata(genres = listOf("Horror"), directors = listOf("John Carpenter")),
                    MediaItemKey("srv-1", "rk-h2") to
                        EnrichedMediaMetadata(genres = listOf("Horror", "Sci-Fi"), directors = listOf("John Carpenter")),
                    MediaItemKey("srv-1", "rk-h3") to
                        EnrichedMediaMetadata(genres = listOf("Thriller"), directors = listOf("Wes Craven")),
                )

            val result =
                engine.evaluate(
                    TimelyHighlightsContext(
                        today = LocalDate.of(2026, 10, 15),
                        timeZone = nyZone,
                        allPlays = plays,
                        enrichedMetadata = meta,
                    ),
                )

            result.window shouldBe CalendarHighlightWindow.HALLOWEEN
            result.patterns shouldHaveSize 3
            result.patterns.all { it.theme == SeasonTheme.HALLOWEEN } shouldBe true
            result.patterns.first().kind shouldBe "timely_halloween_ritual"
            result.patterns.first().headline shouldContain "Every October: Halloween"
            result.patterns.any { it.kind == "timely_halloween_director" && it.headline.contains("John Carpenter") } shouldBe true
        }

        test("FESTIVE window detects December ritual, December watch-time lift, and past Christmas watch") {
            val plays =
                listOf(
                    timelyPlay("rk-f1", "Elf", "2023-12-20T20:00:00Z", year = 2003, watchedSec = 18_000, durationMs = 18_000_000L),
                    timelyPlay("rk-f1", "Elf", "2024-12-18T20:00:00Z", year = 2003, watchedSec = 18_000, durationMs = 18_000_000L),
                    timelyPlay("rk-f2", "Home Alone", "2025-12-24T21:00:00Z", year = 1990, watchedSec = 18_000, durationMs = 18_000_000L),
                    // At least 3 active non-December months in 2025 so December Cozy Surge compares against real active months
                    timelyPlay("rk-f3", "Spring Film", "2025-04-10T20:00:00Z", year = 2020, watchedSec = 3_600),
                    timelyPlay("rk-f4", "Summer Film", "2025-07-10T20:00:00Z", year = 2020, watchedSec = 3_600),
                    timelyPlay("rk-f5", "Autumn Film", "2025-10-10T20:00:00Z", year = 2020, watchedSec = 3_600),
                )

            val result =
                engine.evaluate(
                    TimelyHighlightsContext(
                        today = LocalDate.of(2026, 12, 10),
                        timeZone = nyZone,
                        allPlays = plays,
                    ),
                )

            result.window shouldBe CalendarHighlightWindow.FESTIVE
            result.patterns shouldHaveSize 3
            result.patterns.map { it.kind }.toSet() shouldBe
                setOf("timely_festive_ritual", "timely_festive_christmas", "timely_festive_december_lift")
            result.patterns.all { it.theme == SeasonTheme.FESTIVE } shouldBe true
        }

        test("NEW_YEAR window detects multi-year New Year's ritual and past New Year's watch in early January") {
            val plays =
                listOf(
                    timelyPlay("rk-ny1", "When Harry Met Sally", "2023-12-31T23:30:00Z", year = 1989),
                    timelyPlay("rk-ny1", "When Harry Met Sally", "2025-01-01T00:30:00Z", year = 1989),
                    timelyPlay("rk-ny2", "The Apartment", "2025-12-31T23:00:00Z", year = 1960),
                )

            val result =
                engine.evaluate(
                    TimelyHighlightsContext(
                        today = LocalDate.of(2027, 1, 3),
                        timeZone = ZoneId.of("UTC"),
                        allPlays = plays,
                    ),
                )

            result.window shouldBe CalendarHighlightWindow.NEW_YEAR
            result.patterns.shouldNotBeEmpty()
            result.patterns.any { it.kind == "timely_new_year_ritual" } shouldBe true
            result.patterns.any { it.kind == "timely_new_year_last_watch" } shouldBe true
            result.patterns.all { it.theme == SeasonTheme.NEW_YEAR } shouldBe true
        }

        test("VALENTINES window detects Feb 13-15 ritual, Feb 14 double feature, Romance favorites, and Romance director") {
            val plays =
                listOf(
                    timelyPlay("rk-v1", "Before Sunrise", "2024-02-14T20:00:00Z", year = 1995),
                    timelyPlay("rk-v1", "Before Sunrise", "2025-02-14T20:00:00Z", year = 1995),
                    timelyPlay("rk-v2", "Before Sunset", "2025-02-14T23:00:00Z", year = 2004),
                    timelyPlay("rk-v3", "Pride & Prejudice", "2024-08-10T20:00:00Z", year = 2005),
                )
            val meta =
                mapOf(
                    MediaItemKey("srv-1", "rk-v1") to
                        EnrichedMediaMetadata(genres = listOf("Romance"), directors = listOf("Richard Linklater")),
                    MediaItemKey("srv-1", "rk-v2") to
                        EnrichedMediaMetadata(genres = listOf("Romance"), directors = listOf("Richard Linklater")),
                    MediaItemKey("srv-1", "rk-v3") to
                        EnrichedMediaMetadata(genres = listOf("Romance", "Drama"), directors = listOf("Joe Wright")),
                )

            val result =
                engine.evaluate(
                    TimelyHighlightsContext(
                        today = LocalDate.of(2026, 2, 10),
                        timeZone = nyZone,
                        allPlays = plays,
                        enrichedMetadata = meta,
                    ),
                )

            result.window shouldBe CalendarHighlightWindow.VALENTINES
            result.patterns shouldHaveSize 3
            result.patterns.all { it.theme == SeasonTheme.VALENTINES } shouldBe true
            result.patterns.any { it.kind == "timely_valentines_ritual" } shouldBe true
            result.patterns.any { it.kind == "timely_valentines_director" } shouldBe true
        }

        test("SPRING window (Northern) and AUTUMN window (Southern) evaluate incoming astronomical season history") {
            val plays =
                listOf(
                    // Prior Spring (MAM) in 2024 & 2025
                    timelyPlay("rk-sp1", "Arrival", "2024-04-10T20:00:00Z", watchedSec = 14_400),
                    timelyPlay("rk-sp1", "Arrival", "2025-04-12T20:00:00Z", watchedSec = 14_400),
                    timelyPlay("rk-sp2", "Dune", "2025-03-22T20:00:00Z", watchedSec = 10_800),
                    timelyPlay("rk-sp3", "Ex Machina", "2025-05-05T20:00:00Z", watchedSec = 10_800),
                    // Preceding Winter (DJF) with less watch time
                    timelyPlay("rk-w1", "Fargo", "2024-01-15T20:00:00Z", watchedSec = 7_200),
                    timelyPlay("rk-w2", "The Shining", "2025-01-15T20:00:00Z", watchedSec = 7_200),
                )
            val meta =
                mapOf(
                    MediaItemKey("srv-1", "rk-sp1") to EnrichedMediaMetadata(genres = listOf("Sci-Fi")),
                    MediaItemKey("srv-1", "rk-sp2") to EnrichedMediaMetadata(genres = listOf("Sci-Fi")),
                    MediaItemKey("srv-1", "rk-sp3") to EnrichedMediaMetadata(genres = listOf("Sci-Fi")),
                )

            val northSpring =
                engine.evaluate(
                    TimelyHighlightsContext(
                        today = LocalDate.of(2026, 3, 25),
                        timeZone = nyZone,
                        allPlays = plays,
                        enrichedMetadata = meta,
                    ),
                )
            northSpring.window shouldBe CalendarHighlightWindow.SPRING
            northSpring.patterns shouldHaveSize 3
            northSpring.patterns.map { it.kind }.toSet() shouldBe
                setOf("timely_season_ritual", "timely_season_delta", "timely_season_genre")
            northSpring.patterns.all { it.theme == SeasonTheme.SPRING } shouldBe true

            val southAutumn =
                engine.evaluate(
                    TimelyHighlightsContext(
                        today = LocalDate.of(2026, 3, 25),
                        timeZone = sydneyZone,
                        allPlays = plays,
                        enrichedMetadata = meta,
                    ),
                )
            southAutumn.window shouldBe CalendarHighlightWindow.AUTUMN
            southAutumn.patterns shouldHaveSize 3
            southAutumn.patterns.all { it.theme == SeasonTheme.AUTUMN } shouldBe true
        }

        test("Clean Evergreen fallback triggers when active holiday window yields 0 matches and strips seasonal themes") {
            // Today is Halloween window, but user has zero prior October plays and no Horror metadata — only recent 30d streak & marathon
            val streakPlays =
                (0..5).map { offset ->
                    val date = LocalDate.of(2026, 10, 15).minusDays(offset.toLong())
                    timelyPlay(
                        ratingKey = "rk-eg-$offset",
                        title = "Recent Movie $offset",
                        stoppedAtIso = "${date}T20:00:00Z",
                        year = 2022,
                        bandwidthKbps = 40_000,
                    )
                }

            val result =
                engine.evaluate(
                    TimelyHighlightsContext(
                        today = LocalDate.of(2026, 10, 15),
                        timeZone = nyZone,
                        allPlays = streakPlays,
                    ),
                )

            result.window shouldBe CalendarHighlightWindow.EVERGREEN
            result.patterns.shouldNotBeEmpty()
            result.patterns.all { it.theme == null } shouldBe true
            result.patterns.any { it.kind == "evergreen_recent_streak" && it.headline.contains("Active 6-Day Streak") } shouldBe true
        }

        test("Evergreen rolling highlights surface director run, dust collector, long time no see, and 90d data streamed") {
            val today = LocalDate.of(2026, 5, 15)
            val oldAddedMs = Instant.parse("2023-01-01T00:00:00Z").toEpochMilli()
            val plays =
                listOf(
                    // Prior watch > 2 years ago for Long Time No See
                    timelyPlay("rk-ltns", "Inception", "2023-01-10T20:00:00Z", year = 2010),
                    // Recent 90d plays
                    timelyPlay("rk-ltns", "Inception", "2026-05-01T20:00:00Z", year = 2010, addedAtMs = oldAddedMs),
                    timelyPlay("rk-d2", "Interstellar", "2026-04-10T20:00:00Z", year = 2014),
                    timelyPlay("rk-d3", "Tenet", "2025-11-10T20:00:00Z", year = 2020),
                )
            val meta =
                mapOf(
                    MediaItemKey("srv-1", "rk-ltns") to EnrichedMediaMetadata(directors = listOf("Christopher Nolan")),
                    MediaItemKey("srv-1", "rk-d2") to EnrichedMediaMetadata(directors = listOf("Christopher Nolan")),
                    MediaItemKey("srv-1", "rk-d3") to EnrichedMediaMetadata(directors = listOf("Christopher Nolan")),
                )

            val result =
                engine.evaluate(
                    TimelyHighlightsContext(
                        today = today,
                        timeZone = nyZone,
                        allPlays = plays,
                        enrichedMetadata = meta,
                    ),
                )

            result.window shouldBe CalendarHighlightWindow.EVERGREEN
            result.patterns shouldHaveSize 3
            result.patterns.all { it.theme == null } shouldBe true
            result.patterns.all { !it.eyebrow.isNullOrBlank() } shouldBe true
            // Enforce maxPerFamily = 1 on Evergreen so all 3 cards represent 3 distinct families
            result.patterns.map { it.family }.distinct() shouldHaveSize 3
            result.patterns.any { it.kind == "long_time_no_see" } shouldBe true
            result.patterns.any { it.kind == "director_obsession" } shouldBe true
        }

        test("Spring, Summer, Autumn, and Winter windows emit season-specific personality highlights") {
            val utc = ZoneId.of("Europe/London")
            val oldAddedMs = Instant.parse("2022-01-01T00:00:00Z").toEpochMilli()

            // SPRING: Spring Cleaning + Fresh Series Start
            val springPlays =
                listOf(
                    timelyPlay("sp-clean", "Lawrence of Arabia", "2025-04-10T20:00:00Z", addedAtMs = oldAddedMs),
                    timelyPlay("sp-s1", "Ep 1", "2024-04-01T20:00:00Z", mediaType = "episode", grandparentTitle = "Show A"),
                    timelyPlay("sp-s2", "Ep 1", "2024-04-05T20:00:00Z", mediaType = "episode", grandparentTitle = "Show B"),
                    timelyPlay("sp-s3", "Ep 1", "2025-03-25T20:00:00Z", mediaType = "episode", grandparentTitle = "Show C"),
                )
            val springRes =
                engine.evaluate(TimelyHighlightsContext(LocalDate.of(2026, 3, 25), utc, allPlays = springPlays))
            springRes.window shouldBe CalendarHighlightWindow.SPRING
            springRes.patterns.any { it.kind == "timely_spring_cleaning" && it.eyebrow == "Hello Spring" } shouldBe true
            springRes.patterns.any { it.kind == "timely_spring_fresh_series" && it.eyebrow == "Hello Spring" } shouldBe true

            // SUMMER: Summer Night Shift + Summer Blockbusters + Summer on the Road (LAN/WAN guarded)
            val summerPlays =
                (1..10).map { i ->
                    timelyPlay(
                        ratingKey = "sum-$i",
                        title = "Action $i",
                        stoppedAtIso = "2025-07-${i.toString().padStart(2, '0')}T23:30:00Z",
                        startedAtIso = "2025-07-${i.toString().padStart(2, '0')}T22:00:00Z",
                        watchedSec = 3_600,
                        location = if (i <= 4) "wan" else "lan",
                    )
                } +
                    (1..10).map { i ->
                        timelyPlay(
                            ratingKey = "win-$i",
                            title = "Winter $i",
                            stoppedAtIso = "2025-01-${i.toString().padStart(2, '0')}T21:00:00Z",
                            startedAtIso = "2025-01-${i.toString().padStart(2, '0')}T19:30:00Z",
                            watchedSec = 3_600,
                            location = "lan",
                        )
                    }
            val summerMeta =
                (1..4).associate { i -> MediaItemKey("srv-1", "sum-$i") to EnrichedMediaMetadata(genres = listOf("Action", "Sci-Fi")) }
            val summerRes =
                TimelyHighlightsEngine(maxCards = 5).evaluate(
                    TimelyHighlightsContext(LocalDate.of(2026, 6, 25), utc, allPlays = summerPlays, enrichedMetadata = summerMeta),
                )
            summerRes.window shouldBe CalendarHighlightWindow.SUMMER
            summerRes.patterns.any { it.kind == "timely_summer_night_shift" && it.eyebrow == "Summer Mode" } shouldBe true
            summerRes.patterns.any { it.kind == "timely_summer_on_the_road" && it.eyebrow == "On the Road" } shouldBe true
            summerRes.patterns.any { it.kind == "timely_summer_blockbusters" } shouldBe true

            // AUTUMN: Series Season Returns + Autumn Mood
            val autumnPlays =
                (1..8).map { i ->
                    timelyPlay(
                        ratingKey = "au-ep-$i",
                        title = "Ep $i",
                        stoppedAtIso = "2025-10-0${i}T20:00:00Z",
                        mediaType = "episode",
                        grandparentTitle = "Mystery Show $i",
                        watchedSec = 3_600,
                    )
                } +
                    (1..4).map { i ->
                        timelyPlay("su-mov-$i", "Summer Movie $i", "2025-07-0${i}T20:00:00Z", watchedSec = 7_200)
                    }
            val autumnMeta =
                (1..4).associate { i -> MediaItemKey("srv-1", "au-ep-$i") to EnrichedMediaMetadata(genres = listOf("Drama", "Mystery")) }
            val autumnRes =
                engine.evaluate(
                    TimelyHighlightsContext(LocalDate.of(2026, 9, 25), utc, allPlays = autumnPlays, enrichedMetadata = autumnMeta),
                )
            autumnRes.window shouldBe CalendarHighlightWindow.AUTUMN
            autumnRes.patterns.any { it.kind == "timely_autumn_series_returns" && it.eyebrow == "Autumn Return" } shouldBe true
            autumnRes.patterns.any { it.kind == "timely_autumn_mood" && it.eyebrow == "Autumn Return" } shouldBe true

            // WINTER: Winter Marathon Record + Long-Night Epics
            val winterPlays =
                listOf(
                    timelyPlay("wm-1", "LOTR Fellowship", "2025-01-12T14:00:00Z", durationMs = 10_800_000L, watchedSec = 10_000),
                    timelyPlay("wm-2", "LOTR Two Towers", "2025-01-12T18:00:00Z", durationMs = 10_800_000L, watchedSec = 10_000),
                    timelyPlay("wm-3", "LOTR Return", "2025-01-12T22:00:00Z", durationMs = 12_000_000L, watchedSec = 11_000),
                )
            val winterRes =
                engine.evaluate(TimelyHighlightsContext(LocalDate.of(2026, 1, 12), utc, allPlays = winterPlays))
            winterRes.window shouldBe CalendarHighlightWindow.WINTER
            winterRes.patterns.any { it.kind == "timely_winter_marathon" && it.eyebrow == "Winter Mode" } shouldBe true
            winterRes.patterns.any { it.kind == "timely_winter_long_night_epics" && it.eyebrow == "Winter Mode" } shouldBe true
        }

        test("Festive, Halloween, and New Year's windows emit enriched holiday highlights with eyebrows") {
            val utc = ZoneId.of("Europe/London")

            // FESTIVE: Cozy Favorites + Biggest December Binge
            val festivePlays =
                listOf(
                    timelyPlay("fe-1", "Klaus", "2025-12-18T14:00:00Z", watchedSec = 6_000),
                    timelyPlay("fe-2", "Paddington", "2025-12-18T17:00:00Z", watchedSec = 6_000),
                    timelyPlay("fe-3", "Toy Story", "2025-12-18T20:00:00Z", watchedSec = 6_000),
                )
            val festiveMeta =
                mapOf(
                    MediaItemKey("srv-1", "fe-1") to EnrichedMediaMetadata(genres = listOf("Animation", "Family")),
                    MediaItemKey("srv-1", "fe-2") to EnrichedMediaMetadata(genres = listOf("Family", "Comedy")),
                    MediaItemKey("srv-1", "fe-3") to EnrichedMediaMetadata(genres = listOf("Animation")),
                )
            val festiveRes =
                engine.evaluate(
                    TimelyHighlightsContext(LocalDate.of(2026, 12, 10), utc, allPlays = festivePlays, enrichedMetadata = festiveMeta),
                )
            festiveRes.window shouldBe CalendarHighlightWindow.FESTIVE
            festiveRes.patterns.any { it.kind == "timely_festive_cozy_genre" && it.eyebrow == "Festive Season" } shouldBe true
            festiveRes.patterns.any { it.kind == "timely_festive_dec_binge" && it.eyebrow == "Festive Season" } shouldBe true

            // HALLOWEEN: Midnight Scare + Peak Halloween Week
            val halloPlays =
                listOf(
                    timelyPlay("ha-1", "The Shining", "2025-10-26T02:15:00Z"),
                    timelyPlay("ha-2", "Hereditary", "2025-10-27T21:00:00Z"),
                    timelyPlay("ha-3", "Get Out", "2025-10-28T21:00:00Z"),
                )
            val halloMeta =
                mapOf(MediaItemKey("srv-1", "ha-1") to EnrichedMediaMetadata(genres = listOf("Horror")))
            val halloRes =
                engine.evaluate(
                    TimelyHighlightsContext(LocalDate.of(2026, 10, 20), utc, allPlays = halloPlays, enrichedMetadata = halloMeta),
                )
            halloRes.window shouldBe CalendarHighlightWindow.HALLOWEEN
            halloRes.patterns.any { it.kind == "timely_halloween_midnight" && it.eyebrow == "Spooky Season" } shouldBe true
            halloRes.patterns.any { it.kind == "timely_halloween_week_peak" && it.eyebrow == "Spooky Season" } shouldBe true

            // NEW YEAR'S: Year-End Marathon + How You Close the Year
            val nyPlays =
                listOf(
                    timelyPlay("ny-1", "Dune", "2025-12-28T16:00:00Z"),
                    timelyPlay("ny-2", "Dune Part Two", "2025-12-28T20:00:00Z"),
                    timelyPlay("ny-3", "Arrival", "2025-12-29T20:00:00Z"),
                )
            val nyMeta =
                (1..3).associate { i -> MediaItemKey("srv-1", "ny-$i") to EnrichedMediaMetadata(genres = listOf("Sci-Fi")) }
            val nyRes =
                engine.evaluate(
                    TimelyHighlightsContext(LocalDate.of(2026, 12, 29), utc, allPlays = nyPlays, enrichedMetadata = nyMeta),
                )
            nyRes.window shouldBe CalendarHighlightWindow.NEW_YEAR
            nyRes.patterns.any { it.kind == "timely_new_year_marathon" && it.eyebrow == "New Year's" } shouldBe true
            nyRes.patterns.any { it.kind == "timely_new_year_closing_genre" && it.eyebrow == "New Year's" } shouldBe true
        }

        test("Empty play history returns EVERGREEN with empty patterns") {
            val result =
                engine.evaluate(
                    TimelyHighlightsContext(
                        today = LocalDate.of(2026, 10, 20),
                        timeZone = nyZone,
                        allPlays = emptyList(),
                    ),
                )
            result.window shouldBe CalendarHighlightWindow.EVERGREEN
            result.patterns.shouldBeEmpty()
            result.window.theme.shouldBeNull()
        }

        test("Music tracks do not produce watching highlights or watch streaks, while Summer on the Road keeps remote tracks") {
            val utc = ZoneId.of("Europe/London")
            // 10 consecutive days of music listening ending today + festive December tracks
            val trackStreak =
                (1..10).map { day ->
                    val d = day.toString().padStart(2, '0')
                    timelyPlay(
                        ratingKey = "trk-$day",
                        title = "Track $day",
                        stoppedAtIso = "2026-12-${d}T20:00:00Z",
                        mediaType = "track",
                        grandparentTitle = "Artist",
                        watchedSec = 3_600,
                        durationMs = 3_600_000L,
                    )
                }
            val festiveRes =
                engine.evaluate(
                    TimelyHighlightsContext(
                        today = LocalDate.of(2026, 12, 10),
                        timeZone = utc,
                        allPlays = trackStreak,
                    ),
                )
            festiveRes.patterns.none { it.family != PatternFamily.TELEMETRY } shouldBe true
            festiveRes.patterns.any { it.kind == "data_streamed" } shouldBe true

            // Remote music and live_tv plays during summer must NOT trigger Summer on the Road
            val summerMixedNonVod =
                (1..10).map { i ->
                    val d = (10 + i).toString().padStart(2, '0')
                    timelyPlay(
                        ratingKey = "strk-$i",
                        title = "Road Trip Track $i",
                        stoppedAtIso = "2025-07-${d}T15:00:00Z",
                        mediaType = "track",
                        grandparentTitle = "Artist",
                        watchedSec = 3_600,
                        durationMs = 3_600_000L,
                        location = if (i <= 4) "lan" else "wan",
                    )
                } +
                    (1..6).map { i ->
                        val d = (20 + i).toString().padStart(2, '0')
                        timelyPlay(
                            ratingKey = "sltv-$i",
                            title = "ESPN Live $i",
                            stoppedAtIso = "2025-07-${d}T18:00:00Z",
                            mediaType = "live_tv",
                            grandparentTitle = "ESPN HD",
                            watchedSec = 3_600,
                            durationMs = 3_600_000L,
                            location = if (i <= 2) "lan" else "wan",
                        )
                    }
            val summerRes =
                engine.evaluatePools(
                    TimelyHighlightsContext(
                        today = LocalDate.of(2026, 6, 25),
                        timeZone = utc,
                        allPlays = summerMixedNonVod,
                    ),
                )
            summerRes.window shouldBe CalendarHighlightWindow.EVERGREEN
            summerRes.seasonalCandidates.none { it.kind == "timely_summer_on_the_road" } shouldBe true
            summerRes.evergreenCandidates.none { it.kind == "timely_summer_on_the_road" } shouldBe true

            // Heavy LAN track plays must NOT dilute or suppress genuine VOD Summer on the Road cards
            val summerVodBalanced =
                (1..6).map { i ->
                    timelyPlay(
                        ratingKey = "svod-$i",
                        title = "Summer Film $i",
                        stoppedAtIso = "2025-07-0${i}T20:00:00Z",
                        watchedSec = 3_600,
                        location = if (i <= 3) "wan" else "lan",
                    )
                }
            val heavyLanTracks =
                (1..200).map { i ->
                    timelyPlay(
                        ratingKey = "lantrk-$i",
                        title = "Home Song $i",
                        stoppedAtIso = "2025-08-01T12:00:00Z",
                        mediaType = "track",
                        grandparentTitle = "Artist",
                        watchedSec = 240,
                        durationMs = 240_000L,
                        location = "lan",
                    )
                }
            val summerUndiluted =
                engine.evaluatePools(
                    TimelyHighlightsContext(
                        today = LocalDate.of(2026, 6, 25),
                        timeZone = utc,
                        allPlays = summerVodBalanced + heavyLanTracks,
                    ),
                )
            summerUndiluted.seasonalCandidates.any { it.kind == "timely_summer_on_the_road" } shouldBe true
        }

        test("seasonal highlights strictly outrank general highlights across all rotation seeds and rotate when > 3 qualify") {
            val utc = ZoneId.of("Europe/London")
            val plays =
                listOf(
                    // Prior October ritual (3 years) + last Halloween watch
                    timelyPlay("rk-h1", "Halloween", "2023-10-28T23:00:00Z", year = 1978),
                    timelyPlay("rk-h1", "Halloween", "2024-10-29T23:00:00Z", year = 1978),
                    timelyPlay("rk-h1", "Halloween", "2025-10-31T23:00:00Z", year = 1978),
                    // Midnight scare + Halloween week peak (3 movies Oct 25-Nov 1, 2025) + Horror genre + director
                    timelyPlay("rk-h2", "The Thing", "2025-10-26T02:15:00Z", year = 1982),
                    timelyPlay("rk-h3", "Scream", "2025-10-27T21:00:00Z", year = 1996),
                    // Recent plays that would also qualify evergreen highlights (watch streak + data streamed)
                    *(0..6).map { offset ->
                        val d = LocalDate.of(2026, 10, 15).minusDays(offset.toLong())
                        timelyPlay("rk-rec-$offset", "Recent Film $offset", "${d}T20:00:00Z", year = 2024, bandwidthKbps = 45_000)
                    }.toTypedArray(),
                )
            val meta =
                mapOf(
                    MediaItemKey("srv-1", "rk-h1") to
                        EnrichedMediaMetadata(genres = listOf("Horror"), directors = listOf("John Carpenter")),
                    MediaItemKey("srv-1", "rk-h2") to
                        EnrichedMediaMetadata(genres = listOf("Horror", "Sci-Fi"), directors = listOf("John Carpenter")),
                    MediaItemKey("srv-1", "rk-h3") to
                        EnrichedMediaMetadata(genres = listOf("Thriller"), directors = listOf("Wes Craven")),
                )
            val ctx =
                TimelyHighlightsContext(
                    today = LocalDate.of(2026, 10, 15),
                    timeZone = utc,
                    allPlays = plays,
                    enrichedMetadata = meta,
                )

            val pool = engine.evaluatePools(ctx)
            pool.window shouldBe CalendarHighlightWindow.HALLOWEEN
            pool.seasonalCandidates.size shouldBeGreaterThan 3
            // Seasonal pool has >= 3 distinct non-conflicting items, so evergreen is not even needed
            pool.evergreenCandidates.shouldBeEmpty()

            val distinctSets = LinkedHashSet<List<String>>()
            for (day in 1..60) {
                val seed = highlightsRotationSeed("account:alice", "2026:halloween", "2026-10-$day")
                val res = engine.evaluate(ctx, rotationSeed = seed)
                res.window shouldBe CalendarHighlightWindow.HALLOWEEN
                res.patterns shouldHaveSize 3
                res.patterns.all { it.theme == SeasonTheme.HALLOWEEN } shouldBe true
                val keys = res.patterns.mapNotNull { it.resolvedDedupeKey() }
                keys.distinct() shouldHaveSize keys.size
                distinctSets += res.patterns.map { it.id }
            }
            distinctSets.size shouldBeGreaterThan 1
        }

        test("partial seasonal pool (1-2 seasonal) keeps seasonal slots first and rotates evergreen backfill with maxPerFamily = 1") {
            val today = LocalDate.of(2026, 10, 15)
            val oldAddedMs = Instant.parse("2022-01-01T00:00:00Z").toEpochMilli()
            val plays =
                listOf(
                    // Exactly 1 seasonal Halloween highlight (last year Oct 31 watch, no ritual/genre/week-peak)
                    timelyPlay("rk-last-h", "Poltergeist", "2025-10-31T21:00:00Z", year = 1982),
                    // Prior watch > 2 years ago for Long Time No See (MULTI_YEAR)
                    timelyPlay("rk-ltns", "Inception", "2023-01-10T20:00:00Z", year = 2010),
                    // Recent 30d streak (HABITS), Dust Collector & Director Obsession (LIBRARY_ERA),
                    // and Data Streamed (TELEMETRY)
                    timelyPlay("rk-ltns", "Inception", "2026-10-15T20:00:00Z", year = 2010, addedAtMs = oldAddedMs, bandwidthKbps = 45_000),
                    timelyPlay("rk-n2", "Interstellar", "2026-10-14T20:00:00Z", year = 2014, bandwidthKbps = 45_000),
                    timelyPlay("rk-n3", "Tenet", "2026-10-13T20:00:00Z", year = 2020, bandwidthKbps = 45_000),
                    timelyPlay("rk-n4", "Dunkirk", "2026-10-12T20:00:00Z", year = 2017, bandwidthKbps = 45_000),
                    timelyPlay("rk-n5", "Memento", "2026-10-11T02:30:00Z", year = 2000, bandwidthKbps = 45_000),
                )
            val meta =
                mapOf(
                    MediaItemKey("srv-1", "rk-ltns") to EnrichedMediaMetadata(directors = listOf("Christopher Nolan")),
                    MediaItemKey("srv-1", "rk-n2") to EnrichedMediaMetadata(directors = listOf("Christopher Nolan")),
                    MediaItemKey("srv-1", "rk-n3") to EnrichedMediaMetadata(directors = listOf("Christopher Nolan")),
                )
            val ctx = TimelyHighlightsContext(today = today, timeZone = nyZone, allPlays = plays, enrichedMetadata = meta)
            val pool = engine.evaluatePools(ctx)
            pool.window shouldBe CalendarHighlightWindow.HALLOWEEN
            pool.seasonalCandidates shouldHaveSize 1
            pool.evergreenCandidates.size shouldBeGreaterThan 3

            val backfillCombos = LinkedHashSet<List<String>>()
            for (day in 1..60) {
                val seed = highlightsRotationSeed("account:alice", "2026:halloween", "day-$day")
                val res = engine.evaluate(ctx, rotationSeed = seed)
                res.window shouldBe CalendarHighlightWindow.HALLOWEEN
                res.patterns shouldHaveSize 3
                // Slot 0 is ALWAYS the seasonal highlight — never displaced
                res.patterns.first().kind shouldBe "timely_halloween_last_year"
                res.patterns.first().theme shouldBe SeasonTheme.HALLOWEEN
                // Slots 1..2 are evergreen backfill with distinct families and null theme
                val backfilled = res.patterns.drop(1)
                backfilled.all { it.theme == null } shouldBe true
                backfilled.map { it.family }.distinct() shouldHaveSize backfilled.size
                val keys = res.patterns.mapNotNull { it.resolvedDedupeKey() }
                keys.distinct() shouldHaveSize keys.size
                backfillCombos += backfilled.map { it.id }
            }
            backfillCombos.size shouldBeGreaterThan 1
        }

        test("selectStratifiedHighlights enforces weighted preference, determinism, diversity, dedupe, and small-pool stability") {
            fun candidate(
                id: String,
                family: PatternFamily,
                score: Double,
                theme: SeasonTheme? = null,
                dedupeKey: String? = null,
            ): WrappedPatternCandidate =
                WrappedPatternCandidate(
                    id = id,
                    kind = id,
                    family = family,
                    theme = theme,
                    surpriseScore = score,
                    headline = id,
                    subtitle = id,
                    metricLabel = id,
                    dedupeKey = dedupeKey,
                )

            // 1. Pools of 0..3 non-conflicting items return deterministically without shuffling churn
            val smallThree =
                listOf(
                    candidate("b", PatternFamily.HABITS, 80.0),
                    candidate("a", PatternFamily.MULTI_YEAR, 90.0),
                    candidate("c", PatternFamily.TELEMETRY, 70.0),
                )
            for (bucket in 1..25) {
                val seed = highlightsRotationSeed("u1", "2026-05:evergreen", "2026-05-$bucket")
                selectStratifiedHighlights(
                    seasonalCandidates = emptyList<WrappedPatternCandidate>(),
                    evergreenCandidates = emptyList(),
                    maxCards = 3,
                    rotationSeed = seed,
                    idOf = { it.id },
                    familyOf = { it.family.code },
                    scoreOf = { it.surpriseScore },
                    dedupeKeyOf = { it.resolvedDedupeKey() },
                ).shouldBeEmpty()

                val pickedThree =
                    selectStratifiedHighlights(
                        seasonalCandidates = emptyList(),
                        evergreenCandidates = smallThree,
                        maxCards = 3,
                        rotationSeed = seed,
                        idOf = { it.id },
                        familyOf = { it.family.code },
                        scoreOf = { it.surpriseScore },
                        dedupeKeyOf = { it.resolvedDedupeKey() },
                    )
                pickedThree.map { it.id } shouldBe listOf("a", "b", "c")
            }

            // 2. Weighted sampling favors high-scoring candidates while still surfacing lower-scoring ones,
            //    respecting maxPerFamily = 1 and cross-tier dedupeKey uniqueness
            val seasonalConflict =
                listOf(
                    candidate("s1", PatternFamily.SEASONAL, 92.0, SeasonTheme.FESTIVE, dedupeKey = "movie:elf"),
                    candidate("s2", PatternFamily.SEASONAL, 84.0, SeasonTheme.FESTIVE, dedupeKey = "movie:elf"),
                )
            val evergreenRich =
                listOf(
                    candidate("e-dup", PatternFamily.HABITS, 99.0, dedupeKey = "movie:elf"),
                    candidate("e-high", PatternFamily.HABITS, 95.0, dedupeKey = "movie:a"),
                    candidate("e-mid", PatternFamily.HABITS, 78.0, dedupeKey = "movie:b"),
                    candidate("e-low", PatternFamily.HABITS, 50.0, dedupeKey = "movie:c"),
                    candidate("e-lib-1", PatternFamily.LIBRARY_ERA, 88.0, dedupeKey = "movie:d"),
                    candidate("e-lib-2", PatternFamily.LIBRARY_ERA, 72.0, dedupeKey = "movie:e"),
                    candidate("e-my-1", PatternFamily.MULTI_YEAR, 86.0, dedupeKey = "movie:f"),
                    candidate("e-tel-1", PatternFamily.TELEMETRY, 65.0, dedupeKey = null),
                )

            val counts = HashMap<String, Int>()
            val sameSeedFirst =
                selectStratifiedHighlights(
                    seasonalCandidates = seasonalConflict,
                    evergreenCandidates = evergreenRich,
                    maxCards = 3,
                    rotationSeed = highlightsRotationSeed("account:bob", "2026:festive", "2026-12-10"),
                    idOf = { it.id },
                    familyOf = { it.family.code },
                    scoreOf = { it.surpriseScore },
                    dedupeKeyOf = { it.resolvedDedupeKey() },
                )
            val sameSeedSecond =
                selectStratifiedHighlights(
                    seasonalCandidates = seasonalConflict.reversed(),
                    evergreenCandidates = evergreenRich.reversed(),
                    maxCards = 3,
                    rotationSeed = highlightsRotationSeed("account:bob", "2026:festive", "2026-12-10"),
                    idOf = { it.id },
                    familyOf = { it.family.code },
                    scoreOf = { it.surpriseScore },
                    dedupeKeyOf = { it.resolvedDedupeKey() },
                )
            // Deterministic & input-order independent for the same seed
            sameSeedSecond.map { it.id } shouldBe sameSeedFirst.map { it.id }

            for (i in 1..300) {
                val seed = highlightsRotationSeed("account:bob", "2026:festive", "bucket-$i")
                val chosen =
                    selectStratifiedHighlights(
                        seasonalCandidates = seasonalConflict,
                        evergreenCandidates = evergreenRich,
                        maxCards = 3,
                        rotationSeed = seed,
                        idOf = { it.id },
                        familyOf = { it.family.code },
                        scoreOf = { it.surpriseScore },
                        dedupeKeyOf = { it.resolvedDedupeKey() },
                    )
                chosen shouldHaveSize 3
                // Exactly 1 seasonal (s1 or s2 share dedupeKey "movie:elf"), strictly in slot 0
                setOf("s1", "s2") shouldContain chosen.first().id
                // e-dup shares dedupeKey "movie:elf" with seasonal -> MUST NEVER appear
                chosen.none { it.id == "e-dup" } shouldBe true
                // Evergreen backfill enforces maxPerFamily = 1
                val evergreenChosen = chosen.drop(1)
                evergreenChosen.map { it.family }.distinct() shouldHaveSize evergreenChosen.size
                // Global dedupeKey uniqueness
                val keys = chosen.mapNotNull { it.resolvedDedupeKey() }
                keys.distinct() shouldHaveSize keys.size
                chosen.forEach { counts[it.id] = (counts[it.id] ?: 0) + 1 }
            }

            // Score-weighted bias: e-high (95.0) appears more often than e-low (50.0), while e-low still surfaces
            (counts["e-high"] ?: 0) shouldBeGreaterThan (counts["e-low"] ?: 0)
            (counts["e-low"] ?: 0) shouldBeGreaterThan 0
            (counts["s1"] ?: 0) shouldBeGreaterThan (counts["s2"] ?: 0)
            (counts["s2"] ?: 0) shouldBeGreaterThan 0

            // 3. Non-finite scores & maxCards <= 0 handled cleanly
            selectStratifiedHighlights(
                seasonalCandidates = listOf(candidate("nan", PatternFamily.SEASONAL, Double.NaN, SeasonTheme.FESTIVE)),
                evergreenCandidates = emptyList(),
                maxCards = 0,
                rotationSeed = 42L,
                idOf = { it.id },
                familyOf = { it.family.code },
                scoreOf = { it.surpriseScore },
                dedupeKeyOf = { it.resolvedDedupeKey() },
            ).shouldBeEmpty()
        }

        test("deduplicates year-tagged movies consistently between explicit dedupeKey and mediaRef fallback during rotation") {
            val today = LocalDate.of(2026, 10, 15)
            // Halloween (1978) triggers seasonal Last Halloween (explicit dedupeKey with year)
            // AND evergreen Night Owl (dedupeKey = null, mediaRef with year = 1978)
            val plays =
                listOf(
                    timelyPlay("rk-h1", "Halloween", "2025-10-31T21:00:00Z", year = 1978),
                    // 02:30 EDT = 06:30 UTC -> triggers NightOwlDetector on Halloween (1978)
                    timelyPlay("rk-h1", "Halloween", "2026-10-14T06:30:00Z", year = 1978, bandwidthKbps = 45_000),
                    // Additional plays so DataStreamed qualifies as an alternative evergreen backfill
                    timelyPlay("rk-m2", "Alien", "2026-10-13T18:00:00Z", year = 1979, bandwidthKbps = 45_000),
                )
            val ctx = TimelyHighlightsContext(today = today, timeZone = nyZone, allPlays = plays)
            val pool = engine.evaluatePools(ctx)
            pool.seasonalCandidates.any { it.kind == "timely_halloween_last_year" } shouldBe true
            pool.evergreenCandidates.any { it.kind == "night_owl" } shouldBe true

            for (day in 1..40) {
                val seed = highlightsRotationSeed("account:alice", "2026:halloween", "2026-10-$day")
                val res = engine.evaluate(ctx, rotationSeed = seed)
                res.patterns.first().kind shouldBe "timely_halloween_last_year"
                // Night Owl on the exact same movie "Halloween (1978)" must NEVER co-appear with Last Halloween
                res.patterns.none { it.kind == "night_owl" } shouldBe true
            }

            // Distinct movies sharing a title across different years must keep distinct dedupe keys
            val dune1984 =
                WrappedPatternCandidate(
                    id = "c1",
                    kind = "night_owl",
                    family = PatternFamily.HABITS,
                    surpriseScore = 85.0,
                    headline = "Dune 1984",
                    subtitle = "1984",
                    metricLabel = "1984",
                    mediaRef = WrappedPatternMediaRef("srv-1", "rk-1984", "movie", "Dune", 1984),
                )
            val dune2021 =
                WrappedPatternCandidate(
                    id = "c2",
                    kind = "dust_collector",
                    family = PatternFamily.LIBRARY_ERA,
                    surpriseScore = 84.0,
                    headline = "Dune 2021",
                    subtitle = "2021",
                    metricLabel = "2021",
                    mediaRef = WrappedPatternMediaRef("srv-1", "rk-2021", "movie", "Dune", 2021),
                )
            val bothDunes =
                selectStratifiedHighlights(
                    seasonalCandidates = emptyList(),
                    evergreenCandidates = listOf(dune1984, dune2021),
                    maxCards = 3,
                    rotationSeed = 123L,
                    idOf = { it.id },
                    familyOf = { it.family.code },
                    scoreOf = { it.surpriseScore },
                    dedupeKeyOf = { it.resolvedDedupeKey() },
                )
            bothDunes.map { it.id } shouldBe listOf("c1", "c2")
        }

        test("Festive tweaks guard partial-year lift, expand ritual & binge, prefer Christmas movies, and prioritize Dec cozy picks") {
            val utc = ZoneId.of("Europe/London")

            // 1. Partial-year guard: only 2 non-Dec months in 2025 must NOT trigger December Cozy Surge
            val partialYearPlays =
                listOf(
                    timelyPlay("py-1", "Nov Movie", "2025-11-10T20:00:00Z", watchedSec = 7_200),
                    timelyPlay("py-2", "Oct Movie", "2025-10-10T20:00:00Z", watchedSec = 7_200),
                    timelyPlay("py-3", "Dec Movie", "2025-12-10T20:00:00Z", watchedSec = 21_600, durationMs = 21_600_000L),
                )
            val partialPool = engine.evaluatePools(TimelyHighlightsContext(LocalDate.of(2026, 12, 8), utc, allPlays = partialYearPlays))
            partialPool.seasonalCandidates.none { it.kind == "timely_festive_december_lift" } shouldBe true

            // 2. Early-Dec ritual (Dec 1-9) incl. current year, movie-preferring Christmas, and current-Dec binge
            val richPlays =
                listOf(
                    // Early-December ritual across 2025 + 2026
                    timelyPlay("rit-1", "Klaus", "2025-12-03T20:00:00Z", year = 2019, watchedSec = 5_800),
                    timelyPlay("rit-1", "Klaus", "2026-12-04T20:00:00Z", year = 2019, watchedSec = 5_800),
                    // Christmas 2025: watched movie earlier + short sitcom episode later -> movie must win
                    timelyPlay("xmas-mov", "Home Alone", "2025-12-25T15:00:00Z", year = 1990, watchedSec = 6_200, durationMs = 6_200_000L),
                    timelyPlay(
                        "xmas-ep",
                        "Holiday Special",
                        "2025-12-25T22:00:00Z",
                        mediaType = "episode",
                        grandparentTitle = "The Office",
                        watchedSec = 1_300,
                        durationMs = 1_300_000L,
                    ),
                    // Current-December binge on Dec 6, 2026 (>= 3 plays, >= 4h)
                    timelyPlay("cb-1", "Paddington", "2026-12-06T12:00:00Z", year = 2014, watchedSec = 5_400),
                    timelyPlay("cb-2", "Paddington 2", "2026-12-06T15:00:00Z", year = 2017, watchedSec = 5_400),
                    timelyPlay("cb-3", "Toy Story", "2026-12-06T18:00:00Z", year = 1995, watchedSec = 5_400),
                )
            val cozyMeta =
                mapOf(
                    MediaItemKey("srv-1", "rit-1") to EnrichedMediaMetadata(genres = listOf("Animation", "Family")),
                    MediaItemKey("srv-1", "cb-1") to EnrichedMediaMetadata(genres = listOf("Family", "Comedy")),
                    MediaItemKey("srv-1", "cb-2") to EnrichedMediaMetadata(genres = listOf("Family", "Comedy")),
                    MediaItemKey("srv-1", "cb-3") to EnrichedMediaMetadata(genres = listOf("Animation")),
                )
            val richPool =
                engine.evaluatePools(
                    TimelyHighlightsContext(LocalDate.of(2026, 12, 8), utc, allPlays = richPlays, enrichedMetadata = cozyMeta),
                )

            val ritual = richPool.seasonalCandidates.first { it.kind == "timely_festive_ritual" }
            ritual.headline shouldBe "Every December: Klaus"
            ritual.subtitle shouldContain "2025, 2026"

            val xmas = richPool.seasonalCandidates.first { it.kind == "timely_festive_christmas" }
            xmas.headline shouldBe "Christmas Day Watch: Home Alone"

            val binge = richPool.seasonalCandidates.first { it.kind == "timely_festive_dec_binge" }
            binge.subtitle shouldContain "Dec 6, 2026"

            val cozy = richPool.seasonalCandidates.first { it.kind == "timely_festive_cozy_genre" }
            cozy.subtitle shouldContain "Across Decembers"
            // Klaus was watched twice so it leads the sample titles (most-watched/most-recent, not oldest)
            cozy.subtitle shouldContain "Klaus"

            // 3. No arbitrary non-cozy studio fallback ("timely_festive_studio" removed)
            val grittyPlays =
                (1..4).map { i ->
                    timelyPlay("grit-$i", "Thriller $i", "2026-06-0${i}T20:00:00Z")
                }
            val grittyMeta =
                (1..4).associate { i ->
                    MediaItemKey("srv-1", "grit-$i") to EnrichedMediaMetadata(genres = listOf("Thriller"), studio = "A24")
                }
            val grittyPool =
                engine.evaluatePools(
                    TimelyHighlightsContext(LocalDate.of(2026, 12, 8), utc, allPlays = grittyPlays, enrichedMetadata = grittyMeta),
                )
            grittyPool.seasonalCandidates.shouldBeEmpty()
            grittyPool.window shouldBe CalendarHighlightWindow.EVERGREEN
        }

        test("Festive window emits Holiday Cozy Week record (Dec 23-Jan 1) and LAN/WAN-guarded Holiday Travel Streaming") {
            val utc = ZoneId.of("Europe/London")
            val plays =
                listOf(
                    // Prior Holiday Cozy Week 2025 (Dec 23 - Jan 1): 4 plays totaling 10h, including WAN holiday travel
                    timelyPlay(
                        "hcw-1",
                        "LOTR Fellowship",
                        "2025-12-23T18:00:00Z",
                        startedAtIso = "2025-12-23T15:00:00Z",
                        watchedSec = 10_800,
                        durationMs = 10_800_000L,
                        location = "wan",
                    ),
                    timelyPlay(
                        "hcw-2",
                        "LOTR Two Towers",
                        "2025-12-26T18:00:00Z",
                        startedAtIso = "2025-12-26T15:00:00Z",
                        watchedSec = 10_800,
                        durationMs = 10_800_000L,
                        location = "lan",
                    ),
                    timelyPlay(
                        "hcw-3",
                        "LOTR Return",
                        "2025-12-29T18:00:00Z",
                        startedAtIso = "2025-12-29T15:00:00Z",
                        watchedSec = 10_800,
                        durationMs = 10_800_000L,
                        location = "lan",
                    ),
                    timelyPlay(
                        "hcw-4",
                        "New Year Film",
                        "2026-01-01T16:00:00Z",
                        startedAtIso = "2026-01-01T14:00:00Z",
                        watchedSec = 7_200,
                        durationMs = 7_200_000L,
                        location = "lan",
                    ),
                    // Balanced LAN baseline so hasBalancedLanWanTelemetry returns true
                    timelyPlay("lan-1", "Home Film 1", "2026-05-01T20:00:00Z", location = "lan"),
                    timelyPlay("lan-2", "Home Film 2", "2026-06-01T20:00:00Z", location = "lan"),
                    timelyPlay("lan-3", "Home Film 3", "2026-07-01T20:00:00Z", location = "lan"),
                )

            val pool = engine.evaluatePools(TimelyHighlightsContext(LocalDate.of(2026, 12, 8), utc, allPlays = plays))
            pool.window shouldBe CalendarHighlightWindow.FESTIVE

            val cozyWeek = pool.seasonalCandidates.first { it.kind == "timely_festive_cozy_week" }
            cozyWeek.headline shouldBe "Holiday Cozy Week (2025)"
            cozyWeek.subtitle shouldContain "11.0h across 4 plays between Dec 23 and Jan 1"
            cozyWeek.eyebrow shouldBe "Festive Season"
            cozyWeek.theme shouldBe SeasonTheme.FESTIVE

            val travel = pool.seasonalCandidates.first { it.kind == "timely_festive_away_from_home" }
            travel.headline shouldBe "Holiday Travel Streaming"
            travel.eyebrow shouldBe "On the Road"
            travel.metricLabel shouldBe "3h remote"
            travel.theme shouldBe SeasonTheme.FESTIVE

            // Remote-only viewer (zero LAN plays) must NOT trigger Holiday Travel Streaming
            val wanOnlyPlays = plays.map { it.copy(location = "wan") }
            val wanOnlyPool = engine.evaluatePools(TimelyHighlightsContext(LocalDate.of(2026, 12, 8), utc, allPlays = wanOnlyPlays))
            wanOnlyPool.seasonalCandidates.none { it.kind == "timely_festive_away_from_home" } shouldBe true

            // Remote WAN track & live_tv plays in late December must NOT trigger Holiday Travel Streaming
            val nonVodFestivePlays =
                (1..6).map { i ->
                    timelyPlay(
                        ratingKey = "f-trk-$i",
                        title = "Holiday Track $i",
                        stoppedAtIso = "2025-12-${20 + i}T14:00:00Z",
                        mediaType = "track",
                        grandparentTitle = "Artist",
                        watchedSec = 3_600,
                        durationMs = 3_600_000L,
                        location = if (i <= 2) "lan" else "wan",
                    )
                } +
                    (1..4).map { i ->
                        timelyPlay(
                            ratingKey = "f-ltv-$i",
                            title = "Bowl Game $i",
                            stoppedAtIso = "2025-12-${24 + i}T18:00:00Z",
                            mediaType = "live_tv",
                            grandparentTitle = "ESPN HD",
                            watchedSec = 3_600,
                            durationMs = 3_600_000L,
                            location = "wan",
                        )
                    }
            val nonVodFestivePool =
                engine.evaluatePools(TimelyHighlightsContext(LocalDate.of(2026, 12, 8), utc, allPlays = nonVodFestivePlays))
            nonVodFestivePool.seasonalCandidates.none { it.kind == "timely_festive_away_from_home" } shouldBe true

            // Heavy LAN track volume must NOT dilute or suppress genuine VOD Holiday Travel Streaming
            val heavyLanFestiveTracks =
                (1..200).map { i ->
                    timelyPlay(
                        ratingKey = "f-lan-trk-$i",
                        title = "Home Song $i",
                        stoppedAtIso = "2026-04-01T12:00:00Z",
                        mediaType = "track",
                        grandparentTitle = "Artist",
                        watchedSec = 240,
                        durationMs = 240_000L,
                        location = "lan",
                    )
                }
            val undilutedFestivePool =
                engine.evaluatePools(TimelyHighlightsContext(LocalDate.of(2026, 12, 8), utc, allPlays = plays + heavyLanFestiveTracks))
            undilutedFestivePool.seasonalCandidates.any { it.kind == "timely_festive_away_from_home" } shouldBe true
        }

        test("Evergreen highlights honor pre-aggregated priorSummary for AllTimeMilestone, LongTimeNoSee, and MultiYearSlowBurn") {
            val today = LocalDate.of(2026, 5, 15)
            val recentPlays =
                listOf(
                    timelyPlay("rk-ltns", "Inception", "2026-05-10T20:00:00Z", year = 2010),
                    timelyPlay(
                        ratingKey = "rk-sb-ep",
                        title = "Season 3 Finale",
                        stoppedAtIso = "2026-05-12T20:00:00Z",
                        mediaType = "episode",
                        grandparentTitle = "Slow Burn Show",
                        parentIndex = 3,
                        mediaIndex = 10,
                    ),
                )
            val priorSummary =
                PriorHistoryPatternSummary(
                    hasAnyPriorPlays = true,
                    completedMovieCount = 99,
                    completedEpisodeCount = 10,
                    totalWatchedDurationSec = 36_000L,
                    titlesByKey =
                        mapOf(
                            "movie:inception\u001F2010" to
                                PriorTitlePatternSummary(
                                    mediaType = "movie",
                                    mediaKey = "inception\u001F2010",
                                    latestCompletedAtMs = Instant.parse("2022-01-10T20:00:00Z").toEpochMilli(),
                                ),
                            "show:slow burn show" to
                                PriorTitlePatternSummary(
                                    mediaType = "show",
                                    mediaKey = "slow burn show",
                                    episodeProgressYears = setOf(2023, 2024),
                                    maxSeason = 2,
                                    maxEpisode = 8,
                                ),
                        ),
                )

            val pool =
                engine.evaluatePools(
                    TimelyHighlightsContext(
                        today = today,
                        timeZone = nyZone,
                        allPlays = recentPlays,
                        priorSummary = priorSummary,
                    ),
                )
            pool.window shouldBe CalendarHighlightWindow.EVERGREEN
            pool.evergreenCandidates.any { it.kind == "all_time_milestone" && it.headline.contains("100th Movie") } shouldBe true
            pool.evergreenCandidates.any { it.kind == "long_time_no_see" && it.headline.contains("Inception") } shouldBe true
            pool.evergreenCandidates.any { it.kind == "multi_year_slow_burn" && it.headline.contains("Slow Burn Show") } shouldBe true
        }
    })
