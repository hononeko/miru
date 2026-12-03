package app.hononeko.miru.analytics.patterns

import app.hononeko.miru.persistence.model.PersonalPatternPlayRow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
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
                    timelyPlay("rk-f3", "Spring Film", "2025-04-10T20:00:00Z", year = 2020, watchedSec = 3_600),
                    timelyPlay("rk-f4", "Summer Film", "2024-07-10T20:00:00Z", year = 2020, watchedSec = 3_600),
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

            // Remote music plays during summer still qualify for Summer on the Road (requires balanced LAN/WAN telemetry)
            val summerMixedTracks =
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
                }
            val summerRes =
                engine.evaluate(
                    TimelyHighlightsContext(
                        today = LocalDate.of(2026, 6, 25),
                        timeZone = utc,
                        allPlays = summerMixedTracks,
                    ),
                )
            summerRes.window shouldBe CalendarHighlightWindow.SUMMER
            summerRes.patterns.any { it.kind == "timely_summer_on_the_road" } shouldBe true
        }
    })
