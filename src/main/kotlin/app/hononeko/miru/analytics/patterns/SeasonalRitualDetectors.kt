package app.hononeko.miru.analytics.patterns

import app.hononeko.miru.analytics.rollup.normalizeMovieKey
import app.hononeko.miru.analytics.rollup.normalizeShowTitle
import app.hononeko.miru.persistence.model.PersonalPatternPlayRow
import app.hononeko.miru.persistence.model.PriorMediaPlayRow
import java.time.Instant
import java.time.LocalDate
import java.time.Month
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.min
import kotlin.math.roundToInt

private const val DAYS_PER_YEAR_APPROX = 365
private const val RITUAL_STANDARD_WINDOW_DAYS = 21
private const val RITUAL_HOLIDAY_WINDOW_DAYS = 5
private const val RITUAL_MIN_PRIOR_YEARS_STANDARD = 2
private const val RITUAL_BASE_SCORE = 88.0
private const val RITUAL_YEAR_BONUS = 2.5
private const val RITUAL_HOLIDAY_BONUS = 4.0
private const val RITUAL_MAX_SCORE = 98.0

private const val PEAK_SEASON_MIN_HOURS = 40.0
private const val PEAK_SEASON_MIN_SHARE = 0.35
private const val PEAK_SEASON_MIN_RATIO = 1.6
private const val PEAK_SEASON_BASE_SCORE = 72.0
private const val PEAK_SEASON_SCORE_SCALE = 25.0
private const val PEAK_SEASON_MAX_SCORE = 82.0

private const val FORMAT_SHIFT_MIN_HOURS = 5.0
private const val FORMAT_SHIFT_MIN_SWING = 0.20
private const val FORMAT_SHIFT_BASE_SCORE = 70.0
private const val FORMAT_SHIFT_SCORE_SCALE = 20.0
private const val FORMAT_SHIFT_MAX_SCORE = 79.0

private const val HOLIDAY_COZY_MIN_HOURS = 12.0
private const val HOLIDAY_COZY_MIN_WEEKLY_MULTIPLIER = 2.0
private const val HALLOWEEN_WEEK_MIN_MOVIES = 4
private const val HALLOWEEN_WEEK_MIN_HOURS = 4.0
private const val HALLOWEEN_WEEK_MIN_MULTIPLIER = 2.0
private const val VALENTINES_MIN_MOVIES = 2
private const val NYE_EVENING_START_HOUR = 22
private const val NYE_MORNING_END_HOUR = 3
private const val WEEKS_PER_YEAR = 52.0
private const val SECONDS_PER_HOUR = 3_600.0
private const val PERCENT_SCALE = 100.0

private const val SCORE_HOLIDAY_COZY = 78.0
private const val SCORE_HALLOWEEN_WEEK = 77.0
private const val SCORE_VALENTINES_DOUBLE = 76.0
private const val SCORE_NYE_MIDNIGHT = 75.0

private const val FESTIVE_START_DAY = 15
private const val FESTIVE_END_DAY = 26
private const val HALLOWEEN_START_DAY = 18
private const val HALLOWEEN_WEEK_START_DAY = 25
private const val VALENTINES_START_DAY = 13
private const val VALENTINES_DAY = 14
private const val VALENTINES_END_DAY = 15
private const val HOLIDAY_COZY_DEC_START = 23
private const val NYE_DEC_DAY = 31
private const val NYE_JAN_END_DAY = 2

private val SHORT_DATE_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("MMM d", Locale.US)

private enum class MeteorologicalQuarter(
    val monthRangeLabel: String,
) {
    DJF("Dec–Feb"),
    MAM("Mar–May"),
    JJA("Jun–Aug"),
    SON("Sep–Nov"),
}

private data class SeasonDescriptor(
    val label: String,
    val theme: SeasonTheme?,
)

private fun quarterOf(month: Month): MeteorologicalQuarter =
    when (month) {
        Month.DECEMBER, Month.JANUARY, Month.FEBRUARY -> MeteorologicalQuarter.DJF
        Month.MARCH, Month.APRIL, Month.MAY -> MeteorologicalQuarter.MAM
        Month.JUNE, Month.JULY, Month.AUGUST -> MeteorologicalQuarter.JJA
        Month.SEPTEMBER, Month.OCTOBER, Month.NOVEMBER -> MeteorologicalQuarter.SON
    }

private fun describeQuarter(
    quarter: MeteorologicalQuarter,
    hemisphere: Hemisphere,
): SeasonDescriptor =
    when (hemisphere) {
        Hemisphere.NORTHERN ->
            when (quarter) {
                MeteorologicalQuarter.DJF -> SeasonDescriptor("Winter", SeasonTheme.WINTER)
                MeteorologicalQuarter.MAM -> SeasonDescriptor("Spring", SeasonTheme.SPRING)
                MeteorologicalQuarter.JJA -> SeasonDescriptor("Summer", SeasonTheme.SUMMER)
                MeteorologicalQuarter.SON -> SeasonDescriptor("Autumn", SeasonTheme.AUTUMN)
            }
        Hemisphere.SOUTHERN ->
            when (quarter) {
                MeteorologicalQuarter.DJF -> SeasonDescriptor("Summer", SeasonTheme.SUMMER)
                MeteorologicalQuarter.MAM -> SeasonDescriptor("Autumn", SeasonTheme.AUTUMN)
                MeteorologicalQuarter.JJA -> SeasonDescriptor("Winter", SeasonTheme.WINTER)
                MeteorologicalQuarter.SON -> SeasonDescriptor("Spring", SeasonTheme.SPRING)
            }
        Hemisphere.UNKNOWN -> SeasonDescriptor(quarter.monthRangeLabel, null)
    }

private fun circularDayDistance(
    dayA: Int,
    dayB: Int,
): Int {
    val raw = abs(dayA - dayB)
    return min(raw, DAYS_PER_YEAR_APPROX - raw)
}

private fun classifyHolidayTheme(date: LocalDate): SeasonTheme? =
    when {
        date.month == Month.DECEMBER && date.dayOfMonth in FESTIVE_START_DAY..FESTIVE_END_DAY -> SeasonTheme.FESTIVE
        (date.month == Month.OCTOBER && date.dayOfMonth >= HALLOWEEN_START_DAY) ||
            (date.month == Month.NOVEMBER && date.dayOfMonth == 1) -> SeasonTheme.HALLOWEEN
        date.month == Month.FEBRUARY && date.dayOfMonth in VALENTINES_START_DAY..VALENTINES_END_DAY -> SeasonTheme.VALENTINES
        (date.month == Month.DECEMBER && date.dayOfMonth == NYE_DEC_DAY) ||
            (date.month == Month.JANUARY && date.dayOfMonth <= NYE_JAN_END_DAY) -> SeasonTheme.NEW_YEAR
        else -> null
    }

private data class RitualMatch(
    val title: CompletedTitleAggregate,
    val currentDate: LocalDate,
    val matchedYears: List<Int>,
    val theme: SeasonTheme?,
    val score: Double,
)

/**
 * Tier 1 detector: Same unified movie or show completed in `year` and across prior years around the same
 * calendar date (`±21d` across >= 3 total years, or 2 consecutive years within `±5d` of a seasonal holiday).
 */
object AnnualRitualDetector : WrappedPatternDetector {
    override fun detect(ctx: WrappedPatternContext): List<WrappedPatternCandidate> {
        if (ctx.priorPlays.isEmpty()) return emptyList()
        val zone = ctx.effectiveZone
        val priorDatesByKey = indexPriorCompletedDates(ctx.priorPlays, zone)
        if (priorDatesByKey.isEmpty()) return emptyList()

        val allCompleted = ctx.completedMovies + ctx.completedShows
        val bestMatch =
            allCompleted
                .mapNotNull { aggregate -> evaluateRitual(aggregate, ctx.year, zone, priorDatesByKey) }
                .maxWithOrNull(
                    compareBy<RitualMatch> { it.score }
                        .thenBy { it.matchedYears.size }
                        .thenByDescending { it.title.title.lowercase() },
                ) ?: return emptyList()

        val yearsCount = bestMatch.matchedYears.size
        val formattedDate = bestMatch.currentDate.format(SHORT_DATE_FORMATTER)
        val ritualLabel =
            when (bestMatch.theme) {
                SeasonTheme.FESTIVE -> "Festive Tradition"
                SeasonTheme.HALLOWEEN -> "Spooky Season Tradition"
                SeasonTheme.VALENTINES -> "Valentine's Tradition"
                SeasonTheme.NEW_YEAR -> "New Year's Tradition"
                else -> "Annual Ritual"
            }
        val eyebrow =
            when (bestMatch.theme) {
                SeasonTheme.FESTIVE -> "Festive Season"
                SeasonTheme.HALLOWEEN -> "Spooky Season"
                SeasonTheme.VALENTINES -> "Valentine's"
                SeasonTheme.NEW_YEAR -> "New Year's"
                else -> "Annual Ritual"
            }
        return listOf(
            WrappedPatternCandidate(
                id = "annual_ritual:${bestMatch.title.mediaKey}",
                kind = "annual_ritual",
                family = PatternFamily.MULTI_YEAR,
                theme = bestMatch.theme,
                eyebrow = eyebrow,
                surpriseScore = bestMatch.score,
                headline = "$ritualLabel: ${bestMatch.title.title}",
                subtitle = "Watched around $formattedDate in $yearsCount years (${bestMatch.matchedYears.joinToString(", ")})",
                metricLabel = "$yearsCount years running",
                mediaRef = bestMatch.title.toMediaRef(),
                dedupeKey = "${bestMatch.title.mediaType}:${bestMatch.title.mediaKey}",
            ),
        )
    }

    private fun indexPriorCompletedDates(
        priorPlays: List<PriorMediaPlayRow>,
        zone: ZoneId,
    ): Map<String, List<LocalDate>> {
        val map = HashMap<String, MutableList<LocalDate>>()
        for (play in priorPlays) {
            if (!play.isWatched) continue
            val isMovie = play.mediaType.equals("movie", ignoreCase = true)
            val isEpisode = play.mediaType.equals("episode", ignoreCase = true)
            if (!isMovie && !isEpisode) continue
            val key =
                if (isMovie) {
                    "movie:${normalizeMovieKey(play.title, play.year)}"
                } else {
                    "show:${normalizeShowTitle(play.grandparentTitle, play.title).lowercase()}"
                }
            val date = Instant.ofEpochMilli(play.stoppedAtMs).atZone(zone).toLocalDate()
            map.getOrPut(key) { ArrayList() } += date
        }
        return map
    }

    private fun evaluateRitual(
        aggregate: CompletedTitleAggregate,
        currentYear: Int,
        zone: ZoneId,
        priorDatesByKey: Map<String, List<LocalDate>>,
    ): RitualMatch? {
        val lookupKey = "${aggregate.mediaType}:${aggregate.mediaKey}"
        val priorDates = priorDatesByKey[lookupKey] ?: return null
        val currentCompletedDate =
            aggregate.plays
                .lastOrNull { it.isWatched }
                ?.let { Instant.ofEpochMilli(it.stoppedAtMs).atZone(zone).toLocalDate() }
                ?: Instant.ofEpochMilli(aggregate.plays.last().stoppedAtMs).atZone(zone).toLocalDate()

        val theme = classifyHolidayTheme(currentCompletedDate)
        val currentDoy = currentCompletedDate.dayOfYear

        val standardPriorYears =
            priorDates
                .filter { it.year < currentYear && circularDayDistance(it.dayOfYear, currentDoy) <= RITUAL_STANDARD_WINDOW_DAYS }
                .map { it.year }
                .distinct()
                .sorted()

        val tightHolidayPriorYears =
            if (theme != null) {
                priorDates
                    .filter {
                        it.year == currentYear - 1 &&
                            circularDayDistance(it.dayOfYear, currentDoy) <= RITUAL_HOLIDAY_WINDOW_DAYS
                    }.map { it.year }
                    .distinct()
            } else {
                emptyList()
            }

        val qualifiedYears =
            when {
                standardPriorYears.size >= RITUAL_MIN_PRIOR_YEARS_STANDARD -> standardPriorYears + currentYear
                tightHolidayPriorYears.isNotEmpty() -> (standardPriorYears + tightHolidayPriorYears).distinct().sorted() + currentYear
                else -> return null
            }

        val score =
            (RITUAL_BASE_SCORE + (qualifiedYears.size - 2) * RITUAL_YEAR_BONUS + if (theme != null) RITUAL_HOLIDAY_BONUS else 0.0)
                .coerceAtMost(RITUAL_MAX_SCORE)
        return RitualMatch(
            title = aggregate,
            currentDate = currentCompletedDate,
            matchedYears = qualifiedYears,
            theme = theme,
            score = score,
        )
    }
}

/**
 * Tier 2 detector: Meteorological quarters (`DJF`, `MAM`, `JJA`, `SON`) mapped via [Hemisphere].
 * Fires when total watch time >= 40h, peak quarter >= 35% of annual hours, and peak >= 1.6x quietest quarter.
 */
object PeakSeasonDetector : WrappedPatternDetector {
    override fun detect(ctx: WrappedPatternContext): List<WrappedPatternCandidate> {
        if (!ctx.isFullYearForSeasonalStats) return emptyList()
        val zone = ctx.effectiveZone
        val quarterSec = HashMap<MeteorologicalQuarter, Long>()
        MeteorologicalQuarter.entries.forEach { quarterSec[it] = 0L }
        var totalSec = 0L
        for (play in ctx.watchedMediaPlays) {
            val sec = sanitizedWatchedDurationSec(play.watchedDurationSec, play.durationMs)
            if (sec <= 0L) continue
            val month = Instant.ofEpochMilli(play.stoppedAtMs).atZone(zone).month
            val quarter = quarterOf(month)
            quarterSec[quarter] = (quarterSec[quarter] ?: 0L) + sec
            totalSec += sec
        }
        val totalHours = totalSec / SECONDS_PER_HOUR
        if (totalHours < PEAK_SEASON_MIN_HOURS) return emptyList()

        val sorted =
            quarterSec.entries.sortedWith(
                compareByDescending<Map.Entry<MeteorologicalQuarter, Long>> { it.value }
                    .thenBy { it.key.ordinal },
            )
        val peak = sorted.first()
        val quietest = sorted.last()
        val peakShare = peak.value.toDouble() / totalSec.toDouble()
        if (peakShare < PEAK_SEASON_MIN_SHARE) return emptyList()
        val qualifiesRatio =
            if (quietest.value <= 0L) {
                true
            } else {
                peak.value.toDouble() / quietest.value.toDouble() >= PEAK_SEASON_MIN_RATIO
            }
        if (!qualifiesRatio) return emptyList()

        val descriptor = describeQuarter(peak.key, ctx.hemisphere)
        val peakPct = (peakShare * PERCENT_SCALE).roundToInt()
        val peakHours = (peak.value / SECONDS_PER_HOUR).roundToInt()
        val score =
            (PEAK_SEASON_BASE_SCORE + (peakShare - PEAK_SEASON_MIN_SHARE) * PEAK_SEASON_SCORE_SCALE)
                .coerceAtMost(PEAK_SEASON_MAX_SCORE)
        val headline =
            if (descriptor.theme == SeasonTheme.WINTER) {
                "Winter Hibernator"
            } else {
                "${descriptor.label} Peak"
            }
        val eyebrow =
            when (descriptor.theme) {
                SeasonTheme.SPRING -> "Hello Spring"
                SeasonTheme.SUMMER -> "Summer Mode"
                SeasonTheme.AUTUMN -> "Autumn Return"
                SeasonTheme.WINTER -> "Winter Mode"
                else -> "Peak Season"
            }
        return listOf(
            WrappedPatternCandidate(
                id = "peak_season:${peak.key.name.lowercase()}",
                kind = "peak_season",
                family = PatternFamily.SEASONAL,
                theme = descriptor.theme,
                eyebrow = eyebrow,
                surpriseScore = score,
                headline = headline,
                subtitle = "$peakPct% of your ${ctx.year} watch time ($peakHours hrs) landed in ${descriptor.label}",
                metricLabel = "$peakPct% in ${descriptor.label}",
            ),
        )
    }
}

/**
 * Tier 2 detector: Movies and TV shows peak in different meteorological seasons with >= 20pp share swing.
 */
object SeasonalFormatShiftDetector : WrappedPatternDetector {
    override fun detect(ctx: WrappedPatternContext): List<WrappedPatternCandidate> {
        if (!ctx.isFullYearForSeasonalStats) return emptyList()
        val zone = ctx.effectiveZone
        val movieByQ = HashMap<MeteorologicalQuarter, Long>()
        val showByQ = HashMap<MeteorologicalQuarter, Long>()
        MeteorologicalQuarter.entries.forEach {
            movieByQ[it] = 0L
            showByQ[it] = 0L
        }
        var totalMovieSec = 0L
        var totalShowSec = 0L
        for (play in ctx.orderedPlays) {
            val sec = sanitizedWatchedDurationSec(play.watchedDurationSec, play.durationMs)
            if (sec <= 0L) continue
            val quarter = quarterOf(Instant.ofEpochMilli(play.stoppedAtMs).atZone(zone).month)
            if (play.mediaType.equals("movie", ignoreCase = true)) {
                movieByQ[quarter] = (movieByQ[quarter] ?: 0L) + sec
                totalMovieSec += sec
            } else if (play.mediaType.equals("episode", ignoreCase = true)) {
                showByQ[quarter] = (showByQ[quarter] ?: 0L) + sec
                totalShowSec += sec
            }
        }
        if (totalMovieSec / SECONDS_PER_HOUR < FORMAT_SHIFT_MIN_HOURS ||
            totalShowSec / SECONDS_PER_HOUR < FORMAT_SHIFT_MIN_HOURS
        ) {
            return emptyList()
        }

        val quarterComparator =
            compareBy<Map.Entry<MeteorologicalQuarter, Long>> { it.value }
                .thenByDescending { it.key.ordinal }
        val peakMovieQ = movieByQ.entries.maxWithOrNull(quarterComparator)?.key ?: return emptyList()
        val peakShowQ = showByQ.entries.maxWithOrNull(quarterComparator)?.key ?: return emptyList()
        if (peakMovieQ == peakShowQ) return emptyList()

        val movieShareInMoviePeak = (movieByQ[peakMovieQ] ?: 0L).toDouble() / totalMovieSec.toDouble()
        val showShareInMoviePeak = (showByQ[peakMovieQ] ?: 0L).toDouble() / totalShowSec.toDouble()
        val showShareInShowPeak = (showByQ[peakShowQ] ?: 0L).toDouble() / totalShowSec.toDouble()
        val movieShareInShowPeak = (movieByQ[peakShowQ] ?: 0L).toDouble() / totalMovieSec.toDouble()
        val swing = maxOf(movieShareInMoviePeak - showShareInMoviePeak, showShareInShowPeak - movieShareInShowPeak)
        if (swing < FORMAT_SHIFT_MIN_SWING) return emptyList()

        val movieSeason = describeQuarter(peakMovieQ, ctx.hemisphere)
        val showSeason = describeQuarter(peakShowQ, ctx.hemisphere)
        val swingPts = (swing * PERCENT_SCALE).roundToInt()
        val score =
            (FORMAT_SHIFT_BASE_SCORE + (swing - FORMAT_SHIFT_MIN_SWING) * FORMAT_SHIFT_SCORE_SCALE)
                .coerceAtMost(FORMAT_SHIFT_MAX_SCORE)
        return listOf(
            WrappedPatternCandidate(
                id = "seasonal_format_shift:${peakMovieQ.name.lowercase()}_${peakShowQ.name.lowercase()}",
                kind = "seasonal_format_shift",
                family = PatternFamily.SEASONAL,
                theme = movieSeason.theme,
                eyebrow = "Seasonal Shift",
                surpriseScore = score,
                headline = "${movieSeason.label} Movies, ${showSeason.label} Series",
                subtitle = "Your movie watching peaked in ${movieSeason.label} while TV shows surged in ${showSeason.label}",
                metricLabel = "${swingPts}pp seasonal shift",
            ),
        )
    }
}

/**
 * Tier 2 TZ-aware detector for seasonal occasion spikes:
 * - Holiday Cozy Week (`Dec 23–Jan 1`): >= 12h & >= 2x weekly avg
 * - Halloween Week (`Oct 25–Nov 1`): >= 4 completed movies OR (>= 4h & >= 2x weekly avg)
 * - Feb 14 Double Feature: >= 2 completed movies on Feb 14 local TZ
 * - NYE Midnight Watch: play spanning or finishing during `Dec 31 22:00 – Jan 1 03:00` local TZ
 */
object OccasionSpikeDetector : WrappedPatternDetector {
    override fun detect(ctx: WrappedPatternContext): List<WrappedPatternCandidate> {
        val zone = ctx.timeZone ?: return emptyList()
        val watchedPlays = ctx.watchedMediaPlays
        if (watchedPlays.isEmpty()) return emptyList()

        val totalSec = watchedPlays.sumOf { sanitizedWatchedDurationSec(it.watchedDurationSec, it.durationMs) }
        val weeklyAvgSec = totalSec.toDouble() / WEEKS_PER_YEAR

        val results = ArrayList<WrappedPatternCandidate>()
        detectHolidayCozyWeek(watchedPlays, zone, weeklyAvgSec)?.let { results += it }
        detectHalloweenWeek(watchedPlays, zone, weeklyAvgSec)?.let { results += it }
        detectValentinesDoubleFeature(ctx.moviePlays, zone)?.let { results += it }
        detectNyeMidnightWatch(watchedPlays, zone)?.let { results += it }
        return results
    }

    private fun detectHolidayCozyWeek(
        plays: List<PersonalPatternPlayRow>,
        zone: ZoneId,
        weeklyAvgSec: Double,
    ): WrappedPatternCandidate? {
        val cozySec =
            plays.sumOf { play ->
                val d = Instant.ofEpochMilli(play.stoppedAtMs).atZone(zone).toLocalDate()
                val inWindow =
                    (d.month == Month.DECEMBER && d.dayOfMonth >= HOLIDAY_COZY_DEC_START) ||
                        (d.month == Month.JANUARY && d.dayOfMonth == 1)
                if (inWindow) sanitizedWatchedDurationSec(play.watchedDurationSec, play.durationMs) else 0L
            }
        val cozyHours = cozySec / SECONDS_PER_HOUR
        if (cozyHours < HOLIDAY_COZY_MIN_HOURS) return null
        if (weeklyAvgSec > 0.0 && cozySec < weeklyAvgSec * HOLIDAY_COZY_MIN_WEEKLY_MULTIPLIER) return null

        val roundedHours = cozyHours.roundToInt()
        return WrappedPatternCandidate(
            id = "occasion_holiday_cozy_week",
            kind = "occasion_holiday_cozy_week",
            family = PatternFamily.SEASONAL,
            theme = SeasonTheme.FESTIVE,
            eyebrow = "Festive Season",
            surpriseScore = SCORE_HOLIDAY_COZY,
            headline = "Holiday Cozy Week",
            subtitle = "You logged $roundedHours hours between Dec 23 and Jan 1",
            metricLabel = "$roundedHours hrs",
        )
    }

    private fun detectHalloweenWeek(
        plays: List<PersonalPatternPlayRow>,
        zone: ZoneId,
        weeklyAvgSec: Double,
    ): WrappedPatternCandidate? {
        var weekSec = 0L
        val completedMovieKeys = LinkedHashSet<String>()
        var representative: PersonalPatternPlayRow? = null
        for (play in plays) {
            val d = Instant.ofEpochMilli(play.stoppedAtMs).atZone(zone).toLocalDate()
            val inWindow =
                (d.month == Month.OCTOBER && d.dayOfMonth >= HALLOWEEN_WEEK_START_DAY) ||
                    (d.month == Month.NOVEMBER && d.dayOfMonth == 1)
            if (!inWindow) continue
            weekSec += sanitizedWatchedDurationSec(play.watchedDurationSec, play.durationMs)
            if (play.mediaType.equals("movie", ignoreCase = true) && play.isWatched) {
                completedMovieKeys += normalizeMovieKey(play.title, play.year)
                representative = play
            }
        }
        val weekHours = weekSec / SECONDS_PER_HOUR
        val qualifiesByMovies = completedMovieKeys.size >= HALLOWEEN_WEEK_MIN_MOVIES
        val qualifiesBySurge =
            weekHours >= HALLOWEEN_WEEK_MIN_HOURS &&
                (weeklyAvgSec <= 0.0 || weekSec >= weeklyAvgSec * HALLOWEEN_WEEK_MIN_MULTIPLIER)
        if (!qualifiesByMovies && !qualifiesBySurge) return null

        val metricLabel =
            if (qualifiesByMovies) {
                "${completedMovieKeys.size} movies"
            } else {
                "${weekHours.roundToInt()} hrs"
            }
        val subtitle =
            if (qualifiesByMovies) {
                "Finished ${completedMovieKeys.size} movies during Halloween week (Oct 25–Nov 1)"
            } else {
                "Watched ${weekHours.roundToInt()} hours during Halloween week (Oct 25–Nov 1)"
            }
        return WrappedPatternCandidate(
            id = "occasion_halloween_week",
            kind = "occasion_halloween_week",
            family = PatternFamily.SEASONAL,
            theme = SeasonTheme.HALLOWEEN,
            eyebrow = "Spooky Season",
            surpriseScore = SCORE_HALLOWEEN_WEEK,
            headline = "Halloween Week Binge",
            subtitle = subtitle,
            metricLabel = metricLabel,
            mediaRef = representative?.toMediaRef(),
        )
    }

    private fun detectValentinesDoubleFeature(
        moviePlays: List<PersonalPatternPlayRow>,
        zone: ZoneId,
    ): WrappedPatternCandidate? {
        val feb14Movies = LinkedHashMap<String, PersonalPatternPlayRow>()
        for (play in moviePlays) {
            if (!play.isWatched) continue
            val d = Instant.ofEpochMilli(play.stoppedAtMs).atZone(zone).toLocalDate()
            if (d.month == Month.FEBRUARY && d.dayOfMonth == VALENTINES_DAY) {
                feb14Movies.putIfAbsent(normalizeMovieKey(play.title, play.year), play)
            }
        }
        if (feb14Movies.size < VALENTINES_MIN_MOVIES) return null
        val titles = feb14Movies.values.map { it.title }
        val first = feb14Movies.values.first()
        val label = if (feb14Movies.size == 2) "Feb 14 Double Feature" else "Feb 14 Movie Night"
        return WrappedPatternCandidate(
            id = "occasion_valentines_double_feature",
            kind = "occasion_valentines_double_feature",
            family = PatternFamily.SEASONAL,
            theme = SeasonTheme.VALENTINES,
            eyebrow = "Valentine's",
            surpriseScore = SCORE_VALENTINES_DOUBLE,
            headline = label,
            subtitle = "Watched ${titles.take(3).joinToString(", ")} on Valentine's Day",
            metricLabel = "${feb14Movies.size} movies on Feb 14",
            mediaRef = first.toMediaRef(),
        )
    }

    private fun detectNyeMidnightWatch(
        plays: List<PersonalPatternPlayRow>,
        zone: ZoneId,
    ): WrappedPatternCandidate? {
        val match =
            plays.lastOrNull { play ->
                val dt = Instant.ofEpochMilli(play.stoppedAtMs).atZone(zone)
                (dt.month == Month.DECEMBER && dt.dayOfMonth == NYE_DEC_DAY && dt.hour >= NYE_EVENING_START_HOUR) ||
                    (dt.month == Month.JANUARY && dt.dayOfMonth == 1 && dt.hour < NYE_MORNING_END_HOUR)
            } ?: return null
        val displayTitle =
            if (match.mediaType.equals("episode", ignoreCase = true)) {
                normalizeShowTitle(match.grandparentTitle, match.title)
            } else {
                match.title
            }
        return WrappedPatternCandidate(
            id = "occasion_nye_midnight",
            kind = "occasion_nye_midnight",
            family = PatternFamily.SEASONAL,
            theme = SeasonTheme.NEW_YEAR,
            eyebrow = "New Year's",
            surpriseScore = SCORE_NYE_MIDNIGHT,
            headline = "New Year's Midnight Watch",
            subtitle = "Rang in the new year watching $displayTitle",
            metricLabel = "NYE midnight",
            mediaRef = match.toMediaRef(),
        )
    }
}

internal fun CompletedTitleAggregate.toMediaRef(): WrappedPatternMediaRef =
    WrappedPatternMediaRef(
        serverId = serverId,
        ratingKey = ratingKey,
        mediaType = mediaType,
        title = title,
        year = year,
        thumbPath = thumbPath?.trim()?.takeIf { it.isNotEmpty() },
    )

internal fun PersonalPatternPlayRow.toMediaRef(): WrappedPatternMediaRef {
    val isEpisode = mediaType.equals("episode", ignoreCase = true)
    val resolvedRatingKey =
        if (isEpisode) {
            grandparentRatingKey?.trim()?.takeIf { it.isNotEmpty() } ?: ratingKey
        } else {
            ratingKey
        }
    return WrappedPatternMediaRef(
        serverId = serverId,
        ratingKey = resolvedRatingKey,
        mediaType = if (isEpisode) "show" else mediaType.lowercase(),
        title = if (isEpisode) normalizeShowTitle(grandparentTitle, title) else title,
        year = if (isEpisode) null else year,
        thumbPath = thumbPath?.trim()?.takeIf { it.isNotEmpty() },
    )
}
