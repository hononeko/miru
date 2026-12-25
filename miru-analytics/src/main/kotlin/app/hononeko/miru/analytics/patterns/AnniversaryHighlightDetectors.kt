package app.hononeko.miru.analytics.patterns

import app.hononeko.miru.persistence.model.PersonalPatternPlayRow
import java.time.LocalDate
import java.time.Month

private const val MIN_RITUAL_PRIOR_YEARS = 2
private const val FESTIVE_RITUAL_START_DAY = 1
private const val FESTIVE_RITUAL_END_DAY = 26
private const val CHRISTMAS_EVE_DAY = 24
private const val CHRISTMAS_DAY = 25
private const val HALLOWEEN_LAST_START_DAY = 30
private const val VALENTINES_RITUAL_START_DAY = 13
private const val VALENTINES_DAY = 14
private const val VALENTINES_RITUAL_END_DAY = 15
private const val NYE_DEC_DAY = 31
internal const val NYE_JAN_END_DAY = 2
private const val SCORE_RITUAL_BASE = 90.0
private const val SCORE_RITUAL_YEAR_BONUS = 2.0
private const val SCORE_RITUAL_MAX = 98.0
private const val SCORE_LAST_YEAR_WATCH = 84.0

internal val HALLOWEEN_GENRES = setOf("horror", "thriller")
private val VALENTINES_GENRES = setOf("romance")

internal fun detectRecurringWindowRitual(
    datedPlays: List<DatedPlay>,
    idPrefix: String,
    kind: String,
    theme: SeasonTheme,
    headlinePrefix: String,
    periodLabel: String,
    yearBucketOf: (LocalDate) -> Int?,
    currentYearBucket: Int,
    allowCurrentYear: Boolean = false,
): WrappedPatternCandidate? {
    val yearsByKey = LinkedHashMap<String, MutableSet<Int>>()
    val latestPlayByKey = HashMap<String, PersonalPatternPlayRow>()

    for ((play, date) in datedPlays) {
        if (!play.isWatched) continue
        val bucketYear = yearBucketOf(date) ?: continue
        val key = canonicalTitleKey(play) ?: continue
        yearsByKey.getOrPut(key) { LinkedHashSet() } += bucketYear
        latestPlayByKey[key] = play
    }

    val best =
        yearsByKey.entries
            .mapNotNull { (key, years) ->
                val qualifies =
                    if (allowCurrentYear) {
                        years.size >= MIN_RITUAL_PRIOR_YEARS && years.any { it < currentYearBucket }
                    } else {
                        years.count { it < currentYearBucket } >= MIN_RITUAL_PRIOR_YEARS
                    }
                if (!qualifies) return@mapNotNull null
                val latest = latestPlayByKey[key] ?: return@mapNotNull null
                Triple(key, years.sorted(), latest)
            }.maxWithOrNull(
                compareBy<Triple<String, List<Int>, PersonalPatternPlayRow>> { it.second.size }
                    .thenBy { it.second.last() }
                    .thenByDescending { displayTitleOf(it.third).lowercase() },
            ) ?: return null

    val (titleKey, sortedYears, latestPlay) = best
    val title = displayTitleOf(latestPlay)
    val count = sortedYears.size
    val score = (SCORE_RITUAL_BASE + (count - MIN_RITUAL_PRIOR_YEARS) * SCORE_RITUAL_YEAR_BONUS).coerceAtMost(SCORE_RITUAL_MAX)
    return WrappedPatternCandidate(
        id = "$idPrefix:$titleKey",
        kind = kind,
        family = PatternFamily.SEASONAL,
        theme = theme,
        eyebrow = themeEyebrow(theme),
        surpriseScore = score,
        headline = "$headlinePrefix: $title",
        subtitle = "Watched during $periodLabel across $count years (${sortedYears.joinToString(", ")})",
        metricLabel = "$count years running",
        mediaRef = latestPlay.toMediaRef(),
        dedupeKey = titleKey,
    )
}


internal fun detectHalloween(ctx: TimelyHighlightsContext): List<WrappedPatternCandidate> {
    val dated = ctx.datedPlays()
    val candidates = ArrayList<WrappedPatternCandidate>()

    detectRecurringWindowRitual(
        datedPlays = dated,
        idPrefix = "timely_halloween_ritual",
        kind = "timely_halloween_ritual",
        theme = SeasonTheme.HALLOWEEN,
        headlinePrefix = "Every October",
        periodLabel = "October",
        yearBucketOf = { d ->
            when {
                d.month == Month.OCTOBER -> d.year
                d.month == Month.NOVEMBER && d.dayOfMonth == 1 -> d.year
                else -> null
            }
        },
        currentYearBucket = ctx.today.year,
    )?.let { candidates += it }

    candidates +=
        detectGenreTrackRecordAndDirector(
            ctx = ctx,
            targetGenres = HALLOWEEN_GENRES,
            theme = SeasonTheme.HALLOWEEN,
            genreId = "timely_halloween_genre",
            genreHeadline = "Horror & Thriller Track Record",
            genreDescriptor = "Horror & Thriller",
            directorIdPrefix = "timely_halloween_director",
            directorHeadlinePrefix = "Spooky Season Director",
        )

    val lastYear = ctx.today.year - 1
    val lastHalloweenPlay =
        dated
            .lastOrNull { (play, d) ->
                play.isWatched &&
                    d.year == lastYear &&
                    ((d.month == Month.OCTOBER && d.dayOfMonth >= HALLOWEEN_LAST_START_DAY) ||
                        (d.month == Month.NOVEMBER && d.dayOfMonth == 1))
            }
    if (lastHalloweenPlay != null) {
        val title = displayTitleOf(lastHalloweenPlay.play)
        val dateLabel = lastHalloweenPlay.localDate.format(PATTERN_SHORT_DATE_FORMATTER)
        candidates +=
            WrappedPatternCandidate(
                id = "timely_halloween_last_year:$lastYear",
                kind = "timely_halloween_last_year",
                family = PatternFamily.SEASONAL,
                theme = SeasonTheme.HALLOWEEN,
                eyebrow = themeEyebrow(SeasonTheme.HALLOWEEN),
                surpriseScore = SCORE_LAST_YEAR_WATCH,
                headline = "Last Halloween: $title",
                subtitle = "You celebrated Halloween $lastYear watching $title on $dateLabel",
                metricLabel = "$dateLabel, $lastYear",
                mediaRef = lastHalloweenPlay.play.toMediaRef(),
                dedupeKey = canonicalTitleKey(lastHalloweenPlay.play),
            )
    }

    detectHalloweenMidnightFinish(ctx, dated)?.let { candidates += it }
    detectHalloweenWeekMoviePeak(dated, ctx.today.year)?.let { candidates += it }

    return candidates
}

internal fun detectFestive(ctx: TimelyHighlightsContext): List<WrappedPatternCandidate> {
    val dated = ctx.datedPlays()
    val candidates = ArrayList<WrappedPatternCandidate>()

    detectRecurringWindowRitual(
        datedPlays = dated,
        idPrefix = "timely_festive_ritual",
        kind = "timely_festive_ritual",
        theme = SeasonTheme.FESTIVE,
        headlinePrefix = "Every December",
        periodLabel = "December",
        yearBucketOf = { d ->
            if (d.month == Month.DECEMBER && d.dayOfMonth in FESTIVE_RITUAL_START_DAY..FESTIVE_RITUAL_END_DAY) d.year else null
        },
        currentYearBucket = ctx.today.year,
        allowCurrentYear = true,
    )?.let { candidates += it }

    detectDecemberWatchTimeLift(dated, ctx.today.year)?.let { candidates += it }
    detectPastChristmasWatch(dated, ctx.today.year)?.let { candidates += it }
    detectHolidayCozyWeekRecord(dated, ctx.today.year, ctx.effectiveZone)?.let { candidates += it }
    detectFestiveFavorites(ctx, dated)?.let { candidates += it }
    detectDecemberBingeDay(dated, ctx.today, ctx.effectiveZone)?.let { candidates += it }
    detectFestiveHolidayTravel(ctx, dated)?.let { candidates += it }

    return candidates
}

private fun detectPastChristmasWatch(
    dated: List<DatedPlay>,
    currentYear: Int,
): WrappedPatternCandidate? {
    val christmasPlays =
        dated.filter { (play, d) ->
            play.isWatched &&
                d.year < currentYear &&
                d.month == Month.DECEMBER &&
                d.dayOfMonth in CHRISTMAS_EVE_DAY..CHRISTMAS_DAY
        }
    val latestYear = christmasPlays.maxOfOrNull { it.localDate.year } ?: return null
    val best =
        christmasPlays
            .filter { it.localDate.year == latestYear }
            .maxWithOrNull(
                compareBy<DatedPlay> { it.play.mediaType.equals("movie", ignoreCase = true) }
                    .thenBy { sanitizedWatchedDurationSec(it.play.watchedDurationSec, it.play.durationMs) }
                    .thenBy { it.play.stoppedAtMs },
            ) ?: return null
    val title = displayTitleOf(best.play)
    val dayLabel = if (best.localDate.dayOfMonth == CHRISTMAS_EVE_DAY) "Christmas Eve" else "Christmas Day"
    return WrappedPatternCandidate(
        id = "timely_festive_christmas:$latestYear",
        kind = "timely_festive_christmas",
        family = PatternFamily.SEASONAL,
        theme = SeasonTheme.FESTIVE,
        eyebrow = themeEyebrow(SeasonTheme.FESTIVE),
        surpriseScore = SCORE_LAST_YEAR_WATCH,
        headline = "$dayLabel Watch: $title",
        subtitle = "On $dayLabel $latestYear you settled in with $title",
        metricLabel = "$dayLabel $latestYear",
        mediaRef = best.play.toMediaRef(),
        dedupeKey = canonicalTitleKey(best.play),
    )
}


internal fun detectNewYear(ctx: TimelyHighlightsContext): List<WrappedPatternCandidate> {
    val dated = ctx.datedPlays()
    val currentNySeasonYear = if (ctx.today.month == Month.DECEMBER) ctx.today.year else ctx.today.year - 1
    val candidates = ArrayList<WrappedPatternCandidate>()

    detectRecurringWindowRitual(
        datedPlays = dated,
        idPrefix = "timely_new_year_ritual",
        kind = "timely_new_year_ritual",
        theme = SeasonTheme.NEW_YEAR,
        headlinePrefix = "Every New Year's",
        periodLabel = "New Year's",
        yearBucketOf = { d ->
            when {
                d.month == Month.DECEMBER && d.dayOfMonth == NYE_DEC_DAY -> d.year
                d.month == Month.JANUARY && d.dayOfMonth <= NYE_JAN_END_DAY -> d.year - 1
                else -> null
            }
        },
        currentYearBucket = currentNySeasonYear,
    )?.let { candidates += it }

    val lastNyPlay =
        dated
            .lastOrNull { (play, d) ->
                val seasonYear =
                    when {
                        d.month == Month.DECEMBER && d.dayOfMonth == NYE_DEC_DAY -> d.year
                        d.month == Month.JANUARY && d.dayOfMonth == 1 -> d.year - 1
                        else -> null
                    }
                play.isWatched && seasonYear != null && seasonYear < currentNySeasonYear
            }
    if (lastNyPlay != null) {
        val title = displayTitleOf(lastNyPlay.play)
        val dateLabel = lastNyPlay.localDate.format(PATTERN_SHORT_DATE_FORMATTER)
        val year = lastNyPlay.localDate.year
        candidates +=
            WrappedPatternCandidate(
                id = "timely_new_year_last_watch:$year",
                kind = "timely_new_year_last_watch",
                family = PatternFamily.SEASONAL,
                theme = SeasonTheme.NEW_YEAR,
                eyebrow = themeEyebrow(SeasonTheme.NEW_YEAR),
                surpriseScore = SCORE_LAST_YEAR_WATCH,
                headline = "Past New Year's Watch: $title",
                subtitle = "You rang in the new year with $title on $dateLabel, $year",
                metricLabel = "$dateLabel, $year",
                mediaRef = lastNyPlay.play.toMediaRef(),
                dedupeKey = canonicalTitleKey(lastNyPlay.play),
            )
    }

    detectYearEndMarathon(dated, currentNySeasonYear)?.let { candidates += it }
    detectClosingYearGenre(ctx, dated, ctx.today.year)?.let { candidates += it }

    return candidates
}

internal fun detectValentines(ctx: TimelyHighlightsContext): List<WrappedPatternCandidate> {
    val dated = ctx.datedPlays()
    val candidates = ArrayList<WrappedPatternCandidate>()

    detectRecurringWindowRitual(
        datedPlays = dated,
        idPrefix = "timely_valentines_ritual",
        kind = "timely_valentines_ritual",
        theme = SeasonTheme.VALENTINES,
        headlinePrefix = "Every Valentine's",
        periodLabel = "Valentine's week",
        yearBucketOf = { d ->
            if (d.month == Month.FEBRUARY && d.dayOfMonth in VALENTINES_RITUAL_START_DAY..VALENTINES_RITUAL_END_DAY) d.year else null
        },
        currentYearBucket = ctx.today.year,
    )?.let { candidates += it }

    val pastFeb14ByYear =
        dated
            .filter { (play, d) ->
                play.isWatched &&
                    d.year < ctx.today.year &&
                    d.month == Month.FEBRUARY &&
                    d.dayOfMonth == VALENTINES_DAY
            }.groupBy { it.localDate.year }
    val latestFeb14Year = pastFeb14ByYear.keys.maxOrNull()
    if (latestFeb14Year != null) {
        val feb14Plays = pastFeb14ByYear[latestFeb14Year].orEmpty()
        val distinctTitles = LinkedHashMap<String, PersonalPatternPlayRow>()
        for ((play, _) in feb14Plays) {
            val key = canonicalTitleKey(play) ?: continue
            distinctTitles.putIfAbsent(key, play)
        }
        val firstPlay = distinctTitles.values.firstOrNull()
        if (firstPlay != null) {
            if (distinctTitles.size >= 2) {
                val titles = distinctTitles.values.map { displayTitleOf(it) }.take(HIGHLIGHTS_MAX_SAMPLE_TITLES)
                candidates +=
                    WrappedPatternCandidate(
                        id = "timely_valentines_feb14:$latestFeb14Year",
                        kind = "timely_valentines_feb14",
                        family = PatternFamily.SEASONAL,
                        theme = SeasonTheme.VALENTINES,
                        eyebrow = themeEyebrow(SeasonTheme.VALENTINES),
                        surpriseScore = SCORE_LAST_YEAR_WATCH,
                        headline = "Feb 14 Double Feature ($latestFeb14Year)",
                        subtitle = "Watched ${titles.joinToString(", ")} on Valentine's Day $latestFeb14Year",
                        metricLabel = "${distinctTitles.size} titles on Feb 14",
                        mediaRef = firstPlay.toMediaRef(),
                        dedupeKey = canonicalTitleKey(firstPlay),
                    )
            } else {
                val title = displayTitleOf(firstPlay)
                candidates +=
                    WrappedPatternCandidate(
                        id = "timely_valentines_feb14:$latestFeb14Year",
                        kind = "timely_valentines_feb14",
                        family = PatternFamily.SEASONAL,
                        theme = SeasonTheme.VALENTINES,
                        eyebrow = themeEyebrow(SeasonTheme.VALENTINES),
                        surpriseScore = SCORE_LAST_YEAR_WATCH,
                        headline = "Last Valentine's: $title",
                        subtitle = "Watched $title on Valentine's Day $latestFeb14Year",
                        metricLabel = "Feb 14, $latestFeb14Year",
                        mediaRef = firstPlay.toMediaRef(),
                        dedupeKey = canonicalTitleKey(firstPlay),
                    )
            }
        }
    }

    candidates +=
        detectGenreTrackRecordAndDirector(
            ctx = ctx,
            targetGenres = VALENTINES_GENRES,
            theme = SeasonTheme.VALENTINES,
            genreId = "timely_valentines_genre",
            genreHeadline = "Romance Favorites",
            genreDescriptor = "Romance",
            directorIdPrefix = "timely_valentines_director",
            directorHeadlinePrefix = "Top Romance Director",
        )

    return candidates
}

