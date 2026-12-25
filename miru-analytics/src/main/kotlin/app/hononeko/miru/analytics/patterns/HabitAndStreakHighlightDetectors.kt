package app.hononeko.miru.analytics.patterns

import app.hononeko.miru.analytics.rollup.MILLIS_PER_UTC_DAY
import app.hononeko.miru.domain.normalizeMovieKey
import app.hononeko.miru.persistence.model.PersonalPatternPlayRow
import java.time.Instant
import java.time.LocalDate
import java.time.Month
import java.time.ZoneId
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.roundToInt

private const val FESTIVE_LIFT_MIN_DEC_HOURS = 5.0
private const val FESTIVE_LIFT_MIN_MULTIPLIER = 1.25
private const val FESTIVE_LIFT_MIN_OTHER_MONTHS = 3
private const val SCORE_DEC_LIFT_BASE = 78.0
private const val SCORE_DEC_LIFT_SCALE = 8.0
private const val SCORE_DEC_LIFT_MAX = 87.0
private const val EVERGREEN_STREAK_MIN_DAYS = 5
private const val SCORE_EVERGREEN_STREAK_BASE = 76.0
private const val SCORE_EVERGREEN_STREAK_DAY_BONUS = 1.2
private const val SCORE_EVERGREEN_STREAK_MAX = 86.0
private const val SUMMER_NIGHT_SHIFT_MIN_PLAYS = 10
private const val SUMMER_NIGHT_SHIFT_MIN_MINUTES = 45.0
private const val NIGHT_ANCHOR_HOUR = 5
private const val SUMMER_ROAD_MIN_HOURS = 2.0
private const val DEC_BINGE_MIN_HOURS = 4.0
private const val DEC_BINGE_MIN_PLAYS = 3
private const val FESTIVE_COZY_WEEK_DEC_START = 23
private const val FESTIVE_COZY_WEEK_MIN_HOURS = 8.0
private const val FESTIVE_COZY_WEEK_MIN_PLAYS = 4
private const val FESTIVE_TRAVEL_DEC_START = 20
private const val FESTIVE_TRAVEL_MIN_HOURS = 2.0
private const val HALLOWEEN_MIDNIGHT_MAX_HOUR = 5
private const val HALLOWEEN_WEEK_START_DAY = 25
private const val HALLOWEEN_WEEK_MIN_MOVIES = 3
private const val NY_MARATHON_DEC_START = 26

internal fun detectDecemberWatchTimeLift(
    dated: List<DatedPlay>,
    currentYear: Int,
): WrappedPatternCandidate? {
    val decSecByYear = HashMap<Int, Long>()
    val otherSecByYear = HashMap<Int, Long>()
    val otherMonthsByYear = HashMap<Int, MutableSet<Month>>()
    for ((play, d) in dated) {
        if (d.year >= currentYear) continue
        val sec = sanitizedWatchedDurationSec(play.watchedDurationSec, play.durationMs)
        if (sec <= 0L) continue
        if (d.month == Month.DECEMBER) {
            decSecByYear[d.year] = (decSecByYear[d.year] ?: 0L) + sec
        } else {
            otherSecByYear[d.year] = (otherSecByYear[d.year] ?: 0L) + sec
            otherMonthsByYear.getOrPut(d.year) { HashSet() } += d.month
        }
    }
    val qualifyingYears =
        decSecByYear.keys.filter { year ->
            (otherSecByYear[year] ?: 0L) > 0L &&
                (otherMonthsByYear[year]?.size ?: 0) >= FESTIVE_LIFT_MIN_OTHER_MONTHS
        }
    if (qualifyingYears.isEmpty()) return null

    val avgDecHours = qualifyingYears.sumOf { decSecByYear[it] ?: 0L }.toDouble() / qualifyingYears.size / PATTERN_SECONDS_PER_HOUR
    val totalOtherMonths = qualifyingYears.sumOf { otherMonthsByYear[it]?.size ?: 0 }
    val avgOtherMonthHours =
        qualifyingYears.sumOf { otherSecByYear[it] ?: 0L }.toDouble() / totalOtherMonths / PATTERN_SECONDS_PER_HOUR
    if (avgDecHours < FESTIVE_LIFT_MIN_DEC_HOURS || avgOtherMonthHours <= 0.0) return null

    val multiplier = avgDecHours / avgOtherMonthHours
    if (multiplier < FESTIVE_LIFT_MIN_MULTIPLIER) return null

    val liftPct = ((multiplier - 1.0) * PATTERN_PERCENT_SCALE).roundToInt()
    val score = (SCORE_DEC_LIFT_BASE + (multiplier - FESTIVE_LIFT_MIN_MULTIPLIER) * SCORE_DEC_LIFT_SCALE).coerceAtMost(SCORE_DEC_LIFT_MAX)
    return WrappedPatternCandidate(
        id = "timely_festive_december_lift",
        kind = "timely_festive_december_lift",
        family = PatternFamily.SEASONAL,
        theme = SeasonTheme.FESTIVE,
        eyebrow = themeEyebrow(SeasonTheme.FESTIVE),
        surpriseScore = score,
        headline = "December Cozy Surge",
        subtitle =
            "Historically your December watch time averages ${avgDecHours.roundToInt()}h — " +
                "$liftPct% above your typical month",
        metricLabel = "+$liftPct% in Dec",
    )
}


internal fun detectRecentWatchStreak(
    plays30d: List<PersonalPatternPlayRow>,
    today: LocalDate,
    zone: ZoneId,
): WrappedPatternCandidate? {
    if (plays30d.isEmpty()) return null
    val dates =
        plays30d
            .mapTo(HashSet()) { Instant.ofEpochMilli(it.stoppedAtMs).atZone(zone).toLocalDate() }
            .sorted()
    if (dates.size < EVERGREEN_STREAK_MIN_DAYS) return null

    var current = 1
    var longest = 1
    var streakEnd = dates.first()
    for (i in 1 until dates.size) {
        if (ChronoUnit.DAYS.between(dates[i - 1], dates[i]) == 1L) {
            current++
            if (current >= longest) {
                longest = current
                streakEnd = dates[i]
            }
        } else {
            current = 1
        }
    }
    if (longest < EVERGREEN_STREAK_MIN_DAYS) return null

    val isActive = !streakEnd.isBefore(today.minusDays(1L))
    val streakStart = streakEnd.minusDays((longest - 1).toLong())
    val headline = if (isActive) "Active $longest-Day Streak" else "$longest-Day Watch Streak"
    val subtitle =
        if (isActive) {
            "You've watched every day since ${streakStart.format(PATTERN_SHORT_DATE_FORMATTER)}"
        } else {
            "Watched every day from ${streakStart.format(PATTERN_SHORT_DATE_FORMATTER)} to ${streakEnd.format(PATTERN_SHORT_DATE_FORMATTER)}"
        }
    val score =
        (SCORE_EVERGREEN_STREAK_BASE + (longest - EVERGREEN_STREAK_MIN_DAYS) * SCORE_EVERGREEN_STREAK_DAY_BONUS)
            .coerceAtMost(SCORE_EVERGREEN_STREAK_MAX)
    return WrappedPatternCandidate(
        id = "evergreen_recent_streak:$longest",
        kind = "evergreen_recent_streak",
        family = PatternFamily.HABITS,
        theme = null,
        eyebrow = "Watch Streak",
        surpriseScore = score,
        headline = headline,
        subtitle = subtitle,
        metricLabel = "$longest days straight",
    )
}


internal fun detectSummerNightShift(
    ctx: TimelyHighlightsContext,
    dated: List<DatedPlay>,
    mapping: SeasonWindowMapping,
    currentInstanceYear: Int,
): WrappedPatternCandidate? {
    val zone = ctx.timeZone ?: return null
    val winterQuarter = oppositeQuarter(mapping.incoming)
    var summerMinSum = 0.0
    var summerCount = 0
    var winterMinSum = 0.0
    var winterCount = 0

    for ((play, d) in dated) {
        val (q, instanceYear) = quarterInstanceOfDate(d)
        if (instanceYear >= currentInstanceYear) continue
        if (q != mapping.incoming && q != winterQuarter) continue
        val localTime = Instant.ofEpochMilli(play.startedAtMs).atZone(zone).toLocalTime()
        val shiftedHour = if (localTime.hour < NIGHT_ANCHOR_HOUR) localTime.hour + PATTERN_HOURS_PER_DAY else localTime.hour
        val minutes = shiftedHour * PATTERN_MINUTES_PER_HOUR + localTime.minute
        if (q == mapping.incoming) {
            summerMinSum += minutes
            summerCount++
        } else {
            winterMinSum += minutes
            winterCount++
        }
    }
    if (summerCount < SUMMER_NIGHT_SHIFT_MIN_PLAYS || winterCount < SUMMER_NIGHT_SHIFT_MIN_PLAYS) return null
    val shiftMin = (summerMinSum / summerCount) - (winterMinSum / winterCount)
    if (shiftMin < SUMMER_NIGHT_SHIFT_MIN_MINUTES) return null

    val roundedMin = shiftMin.roundToInt()
    val shiftLabel =
        if (roundedMin >= PATTERN_MINUTES_PER_HOUR.toInt()) {
            val h = roundedMin / PATTERN_MINUTES_PER_HOUR.toInt()
            val m = roundedMin % PATTERN_MINUTES_PER_HOUR.toInt()
            if (m == 0) "${h}h later" else "${h}h ${m}m later"
        } else {
            "${roundedMin}m later"
        }
    val score =
        (SCORE_SEASONAL_PERSONALITY_BASE + ((shiftMin - SUMMER_NIGHT_SHIFT_MIN_MINUTES) / 30.0) * SCORE_SEASONAL_PERSONALITY_BONUS)
            .coerceAtMost(SCORE_SEASONAL_PERSONALITY_MAX)
    return WrappedPatternCandidate(
        id = "timely_summer_night_shift",
        kind = "timely_summer_night_shift",
        family = PatternFamily.SEASONAL,
        theme = SeasonTheme.SUMMER,
        eyebrow = themeEyebrow(SeasonTheme.SUMMER),
        surpriseScore = score,
        headline = "Summer Night Shift",
        subtitle = "Your past Summer watch sessions start $shiftLabel on average than in Winter",
        metricLabel = shiftLabel,
    )
}


internal fun detectSummerOnTheRoad(
    ctx: TimelyHighlightsContext,
    dated: List<DatedPlay>,
    mapping: SeasonWindowMapping,
    currentInstanceYear: Int,
): WrappedPatternCandidate? {
    if (!hasBalancedLanWanTelemetry(ctx.watchedOrderedPlays)) return null
    var wanSec = 0L
    var wanPlays = 0
    for ((play, d) in dated) {
        val (q, instanceYear) = quarterInstanceOfDate(d)
        if (q != mapping.incoming || instanceYear >= currentInstanceYear) continue
        if (play.location.equals("wan", ignoreCase = true)) {
            wanSec += sanitizedWatchedDurationSec(play.watchedDurationSec, play.durationMs)
            wanPlays++
        }
    }
    val wanHours = wanSec / PATTERN_SECONDS_PER_HOUR
    if (wanHours < SUMMER_ROAD_MIN_HOURS) return null
    val roundedHours = wanHours.roundToInt()
    val score =
        (SCORE_SEASONAL_PERSONALITY_BASE + (wanHours - SUMMER_ROAD_MIN_HOURS) * 0.5)
            .coerceAtMost(SCORE_SEASONAL_PERSONALITY_MAX)
    return WrappedPatternCandidate(
        id = "timely_summer_on_the_road",
        kind = "timely_summer_on_the_road",
        family = PatternFamily.SEASONAL,
        theme = SeasonTheme.SUMMER,
        eyebrow = "On the Road",
        surpriseScore = score,
        headline = "Summer on the Road",
        subtitle = "Streamed ${roundedHours}h away from home across $wanPlays past Summer plays",
        metricLabel = "${roundedHours}h remote",
    )
}


internal fun detectWinterMarathonRecord(
    dated: List<DatedPlay>,
    mapping: SeasonWindowMapping,
    currentInstanceYear: Int,
): WrappedPatternCandidate? {
    val pastWinterMovies =
        dated
            .filter { (play, d) ->
                val (q, instanceYear) = quarterInstanceOfDate(d)
                play.isWatched &&
                    play.mediaType.equals("movie", ignoreCase = true) &&
                    q == mapping.incoming &&
                    instanceYear < currentInstanceYear
            }.map { it.play }
    return detectBest24hMarathon(
        watchedMovies = pastWinterMovies,
        idPrefix = "timely_winter_marathon",
        kind = "timely_winter_marathon",
        theme = SeasonTheme.WINTER,
        headlinePrefix = "Winter Marathon Record",
        contextLabel = "in a past Winter 24h run",
    )
}


internal fun detectHolidayCozyWeekRecord(
    dated: List<DatedPlay>,
    currentYear: Int,
    zone: ZoneId,
): WrappedPatternCandidate? {
    val playsBySeasonYear = LinkedHashMap<Int, MutableList<DatedPlay>>()
    for (entry in dated) {
        val d = entry.localDate
        val seasonYear =
            when {
                d.month == Month.DECEMBER && d.dayOfMonth >= FESTIVE_COZY_WEEK_DEC_START -> d.year
                d.month == Month.JANUARY && d.dayOfMonth == 1 -> d.year - 1
                else -> null
            } ?: continue
        if (seasonYear >= currentYear) continue
        playsBySeasonYear.getOrPut(seasonYear) { ArrayList() } += entry
    }
    val best =
        playsBySeasonYear.entries
            .mapNotNull { (seasonYear, entries) ->
                if (entries.size < FESTIVE_COZY_WEEK_MIN_PLAYS) return@mapNotNull null
                val totalSec =
                    entries
                        .groupBy { it.localDate }
                        .entries
                        .sumOf { (date, dayEntries) -> mergedLocalDayWatchSec(dayEntries.map { it.play }, date, zone) }
                if (totalSec / PATTERN_SECONDS_PER_HOUR < FESTIVE_COZY_WEEK_MIN_HOURS) return@mapNotNull null
                Triple(seasonYear, totalSec, entries.map { it.play })
            }.maxWithOrNull(
                compareBy<Triple<Int, Long, List<PersonalPatternPlayRow>>> { it.second }
                    .thenBy { it.third.size }
                    .thenBy { it.first },
            ) ?: return null

    val (seasonYear, totalSec, plays) = best
    val totalHours = totalSec / PATTERN_SECONDS_PER_HOUR
    val hoursLabel = "%.1fh".format(Locale.US, totalHours)
    val rep = plays.maxByOrNull { sanitizedWatchedDurationSec(it.watchedDurationSec, it.durationMs) } ?: plays.last()
    val score =
        (SCORE_SEASONAL_PERSONALITY_BASE + (totalHours - FESTIVE_COZY_WEEK_MIN_HOURS) * 0.5)
            .coerceAtMost(SCORE_SEASONAL_PERSONALITY_MAX)
    return WrappedPatternCandidate(
        id = "timely_festive_cozy_week:$seasonYear",
        kind = "timely_festive_cozy_week",
        family = PatternFamily.SEASONAL,
        theme = SeasonTheme.FESTIVE,
        eyebrow = themeEyebrow(SeasonTheme.FESTIVE),
        surpriseScore = score,
        headline = "Holiday Cozy Week ($seasonYear)",
        subtitle = "Logged $hoursLabel across ${plays.size} plays between Dec 23 and Jan 1",
        metricLabel = "$hoursLabel • ${plays.size} plays",
        mediaRef = rep.toMediaRef(),
        dedupeKey = "timely_festive_cozy_week:$seasonYear",
    )
}

internal fun detectFestiveHolidayTravel(
    ctx: TimelyHighlightsContext,
    dated: List<DatedPlay>,
): WrappedPatternCandidate? {
    if (!hasBalancedLanWanTelemetry(ctx.watchedOrderedPlays)) return null
    var wanSec = 0L
    var wanPlays = 0
    for ((play, d) in dated) {
        if (d.month != Month.DECEMBER || d.dayOfMonth < FESTIVE_TRAVEL_DEC_START || d.isAfter(ctx.today)) continue
        if (play.location.equals("wan", ignoreCase = true)) {
            wanSec += sanitizedWatchedDurationSec(play.watchedDurationSec, play.durationMs)
            wanPlays++
        }
    }
    val wanHours = wanSec / PATTERN_SECONDS_PER_HOUR
    if (wanHours < FESTIVE_TRAVEL_MIN_HOURS) return null
    val roundedHours = wanHours.roundToInt()
    val score =
        (SCORE_SEASONAL_PERSONALITY_BASE + (wanHours - FESTIVE_TRAVEL_MIN_HOURS) * 0.5)
            .coerceAtMost(SCORE_SEASONAL_PERSONALITY_MAX)
    return WrappedPatternCandidate(
        id = "timely_festive_away_from_home",
        kind = "timely_festive_away_from_home",
        family = PatternFamily.SEASONAL,
        theme = SeasonTheme.FESTIVE,
        eyebrow = "On the Road",
        surpriseScore = score,
        headline = "Holiday Travel Streaming",
        subtitle = "Streamed ${roundedHours}h away from home across $wanPlays late-December plays",
        metricLabel = "${roundedHours}h remote",
    )
}

internal fun detectDecemberBingeDay(
    dated: List<DatedPlay>,
    today: LocalDate,
    zone: ZoneId,
): WrappedPatternCandidate? {
    val byDate = LinkedHashMap<LocalDate, MutableList<PersonalPatternPlayRow>>()
    for ((play, d) in dated) {
        if (d.month != Month.DECEMBER || d.isAfter(today)) continue
        byDate.getOrPut(d) { ArrayList() } += play
    }
    val best =
        byDate.entries
            .mapNotNull { (date, plays) ->
                if (plays.size < DEC_BINGE_MIN_PLAYS) return@mapNotNull null
                val totalSec = mergedLocalDayWatchSec(plays, date, zone)
                if (totalSec / PATTERN_SECONDS_PER_HOUR < DEC_BINGE_MIN_HOURS) return@mapNotNull null
                Triple(date, totalSec, plays)
            }.maxWithOrNull(
                compareBy<Triple<LocalDate, Long, List<PersonalPatternPlayRow>>> { it.second }
                    .thenBy { it.third.size }
                    .thenBy { it.first },
            ) ?: return null

    val (date, totalSec, plays) = best
    val hours = "%.1fh".format(Locale.US, totalSec / PATTERN_SECONDS_PER_HOUR)
    val dateLabel = "${date.format(PATTERN_SHORT_DATE_FORMATTER)}, ${date.year}"
    val rep = plays.maxByOrNull { sanitizedWatchedDurationSec(it.watchedDurationSec, it.durationMs) } ?: plays.last()
    return WrappedPatternCandidate(
        id = "timely_festive_dec_binge:$date",
        kind = "timely_festive_dec_binge",
        family = PatternFamily.SEASONAL,
        theme = SeasonTheme.FESTIVE,
        eyebrow = themeEyebrow(SeasonTheme.FESTIVE),
        surpriseScore = SCORE_SEASONAL_PERSONALITY_BASE,
        headline = "Biggest December Binge",
        subtitle = "Logged $hours across ${plays.size} plays on $dateLabel",
        metricLabel = "$hours • ${plays.size} plays",
        mediaRef = rep.toMediaRef(),
        dedupeKey = "timely_festive_dec_binge:$date",
    )
}

internal fun detectHalloweenMidnightFinish(
    ctx: TimelyHighlightsContext,
    dated: List<DatedPlay>,
): WrappedPatternCandidate? {
    val zone = ctx.timeZone ?: return null
    if (ctx.enrichedMetadata.isEmpty()) return null
    var bestPlay: PersonalPatternPlayRow? = null
    var bestSecOfDay = -1
    var bestTimeLabel = ""
    var bestYear = 0

    for ((play, d) in dated) {
        if (!play.isWatched || d.year >= ctx.today.year) continue
        val inOctWindow = d.month == Month.OCTOBER || (d.month == Month.NOVEMBER && d.dayOfMonth == 1)
        if (!inOctWindow) continue
        val meta = resolvePlayEnrichedMetadata(play, ctx.enrichedMetadata) ?: continue
        if (meta.genres.none { it.trim().lowercase() in HALLOWEEN_GENRES }) continue
        val localTime = Instant.ofEpochMilli(play.stoppedAtMs).atZone(zone).toLocalTime()
        if (localTime.hour >= HALLOWEEN_MIDNIGHT_MAX_HOUR) continue
        val secOfDay = localTime.toSecondOfDay()
        if (secOfDay > bestSecOfDay) {
            bestSecOfDay = secOfDay
            bestPlay = play
            bestTimeLabel = localTime.format(PATTERN_LOCAL_TIME_FORMATTER)
            bestYear = d.year
        }
    }
    val winner = bestPlay ?: return null
    val title = displayTitleOf(winner)
    return WrappedPatternCandidate(
        id = "timely_halloween_midnight:${winner.ratingKey}",
        kind = "timely_halloween_midnight",
        family = PatternFamily.SEASONAL,
        theme = SeasonTheme.HALLOWEEN,
        eyebrow = themeEyebrow(SeasonTheme.HALLOWEEN),
        surpriseScore = SCORE_SEASONAL_PERSONALITY_BASE + SCORE_SEASONAL_PERSONALITY_BONUS,
        headline = "Midnight Scare: $bestTimeLabel",
        subtitle = "Finished $title at $bestTimeLabel local time during October $bestYear",
        metricLabel = "$bestTimeLabel • $bestYear",
        mediaRef = winner.toMediaRef(),
        dedupeKey = canonicalTitleKey(winner),
    )
}

internal fun detectHalloweenWeekMoviePeak(
    dated: List<DatedPlay>,
    currentYear: Int,
): WrappedPatternCandidate? {
    val moviesByYear = LinkedHashMap<Int, LinkedHashMap<String, PersonalPatternPlayRow>>()
    for ((play, d) in dated) {
        if (!play.isWatched || !play.mediaType.equals("movie", ignoreCase = true) || d.year >= currentYear) continue
        val inWeek =
            (d.month == Month.OCTOBER && d.dayOfMonth >= HALLOWEEN_WEEK_START_DAY) ||
                (d.month == Month.NOVEMBER && d.dayOfMonth == 1)
        if (!inWeek) continue
        val map = moviesByYear.getOrPut(d.year) { LinkedHashMap() }
        map.putIfAbsent(normalizeMovieKey(play.title, play.year), play)
    }
    val best =
        moviesByYear.entries
            .filter { it.value.size >= HALLOWEEN_WEEK_MIN_MOVIES }
            .maxWithOrNull(
                compareBy<Map.Entry<Int, LinkedHashMap<String, PersonalPatternPlayRow>>> { it.value.size }
                    .thenBy { it.key },
            ) ?: return null
    val year = best.key
    val count = best.value.size
    val sample = best.value.values.map { it.title }.take(HIGHLIGHTS_MAX_SAMPLE_TITLES)
    val rep = best.value.values.first()
    val score =
        (SCORE_SEASONAL_PERSONALITY_BASE + (count - HALLOWEEN_WEEK_MIN_MOVIES) * SCORE_SEASONAL_PERSONALITY_BONUS)
            .coerceAtMost(SCORE_SEASONAL_PERSONALITY_MAX)
    return WrappedPatternCandidate(
        id = "timely_halloween_week_peak:$year",
        kind = "timely_halloween_week_peak",
        family = PatternFamily.SEASONAL,
        theme = SeasonTheme.HALLOWEEN,
        eyebrow = themeEyebrow(SeasonTheme.HALLOWEEN),
        surpriseScore = score,
        headline = "Peak Halloween Week ($year)",
        subtitle = "Finished $count movies during Oct 25–Nov 1, $year including ${sample.joinToString(", ")}",
        metricLabel = "$count movies",
        mediaRef = rep.toMediaRef(),
        dedupeKey = "timely_halloween_week_peak:$year",
    )
}

internal fun detectYearEndMarathon(
    dated: List<DatedPlay>,
    currentNySeasonYear: Int,
): WrappedPatternCandidate? {
    val pastYearEndMovies =
        dated
            .filter { (play, d) ->
                if (!play.isWatched || !play.mediaType.equals("movie", ignoreCase = true)) return@filter false
                val seasonYear =
                    when {
                        d.month == Month.DECEMBER && d.dayOfMonth >= NY_MARATHON_DEC_START -> d.year
                        d.month == Month.JANUARY && d.dayOfMonth <= NYE_JAN_END_DAY -> d.year - 1
                        else -> null
                    }
                seasonYear != null && seasonYear < currentNySeasonYear
            }.map { it.play }
    return detectBest24hMarathon(
        watchedMovies = pastYearEndMovies,
        idPrefix = "timely_new_year_marathon",
        kind = "timely_new_year_marathon",
        theme = SeasonTheme.NEW_YEAR,
        headlinePrefix = "Year-End Marathon Record",
        contextLabel = "during a past year-end marathon",
    )
}


internal fun detectBest24hMarathon(
    watchedMovies: List<PersonalPatternPlayRow>,
    idPrefix: String,
    kind: String,
    theme: SeasonTheme,
    headlinePrefix: String,
    contextLabel: String,
): WrappedPatternCandidate? {
    if (watchedMovies.size < HIGHLIGHTS_MARATHON_MIN_MOVIES) return null
    var bestCount = 0
    var bestWatchSec = 0L
    var bestTitles: List<String> = emptyList()
    var bestFirst: PersonalPatternPlayRow? = null
    var left = 0
    for (right in watchedMovies.indices) {
        val endMs = watchedMovies[right].stoppedAtMs
        while (left < right && endMs - watchedMovies[left].stoppedAtMs > MILLIS_PER_UTC_DAY) {
            left++
        }
        val distinct = LinkedHashMap<String, PersonalPatternPlayRow>()
        for (idx in left..right) {
            val p = watchedMovies[idx]
            distinct.putIfAbsent(normalizeMovieKey(p.title, p.year), p)
        }
        if (distinct.size < HIGHLIGHTS_MARATHON_MIN_MOVIES) continue
        val watchSec = distinct.values.sumOf { sanitizedWatchedDurationSec(it.watchedDurationSec, it.durationMs) }
        if (distinct.size > bestCount || (distinct.size == bestCount && watchSec > bestWatchSec)) {
            bestCount = distinct.size
            bestWatchSec = watchSec
            bestTitles = distinct.values.map { it.title }
            bestFirst = distinct.values.first()
        }
    }
    if (bestCount < HIGHLIGHTS_MARATHON_MIN_MOVIES) return null
    val hours = (bestWatchSec.toDouble() / PATTERN_SECONDS_PER_HOUR).roundToInt().coerceAtLeast(1)
    val score =
        (SCORE_MARATHON_BASE + (bestCount - HIGHLIGHTS_MARATHON_MIN_MOVIES) * SCORE_MARATHON_EXTRA_BONUS)
            .coerceAtMost(SCORE_MARATHON_MAX)
    return WrappedPatternCandidate(
        id = "$idPrefix:$bestCount",
        kind = kind,
        family = PatternFamily.SEASONAL,
        theme = theme,
        eyebrow = themeEyebrow(theme),
        surpriseScore = score,
        headline = "$headlinePrefix: $bestCount Movies",
        subtitle = "Watched ${bestTitles.take(HIGHLIGHTS_MAX_SAMPLE_TITLES).joinToString(", ")} $contextLabel",
        metricLabel = "$bestCount movies • ${hours}h",
        mediaRef = bestFirst?.toMediaRef(),
        dedupeKey = "$idPrefix:$bestCount",
    )
}

