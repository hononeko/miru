package app.hononeko.miru.analytics.patterns

import app.hononeko.miru.analytics.cache.AnalyticsReadBulkhead
import app.hononeko.miru.analytics.cache.CachedEncodedStatsExecutor
import app.hononeko.miru.analytics.cache.CachedStatsPlan
import app.hononeko.miru.analytics.cache.StatsCacheEndpoint
import app.hononeko.miru.analytics.cache.StatsCacheKey
import app.hononeko.miru.analytics.cache.StatsHttpResponse
import app.hononeko.miru.analytics.cache.StatsResultCache
import app.hononeko.miru.analytics.service.AnalyticsMetric
import app.hononeko.miru.analytics.service.HeatmapStats
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.PersonalPatternPlayRow
import arrow.core.Either
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import java.time.LocalDate
import java.time.Month
import java.time.ZoneId
import java.time.ZonedDateTime

class PatternCalendarSupportAndHighlightsSplitTest :
    FunSpec({
        test("PatternCalendarSupport handles hemisphere inversions, Dec->DJF rollover, circular distance, and holiday themes") {
            assertSoftly {
                quarterOfMonth(Month.DECEMBER) shouldBe MeteorologicalQuarter.DJF
                quarterOfMonth(Month.APRIL) shouldBe MeteorologicalQuarter.MAM
                quarterOfMonth(Month.JULY) shouldBe MeteorologicalQuarter.JJA
                quarterOfMonth(Month.OCTOBER) shouldBe MeteorologicalQuarter.SON

                quarterInstanceOfDate(LocalDate.of(2025, 12, 15)) shouldBe (MeteorologicalQuarter.DJF to 2026)
                quarterInstanceOfDate(LocalDate.of(2026, 1, 10)) shouldBe (MeteorologicalQuarter.DJF to 2026)
                oppositeQuarter(MeteorologicalQuarter.DJF) shouldBe MeteorologicalQuarter.JJA
                oppositeQuarter(MeteorologicalQuarter.MAM) shouldBe MeteorologicalQuarter.SON

                describeQuarter(MeteorologicalQuarter.DJF, Hemisphere.NORTHERN) shouldBe SeasonDescriptor("Winter", SeasonTheme.WINTER)
                describeQuarter(MeteorologicalQuarter.DJF, Hemisphere.SOUTHERN) shouldBe SeasonDescriptor("Summer", SeasonTheme.SUMMER)
                describeQuarter(MeteorologicalQuarter.JJA, Hemisphere.UNKNOWN) shouldBe SeasonDescriptor("Jun–Aug", null)

                seasonMappingFor(CalendarHighlightWindow.SPRING, Hemisphere.NORTHERN).shouldNotBeNull().incoming shouldBe
                    MeteorologicalQuarter.MAM
                seasonMappingFor(CalendarHighlightWindow.SPRING, Hemisphere.SOUTHERN).shouldNotBeNull().incoming shouldBe
                    MeteorologicalQuarter.SON
                seasonMappingFor(CalendarHighlightWindow.HALLOWEEN, Hemisphere.NORTHERN).shouldBeNull()

                circularDayDistance(1, 365) shouldBe 1
                circularDayDistance(10, 20) shouldBe 10

                classifyHolidayTheme(LocalDate.of(2026, 12, 24)) shouldBe SeasonTheme.FESTIVE
                classifyHolidayTheme(LocalDate.of(2026, 10, 31)) shouldBe SeasonTheme.HALLOWEEN
                classifyHolidayTheme(LocalDate.of(2026, 2, 14)) shouldBe SeasonTheme.VALENTINES
                classifyHolidayTheme(LocalDate.of(2026, 1, 1)) shouldBe SeasonTheme.NEW_YEAR
                classifyHolidayTheme(LocalDate.of(2026, 7, 15)).shouldBeNull()
            }
        }

        test("TimelyHighlightsEngine split thematic detectors produce seasonal and evergreen pools with deterministic rotation") {
            val tz = ZoneId.of("America/New_York")

            fun playAt(
                year: Int,
                month: Int,
                day: Int,
                hour: Int,
                title: String,
                ratingKey: String,
                mediaType: String = "movie",
                grandparentTitle: String? = null,
            ): PersonalPatternPlayRow {
                val stopped = ZonedDateTime.of(year, month, day, hour, 0, 0, 0, tz).toInstant().toEpochMilli()
                return PersonalPatternPlayRow(
                    serverId = "srv-1",
                    ratingKey = ratingKey,
                    mediaType = mediaType,
                    title = title,
                    parentTitle = null,
                    grandparentTitle = grandparentTitle,
                    parentIndex = null,
                    mediaIndex = null,
                    year = 2000,
                    thumbPath = null,
                    durationMs = 5_400_000L,
                    watchedDurationSec = 5_400,
                    pausedDurationSec = 0,
                    completionPercent = 100.0,
                    isWatched = true,
                    bandwidthKbps = null,
                    startedAtMs = stopped - 5_400_000L,
                    stoppedAtMs = stopped,
                )
            }

            // Build plays spanning prior Decembers (anniversary/festive ritual) + recent movie marathon.
            val plays =
                listOf(
                    playAt(2023, 12, 24, 21, "Die Hard", "rk-dh"),
                    playAt(2024, 12, 24, 21, "Die Hard", "rk-dh"),
                    playAt(2025, 12, 24, 21, "Die Hard", "rk-dh"),
                    playAt(2026, 12, 10, 20, "Home Alone", "rk-ha"),
                    playAt(2026, 12, 10, 22, "Elf", "rk-elf"),
                    playAt(2026, 12, 11, 2, "The Holiday", "rk-hol"),
                )
            val ctx =
                TimelyHighlightsContext(
                    today = LocalDate.of(2026, 12, 20),
                    timeZone = tz,
                    allPlays = plays,
                )
            val engine = TimelyHighlightsEngine()

            val pool = engine.evaluatePools(ctx)
            pool.window shouldBe CalendarHighlightWindow.FESTIVE
            pool.seasonalCandidates.shouldNotBeEmpty()

            val pick1 = engine.evaluate(ctx, rotationSeed = 42L)
            val pick2 = engine.evaluate(ctx, rotationSeed = 42L)
            pick1 shouldBe pick2
            pick1.patterns.shouldNotBeEmpty()
        }

        test("CachedEncodedStatsExecutor deduplicates decoded and pre-encoded cached stats execution") {
            val cache = StatsResultCache(ttlMs = 60_000L, maxEntries = 16)
            try {
                var computeCalls = 0
                val executor = CachedEncodedStatsExecutor(statsCache = cache, clock = { 1_000L })
                val sampleHeatmap =
                    HeatmapStats(
                        range = "30d",
                        totalPlays = 10L,
                        totalWatchDurationSec = 18_000L,
                        maxCellPlays = 3L,
                        maxCellWatchDurationSec = 5_400L,
                        cells = emptyList(),
                    )

                val plan =
                    CachedStatsPlan<String, HeatmapStats>(
                        endpoint = StatsCacheEndpoint.Heatmap.label,
                        range = "30d",
                        resolveKeyAndContext = { generation ->
                            StatsCacheKey(
                                generation = generation,
                                endpoint = StatsCacheEndpoint.Heatmap,
                                serverId = null,
                                scopedUserIds = null,
                                viewerId = null,
                                period = "30d",
                                metric = AnalyticsMetric.DURATION,
                                utcDay = 20_000L,
                            ) to "ctx-30d"
                        },
                        compute = {
                            computeCalls++
                            sampleHeatmap.right()
                        },
                    )

                val firstEncoded = executor.executePlanEncoded(plan).shouldBeRight()
                firstEncoded.shouldBeInstanceOf<StatsHttpResponse.PreEncoded<HeatmapStats>>()
                val secondDecoded = executor.executePlan(plan).shouldBeRight()
                secondDecoded shouldBe sampleHeatmap
                computeCalls shouldBe 1

                val bulkhead = AnalyticsReadBulkhead(maxConcurrent = 1, acquireTimeoutMs = 1L)
                val uncachedExecutor = CachedEncodedStatsExecutor(statsCache = null, readBulkhead = bulkhead)
                val direct =
                    uncachedExecutor
                        .executeUncachedEncoded(endpoint = "heatmap", range = "7d") {
                            sampleHeatmap.right()
                        }.shouldBeRight()
                direct.shouldBeInstanceOf<StatsHttpResponse.Direct<HeatmapStats>>().value shouldBe sampleHeatmap

                val errExecutor = CachedEncodedStatsExecutor(statsCache = null)
                errExecutor
                    .executeDirect<HeatmapStats>(
                        endpoint = "heatmap",
                        rangeLabel = "7d",
                        buildKey = { gen ->
                            StatsCacheKey(
                                generation = gen,
                                endpoint = StatsCacheEndpoint.Heatmap,
                                serverId = null,
                                scopedUserIds = null,
                                viewerId = null,
                                period = "7d",
                                metric = AnalyticsMetric.PLAYS,
                                utcDay = null,
                            )
                        },
                        compute = { Either.Left(MiruError.ValidationError("bad")) },
                    ).shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
            } finally {
                cache.close()
            }
        }
    })
