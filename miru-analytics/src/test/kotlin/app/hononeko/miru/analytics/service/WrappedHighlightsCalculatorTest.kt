package app.hononeko.miru.analytics.service

import app.hononeko.miru.analytics.rollup.rollupUtcDay
import app.hononeko.miru.persistence.model.MovieImportDayBucket
import app.hononeko.miru.persistence.model.PersonalMoviePlayRow
import app.hononeko.miru.persistence.model.TopMoviesRankingMode
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import java.time.Instant
import java.time.ZoneId

private const val HOUR_MS = 3_600_000L
private const val DAY_MS = 86_400_000L

@Suppress("LongParameterList")
private fun moviePlay(
    ratingKey: String,
    title: String,
    year: Int? = 2024,
    serverId: String = "srv-1",
    thumbPath: String? = "/library/metadata/$ratingKey/thumb/1",
    durationMs: Long = 7_200_000L, // 120 min
    watchedDurationSec: Int = 7_200,
    pausedDurationSec: Int = 0,
    completionPercent: Double = 99.0,
    isWatched: Boolean = true,
    startedAtMs: Long,
    stoppedAtMs: Long = startedAtMs + watchedDurationSec * 1_000L,
    addedAtMs: Long? = startedAtMs - 180L * DAY_MS,
    cachedSectionKey: String? = if (addedAtMs != null) "sec-movies" else null,
): PersonalMoviePlayRow =
    PersonalMoviePlayRow(
        serverId = serverId,
        ratingKey = ratingKey,
        title = title,
        year = year,
        thumbPath = thumbPath,
        durationMs = durationMs,
        watchedDurationSec = watchedDurationSec,
        pausedDurationSec = pausedDurationSec,
        completionPercent = completionPercent,
        isWatched = isWatched,
        startedAtMs = startedAtMs,
        stoppedAtMs = stoppedAtMs,
        addedAtMs = addedAtMs,
        cachedSectionKey = cachedSectionKey,
    )

class WrappedHighlightsCalculatorTest :
    FunSpec({
        val baseMs = Instant.parse("2026-06-15T18:00:00Z").toEpochMilli()

        test("returns empty result when plays are empty or none are completed") {
            val empty =
                WrappedHighlightsCalculator.compute(
                    plays = emptyList(),
                    bulkImportedDays = emptySet(),
                    topMoviesRankingMode = TopMoviesRankingMode.LONGEST,
                    timeZone = ZoneId.of("UTC"),
                )
            empty.isEmpty() shouldBe true
            empty.toDto(emptyMap(), null).shouldBeNull()

            val abandoned =
                WrappedHighlightsCalculator.compute(
                    plays =
                        listOf(
                            moviePlay(
                                ratingKey = "m-aborted",
                                title = "Half Watched",
                                watchedDurationSec = 1_200,
                                completionPercent = 20.0,
                                isWatched = false,
                                startedAtMs = baseMs,
                            ),
                        ),
                    bulkImportedDays = emptySet(),
                    topMoviesRankingMode = TopMoviesRankingMode.LONGEST,
                    timeZone = ZoneId.of("UTC"),
                )
            abandoned.isEmpty() shouldBe true
        }

        test("Seerr Requester: fires instant_watch standoutPick in LONGEST mode and populates instantWatch card") {
            val requestedStart = baseMs
            val requestedAdded = requestedStart - 2L * HOUR_MS
            val plays =
                listOf(
                    moviePlay(
                        ratingKey = "m-seerr",
                        title = "Fresh Arrival",
                        year = 2026,
                        startedAtMs = requestedStart,
                        addedAtMs = requestedAdded,
                    ),
                    moviePlay(
                        ratingKey = "m-backlog",
                        title = "Old Backlog",
                        year = 2019,
                        durationMs = 9_000_000L,
                        watchedDurationSec = 9_000,
                        startedAtMs = baseMs - 10L * DAY_MS,
                        addedAtMs = baseMs - 400L * DAY_MS,
                    ),
                )

            val result =
                WrappedHighlightsCalculator.compute(
                    plays = plays,
                    bulkImportedDays = emptySet(),
                    topMoviesRankingMode = TopMoviesRankingMode.LONGEST,
                    timeZone = null,
                )

            val standout = result.standoutPick.shouldNotBeNull()
            standout.ratingKey shouldBe "m-seerr"
            standout.reasonCode shouldBe STANDOUT_REASON_INSTANT_WATCH
            standout.arrivalDeltaHours shouldBe 2.0
            standout.sessionCount shouldBe 1
            standout.pauseDurationSec shouldBe 0L

            val instant = result.instantWatch.shouldNotBeNull()
            instant.ratingKey shouldBe "m-seerr"
            instant.arrivalDeltaSec shouldBe 7_200L
            instant.addedAtMs shouldBe requestedAdded
            instant.startedAtMs shouldBe requestedStart

            result.nightOwl.shouldBeNull()
        }

        test("Backlog Binger: confidence gate abstains cleanly on flat backlog ties") {
            val plays =
                (1..5).map { idx ->
                    moviePlay(
                        ratingKey = "m-$idx",
                        title = "Backlog Movie $idx",
                        year = 2000 + idx,
                        startedAtMs = baseMs - idx * 10L * DAY_MS,
                        addedAtMs = baseMs - 500L * DAY_MS,
                    )
                }

            val result =
                WrappedHighlightsCalculator.compute(
                    plays = plays,
                    bulkImportedDays = emptySet(),
                    topMoviesRankingMode = TopMoviesRankingMode.LONGEST,
                    timeZone = null,
                )

            result.standoutPick.shouldBeNull()
            result.instantWatch.shouldBeNull()
            result.longestUnbroken.shouldNotBeNull()
            result.favoriteDecade.shouldNotBeNull().label shouldBe "2000s"
        }

        test("Scene Replayer: fires scene_replay standoutPick and guards single-row stuck-client glitches (>1.5x)") {
            val plays =
                listOf(
                    // Legitimate scene replay: 1.22x watched in one sitting (<= 1.5x cap)
                    moviePlay(
                        ratingKey = "m-replay",
                        title = "Rewound Classic",
                        year = 1999,
                        durationMs = 6_000_000L, // 6000s
                        watchedDurationSec = 7_320, // 1.22x
                        startedAtMs = baseMs,
                        addedAtMs = baseMs - 300L * DAY_MS,
                    ),
                    // Stuck client glitch: 2.8x in a single row (> 1.5x cap) -> clamped to 1.0x!
                    moviePlay(
                        ratingKey = "m-glitch",
                        title = "Stuck Client Movie",
                        year = 2022,
                        durationMs = 6_000_000L,
                        watchedDurationSec = 16_800, // 2.8x
                        startedAtMs = baseMs - 5L * DAY_MS,
                        addedAtMs = baseMs - 300L * DAY_MS,
                    ),
                )

            val result =
                WrappedHighlightsCalculator.compute(
                    plays = plays,
                    bulkImportedDays = emptySet(),
                    topMoviesRankingMode = TopMoviesRankingMode.LONGEST,
                    timeZone = null,
                )

            val standout = result.standoutPick.shouldNotBeNull()
            standout.ratingKey shouldBe "m-replay"
            standout.reasonCode shouldBe STANDOUT_REASON_SCENE_REPLAY
            standout.arrivalDeltaHours.shouldBeNull()
        }

        test("margin confidence gate fires when score < 50 with >= 8pt lead and distinguishing signal") {
            // Movie A: split across 2 sittings with pauses (low attention) but watched 24h after arrival -> ~40-46 pts
            // Movie B: split across 3 sittings with heavy pauses and backlog -> ~12 pts
            val plays =
                listOf(
                    moviePlay(
                        ratingKey = "m-a",
                        title = "Anticipated Split",
                        year = 2025,
                        durationMs = 7_200_000L,
                        watchedDurationSec = 3_600,
                        pausedDurationSec = 1_200,
                        completionPercent = 50.0,
                        isWatched = false,
                        startedAtMs = baseMs,
                        addedAtMs = baseMs - 24L * HOUR_MS,
                    ),
                    moviePlay(
                        ratingKey = "m-a",
                        title = "Anticipated Split",
                        year = 2025,
                        durationMs = 7_200_000L,
                        watchedDurationSec = 3_600,
                        pausedDurationSec = 1_200,
                        completionPercent = 90.0,
                        isWatched = true,
                        startedAtMs = baseMs + 2L * HOUR_MS,
                        addedAtMs = baseMs - 24L * HOUR_MS,
                    ),
                    moviePlay(
                        ratingKey = "m-b",
                        title = "Heavy Pause Backlog",
                        year = 2020,
                        durationMs = 7_200_000L,
                        watchedDurationSec = 7_200,
                        pausedDurationSec = 3_000, // pauseRatio > 0.25 -> 0 pause pts
                        completionPercent = 85.0,
                        isWatched = true,
                        startedAtMs = baseMs - 20L * DAY_MS,
                        addedAtMs = baseMs - 400L * DAY_MS,
                    ),
                )

            val result =
                WrappedHighlightsCalculator.compute(
                    plays = plays,
                    bulkImportedDays = emptySet(),
                    topMoviesRankingMode = TopMoviesRankingMode.LONGEST,
                    timeZone = null,
                )

            val standout = result.standoutPick.shouldNotBeNull()
            standout.ratingKey shouldBe "m-a"
            standout.reasonCode shouldBe STANDOUT_REASON_INSTANT_WATCH
            standout.sessionCount shouldBe 2
        }

        test("Rewatcher: omits standoutPick in WATCHES mode while keeping deterministic highlight cards") {
            val plays =
                listOf(
                    moviePlay(
                        ratingKey = "m-fav",
                        title = "Comfort Movie",
                        year = 2001,
                        startedAtMs = baseMs - 2L * DAY_MS,
                        addedAtMs = baseMs - 2L * DAY_MS - 3L * HOUR_MS,
                    ),
                    moviePlay(
                        ratingKey = "m-fav",
                        title = "Comfort Movie",
                        year = 2001,
                        startedAtMs = baseMs - 1L * DAY_MS,
                        addedAtMs = baseMs - 2L * DAY_MS - 3L * HOUR_MS,
                    ),
                )

            val result =
                WrappedHighlightsCalculator.compute(
                    plays = plays,
                    bulkImportedDays = emptySet(),
                    topMoviesRankingMode = TopMoviesRankingMode.WATCHES,
                    timeZone = null,
                )

            result.standoutPick.shouldBeNull()
            result.instantWatch.shouldNotBeNull().ratingKey shouldBe "m-fav"
        }

        test("bulk-import guard disqualifies migrated days, negative quality-upgrade deltas, and pruned NULL addedAtMs") {
            val migratedAdded = baseMs - 1L * HOUR_MS
            val migratedBucket = MovieImportDayBucket("srv-1", "sec-movies", rollupUtcDay(migratedAdded))
            val validAdded = baseMs - 10L * DAY_MS - 5L * HOUR_MS

            val plays =
                listOf(
                    // Disqualified by bulk-import migration guard
                    moviePlay(
                        ratingKey = "m-migrated",
                        title = "NAS Migrated Movie",
                        startedAtMs = baseMs,
                        addedAtMs = migratedAdded,
                        cachedSectionKey = "sec-movies",
                    ),
                    // Quality upgrade (added AFTER watch -> negative delta)
                    moviePlay(
                        ratingKey = "m-upgrade",
                        title = "4K Upgraded Movie",
                        startedAtMs = baseMs - 5L * DAY_MS,
                        addedAtMs = baseMs - 2L * DAY_MS,
                        cachedSectionKey = "sec-movies",
                    ),
                    // Pruned item (NULL addedAtMs)
                    moviePlay(
                        ratingKey = "m-pruned",
                        title = "Pruned Movie",
                        startedAtMs = baseMs - 7L * DAY_MS,
                        addedAtMs = null,
                        cachedSectionKey = null,
                    ),
                    // Legitimate instant watch (5h after arrival on non-bulk day)
                    moviePlay(
                        ratingKey = "m-legit",
                        title = "Legit Instant Watch",
                        startedAtMs = baseMs - 10L * DAY_MS,
                        addedAtMs = validAdded,
                        cachedSectionKey = "sec-movies",
                    ),
                )

            val candidateBuckets = WrappedHighlightsCalculator.candidateImportDayBuckets(plays)
            candidateBuckets shouldBe
                setOf(
                    migratedBucket,
                    MovieImportDayBucket("srv-1", "sec-movies", rollupUtcDay(validAdded)),
                )

            val result =
                WrappedHighlightsCalculator.compute(
                    plays = plays,
                    bulkImportedDays = setOf(migratedBucket),
                    topMoviesRankingMode = TopMoviesRankingMode.LONGEST,
                    timeZone = null,
                )

            result.instantWatch.shouldNotBeNull().ratingKey shouldBe "m-legit"
            result.standoutPick.shouldNotBeNull().ratingKey shouldBe "m-legit"
        }

        test("longestUnbroken selects longest single-sitting movie with pauseRatio <= 0.05") {
            val plays =
                listOf(
                    // Too much pause (10%)
                    moviePlay(
                        ratingKey = "m-paused",
                        title = "Paused Epic",
                        durationMs = 12_000_000L,
                        watchedDurationSec = 12_000,
                        pausedDurationSec = 1_200,
                        startedAtMs = baseMs,
                    ),
                    // Split into 2 sittings
                    moviePlay(
                        ratingKey = "m-split",
                        title = "Split Epic",
                        durationMs = 11_000_000L,
                        watchedDurationSec = 5_500,
                        completionPercent = 50.0,
                        isWatched = false,
                        startedAtMs = baseMs - 5L * DAY_MS,
                    ),
                    moviePlay(
                        ratingKey = "m-split",
                        title = "Split Epic",
                        durationMs = 11_000_000L,
                        watchedDurationSec = 5_500,
                        completionPercent = 99.0,
                        isWatched = true,
                        startedAtMs = baseMs - 4L * DAY_MS,
                    ),
                    // Qualifying unbroken feature (3h, 4% pause)
                    moviePlay(
                        ratingKey = "m-unbroken",
                        title = "Oppenheimer",
                        durationMs = 10_800_000L,
                        watchedDurationSec = 10_800,
                        pausedDurationSec = 432, // 4%
                        startedAtMs = baseMs - 10L * DAY_MS,
                    ),
                    // Shorter qualifying movie
                    moviePlay(
                        ratingKey = "m-short",
                        title = "Short Film",
                        durationMs = 5_400_000L,
                        watchedDurationSec = 5_400,
                        pausedDurationSec = 0,
                        startedAtMs = baseMs - 12L * DAY_MS,
                    ),
                )

            val result =
                WrappedHighlightsCalculator.compute(
                    plays = plays,
                    bulkImportedDays = emptySet(),
                    topMoviesRankingMode = TopMoviesRankingMode.LONGEST,
                    timeZone = null,
                )

            val longest = result.longestUnbroken.shouldNotBeNull()
            longest.ratingKey shouldBe "m-unbroken"
            longest.durationSec shouldBe 10_800L
            longest.pauseDurationSec shouldBe 432L
        }

        test("movieMarathon finds largest rolling-24h window of distinct completed movies") {
            val day1 = Instant.parse("2026-03-01T14:00:00Z").toEpochMilli()
            val plays =
                listOf(
                    // Window 1: 3 movies spanning 20 hours (crosses UTC midnight!)
                    moviePlay(ratingKey = "m1", title = "Fellowship", startedAtMs = day1, stoppedAtMs = day1 + 2L * HOUR_MS),
                    moviePlay(ratingKey = "m2", title = "Two Towers", startedAtMs = day1 + 4L * HOUR_MS, stoppedAtMs = day1 + 6L * HOUR_MS),
                    moviePlay(
                        ratingKey = "m3",
                        title = "Return of the King",
                        startedAtMs = day1 + 18L * HOUR_MS,
                        stoppedAtMs = day1 + 22L * HOUR_MS,
                    ),
                    // Outside 24h from m1 (27h after m1 stopped)
                    moviePlay(
                        ratingKey = "m4",
                        title = "Next Week Flick",
                        startedAtMs = day1 + 10L * DAY_MS,
                        stoppedAtMs = day1 + 10L * DAY_MS + 2L * HOUR_MS,
                    ),
                )

            val result =
                WrappedHighlightsCalculator.compute(
                    plays = plays,
                    bulkImportedDays = emptySet(),
                    topMoviesRankingMode = TopMoviesRankingMode.LONGEST,
                    timeZone = null,
                )

            val marathon = result.movieMarathon.shouldNotBeNull()
            marathon.movieCount shouldBe 3
            marathon.titles shouldContainExactly listOf("Fellowship", "Two Towers", "Return of the King")
            marathon.windowStartMs shouldBe day1 + 2L * HOUR_MS
            marathon.windowEndMs shouldBe day1 + 22L * HOUR_MS
        }

        test("favoriteDecade requires >= 3 dated completed movies and reports oldest/newest years") {
            val twoDated =
                listOf(
                    moviePlay(ratingKey = "m1", title = "Matrix", year = 1999, startedAtMs = baseMs),
                    moviePlay(ratingKey = "m2", title = "Se7en", year = 1995, startedAtMs = baseMs - 2L * DAY_MS),
                    moviePlay(ratingKey = "m3", title = "Undated", year = null, startedAtMs = baseMs - 4L * DAY_MS),
                )
            WrappedHighlightsCalculator
                .compute(twoDated, emptySet(), TopMoviesRankingMode.LONGEST, null)
                .favoriteDecade
                .shouldBeNull()

            val fourDated =
                twoDated +
                    listOf(
                        moviePlay(ratingKey = "m4", title = "Alien", year = 1979, startedAtMs = baseMs - 6L * DAY_MS),
                        moviePlay(ratingKey = "m5", title = "Dune: Part Two", year = 2024, startedAtMs = baseMs - 8L * DAY_MS),
                    )
            val decade =
                WrappedHighlightsCalculator
                    .compute(fourDated, emptySet(), TopMoviesRankingMode.LONGEST, null)
                    .favoriteDecade
                    .shouldNotBeNull()
            decade.decade shouldBe 1990
            decade.label shouldBe "1990s"
            decade.movieCount shouldBe 2
            decade.totalDatedMovies shouldBe 4
            decade.oldestYear shouldBe 1979
            decade.newestYear shouldBe 2024
        }

        test("nightOwl is strictly omitted without tz and selects latest 00:00..04:00 finish in requested timezone") {
            // In America/New_York (EDT = UTC-4 in July):
            // 05:30Z -> 01:30 local (qualifies)
            // 07:45Z -> 03:45 local (qualifies, later!)
            // 08:01Z -> 04:01 local (outside window!)
            // 03:50Z -> 23:50 local previous day (outside window!)
            val plays =
                listOf(
                    moviePlay(
                        ratingKey = "m-early",
                        title = "Before Midnight",
                        startedAtMs = Instant.parse("2026-07-10T01:50:00Z").toEpochMilli(),
                        stoppedAtMs = Instant.parse("2026-07-10T03:50:00Z").toEpochMilli(),
                    ),
                    moviePlay(
                        ratingKey = "m-130",
                        title = "One Thirty Flick",
                        startedAtMs = Instant.parse("2026-07-11T03:30:00Z").toEpochMilli(),
                        stoppedAtMs = Instant.parse("2026-07-11T05:30:00Z").toEpochMilli(),
                    ),
                    moviePlay(
                        ratingKey = "m-345",
                        title = "Three Forty Five Flick",
                        startedAtMs = Instant.parse("2026-07-12T05:45:00Z").toEpochMilli(),
                        stoppedAtMs = Instant.parse("2026-07-12T07:45:00Z").toEpochMilli(),
                    ),
                    moviePlay(
                        ratingKey = "m-401",
                        title = "Past Four AM",
                        startedAtMs = Instant.parse("2026-07-13T06:01:00Z").toEpochMilli(),
                        stoppedAtMs = Instant.parse("2026-07-13T08:01:00Z").toEpochMilli(),
                    ),
                )

            // No timezone -> strictly omitted
            WrappedHighlightsCalculator
                .compute(plays, emptySet(), TopMoviesRankingMode.LONGEST, timeZone = null)
                .nightOwl
                .shouldBeNull()

            // America/New_York -> picks 03:45 local
            val nyNightOwl =
                WrappedHighlightsCalculator
                    .compute(plays, emptySet(), TopMoviesRankingMode.LONGEST, timeZone = ZoneId.of("America/New_York"))
                    .nightOwl
                    .shouldNotBeNull()
            nyNightOwl.ratingKey shouldBe "m-345"
            nyNightOwl.localTime shouldBe "03:45"
            nyNightOwl.timeZone shouldBe "America/New_York"

            // UTC -> 03:50Z is 03:50 UTC (the only one in 00:00..04:00 UTC)
            val utcNightOwl =
                WrappedHighlightsCalculator
                    .compute(plays, emptySet(), TopMoviesRankingMode.LONGEST, timeZone = ZoneId.of("UTC"))
                    .nightOwl
                    .shouldNotBeNull()
            utcNightOwl.ratingKey shouldBe "m-early"
            utcNightOwl.localTime shouldBe "03:50"
            utcNightOwl.timeZone shouldBe "UTC"
        }

        test("toDto resolves thumbUrl and mediaAvailable for all referenced media items") {
            val start = Instant.parse("2026-07-12T00:30:00Z").toEpochMilli()
            val stop = Instant.parse("2026-07-12T02:30:00Z").toEpochMilli()
            val plays =
                listOf(
                    moviePlay(
                        ratingKey = "m-all",
                        title = "All Highlights",
                        year = 2026,
                        startedAtMs = start,
                        stoppedAtMs = stop,
                        addedAtMs = start - HOUR_MS,
                    ),
                )
            val result =
                WrappedHighlightsCalculator.compute(
                    plays = plays,
                    bulkImportedDays = emptySet(),
                    topMoviesRankingMode = TopMoviesRankingMode.LONGEST,
                    timeZone = ZoneId.of("UTC"),
                )
            val keys = result.referencedMediaKeys(fallbackServerId = null)
            keys.all { it == ("srv-1" to "m-all") } shouldBe true
            val dto = result.toDto(mapOf(("srv-1" to "m-all") to true), fallbackServerId = null).shouldNotBeNull()
            dto.standoutPick.shouldNotBeNull().let {
                it.mediaAvailable shouldBe true
                it.thumbUrl shouldBe "/api/v1/media/m-all/thumb?serverId=srv-1&v=6b86b273ff34"
            }
            dto.instantWatch.shouldNotBeNull().mediaAvailable shouldBe true
            dto.longestUnbroken.shouldNotBeNull().mediaAvailable shouldBe true
            dto.nightOwl.shouldNotBeNull().mediaAvailable shouldBe true
        }
    })
