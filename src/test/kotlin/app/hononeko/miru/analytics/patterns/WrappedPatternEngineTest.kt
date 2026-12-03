package app.hononeko.miru.analytics.patterns

import app.hononeko.miru.analytics.rollup.MILLIS_PER_UTC_DAY
import app.hononeko.miru.analytics.rollup.rollupUtcDay
import app.hononeko.miru.persistence.model.MovieImportDayBucket
import app.hononeko.miru.persistence.model.PersonalPatternPlayRow
import app.hononeko.miru.persistence.model.PriorMediaPlayRow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.doubles.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.ZoneOffset

private fun epochMs(
    isoLocalDateTime: String,
    zone: ZoneId = ZoneOffset.UTC,
): Long = LocalDateTime.parse(isoLocalDateTime).atZone(zone).toInstant().toEpochMilli()

@Suppress("LongParameterList")
private fun moviePlay(
    title: String,
    stoppedAtMs: Long,
    year: Int? = 2020,
    ratingKey: String = "rk-${title.lowercase().replace(' ', '-')}",
    serverId: String = "srv-1",
    durationMs: Long = 7_200_000L,
    watchedDurationSec: Int = 7_000,
    pausedDurationSec: Int = 0,
    completionPercent: Double = 97.0,
    isWatched: Boolean = true,
    bandwidthKbps: Int? = null,
    addedAtMs: Long? = null,
    cachedSectionKey: String? = "sec-movies",
    fileSizeBytes: Long? = null,
    startedAtMs: Long = stoppedAtMs - watchedDurationSec * 1_000L,
): PersonalPatternPlayRow =
    PersonalPatternPlayRow(
        serverId = serverId,
        ratingKey = ratingKey,
        mediaType = "movie",
        title = title,
        parentTitle = null,
        grandparentTitle = null,
        parentIndex = null,
        mediaIndex = null,
        year = year,
        thumbPath = "/thumb/$ratingKey",
        durationMs = durationMs,
        watchedDurationSec = watchedDurationSec,
        pausedDurationSec = pausedDurationSec,
        completionPercent = completionPercent,
        isWatched = isWatched,
        bandwidthKbps = bandwidthKbps,
        startedAtMs = startedAtMs,
        stoppedAtMs = stoppedAtMs,
        addedAtMs = addedAtMs,
        cachedSectionKey = cachedSectionKey,
        fileSizeBytes = fileSizeBytes,
    )

private fun episodePlay(
    showTitle: String,
    season: Int,
    episode: Int,
    stoppedAtMs: Long,
    ratingKey: String = "ep-${showTitle.lowercase().replace(' ', '-')}-s${season}e$episode",
    serverId: String = "srv-1",
    durationMs: Long = 2_700_000L,
    watchedDurationSec: Int = 2_600,
    isWatched: Boolean = true,
    bandwidthKbps: Int? = null,
    startedAtMs: Long = stoppedAtMs - watchedDurationSec * 1_000L,
): PersonalPatternPlayRow =
    PersonalPatternPlayRow(
        serverId = serverId,
        ratingKey = ratingKey,
        mediaType = "episode",
        title = "Episode $episode",
        parentTitle = "Season $season",
        grandparentTitle = showTitle,
        parentIndex = season,
        mediaIndex = episode,
        year = 2022,
        thumbPath = "/thumb/$ratingKey",
        durationMs = durationMs,
        watchedDurationSec = watchedDurationSec,
        pausedDurationSec = 0,
        completionPercent = if (isWatched) 96.0 else 40.0,
        isWatched = isWatched,
        bandwidthKbps = bandwidthKbps,
        startedAtMs = startedAtMs,
        stoppedAtMs = stoppedAtMs,
    )

private fun priorMovie(
    title: String,
    stoppedAtMs: Long,
    year: Int? = 2020,
    isWatched: Boolean = true,
): PriorMediaPlayRow =
    PriorMediaPlayRow(
        mediaType = "movie",
        title = title,
        grandparentTitle = null,
        year = year,
        parentIndex = null,
        mediaIndex = null,
        durationMs = 7_200_000L,
        watchedDurationSec = 7_000,
        isWatched = isWatched,
        stoppedAtMs = stoppedAtMs,
    )

private fun priorEpisode(
    showTitle: String,
    season: Int,
    episode: Int,
    stoppedAtMs: Long,
    isWatched: Boolean = true,
): PriorMediaPlayRow =
    PriorMediaPlayRow(
        mediaType = "episode",
        title = "Episode $episode",
        grandparentTitle = showTitle,
        year = 2021,
        parentIndex = season,
        mediaIndex = episode,
        durationMs = 2_700_000L,
        watchedDurationSec = 2_600,
        isWatched = isWatched,
        stoppedAtMs = stoppedAtMs,
    )

class WrappedPatternEngineTest :
    FunSpec({
        test("inferHemisphere maps Northern, Southern, equatorial, and UTC/null zones accurately") {
            inferHemisphere(null) shouldBe Hemisphere.UNKNOWN
            inferHemisphere(ZoneOffset.UTC) shouldBe Hemisphere.UNKNOWN
            inferHemisphere(ZoneId.of("UTC")) shouldBe Hemisphere.UNKNOWN
            inferHemisphere(ZoneId.of("Etc/UTC")) shouldBe Hemisphere.UNKNOWN
            inferHemisphere(ZoneId.of("Asia/Singapore")) shouldBe Hemisphere.UNKNOWN
            inferHemisphere(ZoneId.of("Africa/Nairobi")) shouldBe Hemisphere.UNKNOWN
            inferHemisphere(ZoneId.of("+02:00")) shouldBe Hemisphere.UNKNOWN

            inferHemisphere(ZoneId.of("America/New_York")) shouldBe Hemisphere.NORTHERN
            inferHemisphere(ZoneId.of("Europe/London")) shouldBe Hemisphere.NORTHERN
            inferHemisphere(ZoneId.of("Asia/Tokyo")) shouldBe Hemisphere.NORTHERN

            inferHemisphere(ZoneId.of("Australia/Sydney")) shouldBe Hemisphere.SOUTHERN
            inferHemisphere(ZoneId.of("Pacific/Auckland")) shouldBe Hemisphere.SOUTHERN
            inferHemisphere(ZoneId.of("America/Sao_Paulo")) shouldBe Hemisphere.SOUTHERN
            inferHemisphere(ZoneId.of("America/Argentina/Buenos_Aires")) shouldBe Hemisphere.SOUTHERN
            inferHemisphere(ZoneId.of("America/Santiago")) shouldBe Hemisphere.SOUTHERN
            inferHemisphere(ZoneId.of("Africa/Johannesburg")) shouldBe Hemisphere.SOUTHERN
        }

        test("WrappedPatternEngine caps at 6 cards, enforces max 2 per family, deduplicates media, and exposes enrichedMetadata") {
            val metadataDetector =
                WrappedPatternDetector { ctx ->
                    val meta = ctx.enrichedMetadata[MediaItemKey("srv-1", "rk-dune")]
                    if (meta != null && "Sci-Fi" in meta.genres) {
                        listOf(
                            WrappedPatternCandidate(
                                id = "meta_genre_hook",
                                kind = "meta_genre_hook",
                                family = PatternFamily.TELEMETRY,
                                surpriseScore = 99.0,
                                headline = "Sci-Fi Devotee",
                                subtitle = "Directed by ${meta.directors.first()}",
                                metricLabel = "Sci-Fi",
                            ),
                        )
                    } else {
                        emptyList()
                    }
                }
            val duneRef = WrappedPatternMediaRef("srv-1", "rk-1", "movie", "Dune")
            val syntheticDetector =
                WrappedPatternDetector {
                    listOf(
                        WrappedPatternCandidate("h1", "k", PatternFamily.HABITS, null, 95.0, "H1", "s", "m", duneRef),
                        // Duplicate title "Dune" should be skipped even in another family
                        WrappedPatternCandidate("m1", "k", PatternFamily.MULTI_YEAR, null, 94.0, "M1", "s", "m", duneRef),
                        WrappedPatternCandidate("h2", "k", PatternFamily.HABITS, null, 93.0, "H2", "s", "m"),
                        // 3rd card in HABITS should be skipped by max-2-per-family cap
                        WrappedPatternCandidate("h3", "k", PatternFamily.HABITS, null, 92.0, "H3", "s", "m"),
                        WrappedPatternCandidate("s1", "k", PatternFamily.SEASONAL, SeasonTheme.WINTER, 91.0, "S1", "s", "m"),
                        WrappedPatternCandidate("s2", "k", PatternFamily.SEASONAL, SeasonTheme.SUMMER, 90.0, "S2", "s", "m"),
                        WrappedPatternCandidate("e1", "k", PatternFamily.LIBRARY_ERA, null, 89.0, "E1", "s", "m"),
                        WrappedPatternCandidate("e2", "k", PatternFamily.LIBRARY_ERA, null, 88.0, "E2", "s", "m"),
                    )
                }

            val engine = WrappedPatternEngine(detectors = listOf(metadataDetector, syntheticDetector))
            val ctx =
                WrappedPatternContext(
                    year = 2025,
                    timeZone = ZoneId.of("America/New_York"),
                    plays = listOf(moviePlay("Dune", epochMs("2025-05-01T20:00:00"), ratingKey = "rk-dune")),
                    enrichedMetadata =
                        mapOf(
                            MediaItemKey("srv-1", "rk-dune") to
                                EnrichedMediaMetadata(
                                    genres = listOf("Sci-Fi"),
                                    directors = listOf("Denis Villeneuve"),
                                    studio = "Warner Bros.",
                                ),
                        ),
                )

            val selected = engine.evaluate(ctx)
            selected shouldHaveSize 6
            selected.map { it.id } shouldContainExactly listOf("meta_genre_hook", "h1", "h2", "s1", "s2", "e1")
        }

        test("candidateBulkImportDayBuckets collects Instant Watch and Dust Collector movie days only") {
            val playTime = epochMs("2025-06-15T20:00:00")
            val instantAdded = playTime - 2 * MILLIS_PER_UTC_DAY
            val middleAdded = playTime - 60 * MILLIS_PER_UTC_DAY
            val dustAdded = playTime - 400 * MILLIS_PER_UTC_DAY
            val buckets =
                WrappedPatternEngine.candidateBulkImportDayBuckets(
                    listOf(
                        moviePlay("Instant", playTime, addedAtMs = instantAdded),
                        moviePlay("Middle", playTime, addedAtMs = middleAdded),
                        moviePlay("Dust", playTime, addedAtMs = dustAdded),
                        episodePlay("Show", 1, 1, playTime),
                    ),
                )
            buckets shouldContain MovieImportDayBucket("srv-1", "sec-movies", rollupUtcDay(instantAdded))
            buckets shouldContain MovieImportDayBucket("srv-1", "sec-movies", rollupUtcDay(dustAdded))
            buckets shouldHaveSize 2
        }

        test("AnnualRitualDetector classifies festive, halloween, valentines, new_year, and custom rituals") {
            val festiveCtx =
                WrappedPatternContext(
                    year = 2025,
                    timeZone = ZoneId.of("America/New_York"),
                    plays = listOf(moviePlay("Die Hard", epochMs("2025-12-24T22:00:00"), year = 1988)),
                    priorPlays = listOf(priorMovie("Die Hard", epochMs("2024-12-23T22:00:00"), year = 1988)),
                )
            val festive = AnnualRitualDetector.detect(festiveCtx).single()
            festive.kind shouldBe "annual_ritual"
            festive.theme shouldBe SeasonTheme.FESTIVE
            festive.headline shouldContain "Die Hard"

            val halloweenCtx =
                WrappedPatternContext(
                    year = 2025,
                    timeZone = ZoneId.of("America/New_York"),
                    plays = listOf(moviePlay("Hocus Pocus", epochMs("2025-10-31T21:00:00"), year = 1993)),
                    priorPlays = listOf(priorMovie("Hocus Pocus", epochMs("2024-10-30T21:00:00"), year = 1993)),
                )
            AnnualRitualDetector.detect(halloweenCtx).single().theme shouldBe SeasonTheme.HALLOWEEN

            val valentinesCtx =
                WrappedPatternContext(
                    year = 2025,
                    timeZone = ZoneId.of("America/New_York"),
                    plays = listOf(moviePlay("Before Sunrise", epochMs("2025-02-14T21:00:00"), year = 1995)),
                    priorPlays = listOf(priorMovie("Before Sunrise", epochMs("2024-02-14T21:00:00"), year = 1995)),
                )
            AnnualRitualDetector.detect(valentinesCtx).single().theme shouldBe SeasonTheme.VALENTINES

            val nyeCtx =
                WrappedPatternContext(
                    year = 2025,
                    timeZone = ZoneId.of("America/New_York"),
                    plays = listOf(moviePlay("When Harry Met Sally", epochMs("2025-12-31T23:30:00"), year = 1989)),
                    priorPlays = listOf(priorMovie("When Harry Met Sally", epochMs("2024-12-31T23:00:00"), year = 1989)),
                )
            AnnualRitualDetector.detect(nyeCtx).single().theme shouldBe SeasonTheme.NEW_YEAR

            val customCtx =
                WrappedPatternContext(
                    year = 2025,
                    timeZone = ZoneId.of("America/New_York"),
                    plays = listOf(moviePlay("Jaws", epochMs("2025-07-04T21:00:00"), year = 1975)),
                    priorPlays =
                        listOf(
                            priorMovie("Jaws", epochMs("2024-07-10T21:00:00"), year = 1975),
                            priorMovie("Jaws", epochMs("2023-06-28T21:00:00"), year = 1975),
                        ),
                )
            val custom = AnnualRitualDetector.detect(customCtx).single()
            custom.theme.shouldBeNull()
            custom.metricLabel shouldBe "3 years running"
        }

        test("PeakSeasonDetector respects Northern, Southern, and Unknown hemispheres") {
            val plays =
                buildList {
                    // 25h in DJF, 6h in MAM, 6h in JJA, 6h in SON => 43h total, 58% in DJF, 4.1x quietest
                    val djf = epochMs("2025-01-10T20:00:00")
                    val mam = epochMs("2025-04-10T20:00:00")
                    val jja = epochMs("2025-07-10T20:00:00")
                    val son = epochMs("2025-10-10T20:00:00")
                    repeat(25) { i -> add(episodePlay("Winter Show", 1, i + 1, djf + i * 3_600_000L, watchedDurationSec = 3_600)) }
                    repeat(6) { i -> add(episodePlay("Spring Show", 1, i + 1, mam + i * 3_600_000L, watchedDurationSec = 3_600)) }
                    repeat(6) { i -> add(episodePlay("Summer Show", 1, i + 1, jja + i * 3_600_000L, watchedDurationSec = 3_600)) }
                    repeat(6) { i -> add(episodePlay("Autumn Show", 1, i + 1, son + i * 3_600_000L, watchedDurationSec = 3_600)) }
                }

            val north = PeakSeasonDetector.detect(WrappedPatternContext(2025, ZoneId.of("America/New_York"), plays = plays)).single()
            north.theme shouldBe SeasonTheme.WINTER
            north.headline shouldBe "Winter Hibernator"

            val south = PeakSeasonDetector.detect(WrappedPatternContext(2025, ZoneId.of("Australia/Sydney"), plays = plays)).single()
            south.theme shouldBe SeasonTheme.SUMMER
            south.headline shouldBe "Summer Peak"

            val unknown = PeakSeasonDetector.detect(WrappedPatternContext(2025, null, plays = plays)).single()
            unknown.theme.shouldBeNull()
            unknown.headline shouldBe "Dec–Feb Peak"
        }

        test("SeasonalFormatShiftDetector detects divergent movie vs show seasonal peaks") {
            val jan = epochMs("2025-01-05T20:00:00")
            val jul = epochMs("2025-07-05T20:00:00")
            val plays =
                buildList {
                    repeat(10) { i -> add(moviePlay("Winter Movie $i", jan + i * MILLIS_PER_UTC_DAY, watchedDurationSec = 3_600)) }
                    repeat(2) { i -> add(moviePlay("Summer Movie $i", jul + i * MILLIS_PER_UTC_DAY, watchedDurationSec = 3_600)) }
                    repeat(10) { i -> add(episodePlay("Summer Show", 1, i + 1, jul + i * MILLIS_PER_UTC_DAY, watchedDurationSec = 3_600)) }
                    repeat(2) { i -> add(episodePlay("Winter Show", 1, i + 1, jan + i * MILLIS_PER_UTC_DAY, watchedDurationSec = 3_600)) }
                }
            val ctx = WrappedPatternContext(2025, ZoneId.of("America/New_York"), plays = plays)
            val result = SeasonalFormatShiftDetector.detect(ctx).single()
            result.kind shouldBe "seasonal_format_shift"
            result.headline shouldBe "Winter Movies, Summer Series"
        }

        test("OccasionSpikeDetector fires for Holiday Cozy Week, Halloween Week, Feb 14 Double Feature, and NYE Midnight Watch") {
            val tz = ZoneId.of("America/New_York")
            val plays =
                buildList {
                    // Holiday cozy week: 14h between Dec 23 and Dec 29
                    repeat(7) { d ->
                        add(moviePlay("Cozy $d", epochMs("2025-12-${23 + d}T20:00:00", tz), watchedDurationSec = 7_200))
                    }
                    // Halloween week: 4 movies Oct 26-31
                    repeat(4) { d ->
                        add(moviePlay("Spooky $d", epochMs("2025-10-${26 + d}T21:00:00", tz), watchedDurationSec = 5_400))
                    }
                    // Feb 14 Double Feature
                    add(moviePlay("RomCom 1", epochMs("2025-02-14T19:00:00", tz), watchedDurationSec = 5_400))
                    add(moviePlay("RomCom 2", epochMs("2025-02-14T21:30:00", tz), watchedDurationSec = 5_400))
                    // NYE Midnight Watch
                    add(moviePlay("Midnight Movie", epochMs("2025-12-31T23:15:00", tz), watchedDurationSec = 5_400))
                }

            // TZ-gated: null timezone emits nothing
            OccasionSpikeDetector.detect(WrappedPatternContext(2025, null, plays = plays)).shouldBeEmpty()

            val results = OccasionSpikeDetector.detect(WrappedPatternContext(2025, tz, plays = plays))
            results.map { it.kind } shouldContainExactly
                listOf(
                    "occasion_holiday_cozy_week",
                    "occasion_halloween_week",
                    "occasion_valentines_double_feature",
                    "occasion_nye_midnight",
                )
            results.map { it.theme } shouldContainExactly
                listOf(SeasonTheme.FESTIVE, SeasonTheme.HALLOWEEN, SeasonTheme.VALENTINES, SeasonTheme.NEW_YEAR)
        }

        test("MultiYearDetectors detect Long Time No See, Multi-Year Slow Burn, and Discovery Rate") {
            val plays =
                buildList {
                    add(moviePlay("Interstellar", epochMs("2025-05-10T20:00:00"), year = 2014))
                    add(episodePlay("The Sopranos", 4, 12, epochMs("2025-06-01T20:00:00")))
                    // 15 total movies for Discovery Rate (14 first-time + 1 rewatch = 93% first-time)
                    repeat(14) { i ->
                        add(moviePlay("New Film $i", epochMs("2025-03-01T20:00:00") + i * MILLIS_PER_UTC_DAY, year = 2024))
                    }
                }
            val priorPlays =
                listOf(
                    priorMovie("Interstellar", epochMs("2022-01-10T20:00:00"), year = 2014),
                    priorEpisode("The Sopranos", 2, 5, epochMs("2023-08-01T20:00:00")),
                    priorEpisode("The Sopranos", 3, 10, epochMs("2024-09-01T20:00:00")),
                )
            val ctx = WrappedPatternContext(2025, ZoneId.of("UTC"), plays = plays, priorPlays = priorPlays)

            val longTime = LongTimeNoSeeDetector.detect(ctx).single()
            longTime.kind shouldBe "long_time_no_see"
            longTime.headline shouldContain "Interstellar"
            longTime.metricLabel shouldBe "3-year gap"

            val slowBurn = MultiYearSlowBurnDetector.detect(ctx).single()
            slowBurn.kind shouldBe "multi_year_slow_burn"
            slowBurn.headline shouldContain "The Sopranos"
            slowBurn.metricLabel shouldBe "3 years • S04E12"

            val explorer = DiscoveryRateDetector.detect(ctx).single()
            explorer.kind shouldBe "discovery_rate"
            explorer.headline shouldBe "First-Time Explorer"
            explorer.eyebrow shouldBe "Discovery"

            // Comfort Rewatcher branch (>= 35% rewatches)
            val comfortPrior = (0 until 7).map { i -> priorMovie("New Film $i", epochMs("2024-05-01T20:00:00"), year = 2024) }
            val comfort = DiscoveryRateDetector.detect(ctx.copy(priorPlays = comfortPrior)).single()
            comfort.headline shouldBe "Comfort Rewatcher"
        }

        test("HabitAndEraDetectors cover all habit, library/era, telemetry, and fallback patterns") {
            val tz = ZoneId.of("America/New_York")
            val arrivalMs = epochMs("2025-05-01T18:00:00", tz)
            val bulkAddedMs = epochMs("2025-04-01T12:00:00", tz)
            val bulkDay = MovieImportDayBucket("srv-1", "sec-movies", rollupUtcDay(bulkAddedMs))
            val dustAddedMs = epochMs("2023-01-01T12:00:00", tz)
            val dustStartMs = epochMs("2025-08-01T19:00:00", tz)
            val dustStopMs = epochMs("2025-08-01T21:00:00", tz)

            val plays =
                buildList {
                    // Instant watch (2h after arrival) + bulk-imported movie that should be ignored
                    add(moviePlay("Bulk Movie", bulkAddedMs + 600_000L, addedAtMs = bulkAddedMs, startedAtMs = bulkAddedMs + 60_000L))
                    add(
                        moviePlay(
                            title = "Fresh Release",
                            stoppedAtMs = arrivalMs + 9_000_000L,
                            year = 2025,
                            addedAtMs = arrivalMs,
                            startedAtMs = arrivalMs + 7_200_000L,
                        ),
                    )
                    // Dust collector (waited > 2 years) + Widest Time Jump (1957 -> 2025 = 68y)
                    add(moviePlay("12 Angry Men", dustStopMs, year = 1957, addedAtMs = dustAddedMs, startedAtMs = dustStartMs))
                    // Movie Marathon (3 movies in 12h) + Favorite Decade (1990s: 4 movies vs 3 in 2020s)
                    add(moviePlay("Matrix", epochMs("2025-02-10T14:00:00", tz), year = 1999))
                    add(
                        moviePlay(
                            title = "Heat",
                            stoppedAtMs = epochMs("2025-02-10T18:00:00", tz),
                            year = 1995,
                            durationMs = 10_200_000L,
                            watchedDurationSec = 10_000,
                        ),
                    )
                    add(moviePlay("Se7en", epochMs("2025-02-10T22:00:00", tz), year = 1995))
                    add(moviePlay("Pulp Fiction", epochMs("2025-07-05T20:00:00", tz), year = 1994))
                    // Multi-sitting epic (1 effective completion across 3 nights)
                    for (day in 1..3) {
                        add(
                            moviePlay(
                                title = "The Irishman",
                                stoppedAtMs = epochMs("2025-03-0${day}T23:00:00", tz),
                                year = 2019,
                                durationMs = 12_000_000L,
                                watchedDurationSec = 4_000,
                                completionPercent = day * 33.3,
                                isWatched = day == 3,
                            ),
                        )
                    }
                    // Season Speedrun: 6 distinct eps in 24h with >= 70% watch time
                    val speedrunStart = epochMs("2025-04-15T18:00:00", tz)
                    repeat(6) { ep ->
                        add(episodePlay("Andor", 1, ep + 1, speedrunStart + ep * 3_600_000L, bandwidthKbps = 20_000))
                    }
                    // 12-day watch streak in June
                    repeat(12) { d ->
                        val dayStr = (d + 1).toString().padStart(2, '0')
                        val stopped = epochMs("2025-06-${dayStr}T20:00:00", tz)
                        add(episodePlay("Daily Sitcom", 1, d + 1, stopped, bandwidthKbps = 15_000))
                    }
                    // 12 Friday night 21:30 starts for Clockwork Slot
                    repeat(12) { w ->
                        val start = epochMs("2025-01-03T21:30:00", tz) + w * 7L * MILLIS_PER_UTC_DAY
                        add(episodePlay("Friday Show", 1, w + 1, start + 2_600_000L, startedAtMs = start, bandwidthKbps = 12_000))
                    }
                    // Night Owl at 02:45 local time + Dry Spell Comeback after > 14d gap
                    add(moviePlay("Late Night Film", epochMs("2025-11-20T02:45:00", tz), year = 2023, fileSizeBytes = 10_000_000_000L))
                }

            val ctx = WrappedPatternContext(2025, tz, plays = plays, bulkImportedDays = setOf(bulkDay))

            val instant = InstantWatchDetector.detect(ctx).single()
            instant.headline shouldContain "Fresh Release"
            instant.subtitle shouldBe "Started Fresh Release 2h after arrival"
            instant.eyebrow shouldBe "Instant Watch"
            instant.mediaRef.shouldNotBeNull().thumbPath shouldBe "/thumb/rk-fresh-release"
            MovieMarathonDetector.detect(ctx).single().headline shouldBe "3-Movie Marathon"
            SeasonSpeedrunDetector.detect(ctx).single().headline shouldContain "Andor"
            LongestUnbrokenDetector.detect(ctx).single().mediaRef.shouldNotBeNull().title shouldBe "Heat"
            MultiSittingEpicDetector.detect(ctx).single().headline shouldContain "The Irishman"

            val streakAndDry = StreakAndDrySpellDetector.detect(ctx)
            streakAndDry.map { it.kind } shouldContain "dry_spell_comeback"
            streakAndDry.map { it.kind } shouldContain "longest_streak"

            NightOwlDetector.detect(ctx).single().metricLabel shouldBe "02:45"
            ClockworkSlotDetector.detect(ctx).single().metricLabel shouldContain "Friday 21:00–00:00"
            DustCollectorDetector.detect(ctx).single().headline shouldContain "12 Angry Men"
            FavoriteDecadeDetector.detect(ctx).single().headline shouldBe "1990s Cinema Fan"
            WidestTimeJumpDetector.detect(ctx).single().headline shouldBe "68-Year Time Jump"

            val streamed = DataStreamedDetector.detect(ctx).single()
            streamed.family shouldBe PatternFamily.TELEMETRY
            streamed.surpriseScore shouldBeGreaterThan 50.0
            streamed.metricLabel shouldContain "GB"

            val bookends = YearBookendsDetector.detect(ctx).single()
            bookends.family shouldBe PatternFamily.FALLBACK
            bookends.headline shouldBe "Year Bookends"

            // Full default engine returns up to 6 diverse cards, all with non-blank eyebrows
            val full = WrappedPatternEngine().evaluate(ctx)
            full.shouldNotBeEmpty()
            full.size shouldBe 6
            full.all { !it.eyebrow.isNullOrBlank() } shouldBe true
        }

        test("FavoriteDecadeDetector requires >= 3 movies in winning decade and strict plurality over runner-up") {
            val tz = ZoneId.of("UTC")
            // 3 movies in 3 distinct decades (1-1-1 tie) must NOT fire
            val flatTie =
                listOf(
                    moviePlay("Film 80s", epochMs("2026-01-01T20:00:00", tz), year = 1984),
                    moviePlay("Film 90s", epochMs("2026-01-02T20:00:00", tz), year = 1994),
                    moviePlay("Film 00s", epochMs("2026-01-03T20:00:00", tz), year = 2004),
                )
            FavoriteDecadeDetector.detect(WrappedPatternContext(2026, tz, plays = flatTie)).shouldBeEmpty()

            // 3-3 tie between two decades must NOT fire
            val threeThreeTie =
                listOf(
                    moviePlay("M1", epochMs("2026-01-01T20:00:00", tz), year = 1991),
                    moviePlay("M2", epochMs("2026-01-02T20:00:00", tz), year = 1992),
                    moviePlay("M3", epochMs("2026-01-03T20:00:00", tz), year = 1993),
                    moviePlay("M4", epochMs("2026-01-04T20:00:00", tz), year = 2021),
                    moviePlay("M5", epochMs("2026-01-05T20:00:00", tz), year = 2022),
                    moviePlay("M6", epochMs("2026-01-06T20:00:00", tz), year = 2023),
                )
            FavoriteDecadeDetector.detect(WrappedPatternContext(2026, tz, plays = threeThreeTie)).shouldBeEmpty()

            // Clear winner with >= 3 movies fires cleanly
            val clearWinner =
                threeThreeTie + moviePlay("M7", epochMs("2026-01-07T20:00:00", tz), year = 1995)
            val card = FavoriteDecadeDetector.detect(WrappedPatternContext(2026, tz, plays = clearWinner)).single()
            card.headline shouldBe "1990s Cinema Fan"
            card.metricLabel shouldBe "1990s • 4 movies"
            card.eyebrow shouldBe "Cinema Era"
        }

        test("Watch-centric pattern detectors ignore music tracks while telemetry detectors keep them") {
            val tz = ZoneId.of("UTC")
            fun trackPlay(
                title: String,
                stoppedAtMs: Long,
                watchedSec: Int = 240,
                bandwidthKbps: Int? = 320,
                playerProduct: String? = "Plexamp",
                location: String? = "wan",
                startedAtMs: Long = stoppedAtMs - watchedSec * 1_000L,
            ): PersonalPatternPlayRow =
                PersonalPatternPlayRow(
                    serverId = "srv-1",
                    ratingKey = "trk-${title.lowercase().replace(' ', '-')}",
                    mediaType = "track",
                    title = title,
                    parentTitle = "Album",
                    grandparentTitle = "Artist",
                    parentIndex = null,
                    mediaIndex = null,
                    year = 2024,
                    thumbPath = "/thumb/trk",
                    durationMs = watchedSec * 1_000L,
                    watchedDurationSec = watchedSec,
                    pausedDurationSec = 0,
                    completionPercent = 100.0,
                    isWatched = true,
                    bandwidthKbps = bandwidthKbps,
                    startedAtMs = startedAtMs,
                    stoppedAtMs = stoppedAtMs,
                    playerProduct = playerProduct,
                    location = location,
                )

            val trackOnlyPlays =
                buildList {
                    // 12-day daily streak + 12 Friday 21:30 slots + late-night 02:45 + NYE + high bandwidth
                    repeat(12) { d ->
                        val dayStr = (d + 1).toString().padStart(2, '0')
                        val stopped = epochMs("2025-06-${dayStr}T20:00:00", tz)
                        val loc = if (d % 2 == 0) "lan" else "wan"
                        add(trackPlay("Daily Track $d", stopped, watchedSec = 3_600, bandwidthKbps = 50_000, location = loc))
                    }
                    repeat(12) { w ->
                        val start = epochMs("2025-01-03T21:30:00", tz) + w * 7L * MILLIS_PER_UTC_DAY
                        add(
                            trackPlay(
                                "Friday Track $w",
                                start + 3_600_000L,
                                watchedSec = 3_600,
                                bandwidthKbps = 50_000,
                                startedAtMs = start,
                            ),
                        )
                    }
                    add(trackPlay("Midnight Track", epochMs("2025-11-20T02:45:00", tz), watchedSec = 3_600, bandwidthKbps = 50_000))
                    repeat(4) { i ->
                        val stopped = epochMs("2025-12-31T2${i}:00:00", tz)
                        add(trackPlay("NYE Track $i", stopped, watchedSec = 7_200, bandwidthKbps = 50_000))
                    }
                }
            val priorTrackPlays =
                listOf(
                    PriorMediaPlayRow(
                        mediaType = "track",
                        title = "Prior Track",
                        grandparentTitle = "Artist",
                        year = 2023,
                        parentIndex = null,
                        mediaIndex = null,
                        durationMs = 3_600_000L,
                        watchedDurationSec = 360_000,
                        isWatched = true,
                        stoppedAtMs = epochMs("2024-06-01T12:00:00", tz),
                    ),
                )

            val ctx =
                WrappedPatternContext(
                    year = 2025,
                    timeZone = tz,
                    plays = trackOnlyPlays,
                    priorPlays = priorTrackPlays,
                    referenceDate = LocalDate.of(2025, 12, 31),
                )

            // Every watch-centric detector must ignore tracks completely
            PeakSeasonDetector.detect(ctx).shouldBeEmpty()
            OccasionSpikeDetector.detect(ctx).shouldBeEmpty()
            StreakAndDrySpellDetector.detect(ctx).shouldBeEmpty()
            NightOwlDetector.detect(ctx).shouldBeEmpty()
            ClockworkSlotDetector.detect(ctx).shouldBeEmpty()
            YearBookendsDetector.detect(ctx).shouldBeEmpty()
            AllTimeMilestoneDetector.detect(ctx).shouldBeEmpty()
            RecordYearPaceDetector.detect(ctx).shouldBeEmpty()
            BusiestSingleDayDetector.detect(ctx).shouldBeEmpty()
            DeviceLoyaltyDetector.detect(ctx).shouldBeEmpty()

            // Telemetry detectors still measure bandwidth and away-from-home streaming across all media
            DataStreamedDetector.detect(ctx).shouldNotBeEmpty()
            AwayFromHomeDetector.detect(ctx).shouldNotBeEmpty()
        }
    })
