@file:Suppress("TooManyFunctions")

package app.hononeko.miru.analytics.patterns

import app.hononeko.miru.analytics.rollup.DEFAULT_WATCHED_THRESHOLD_PERCENT
import app.hononeko.miru.analytics.rollup.normalizeMovieKey
import app.hononeko.miru.analytics.rollup.normalizeShowTitle
import app.hononeko.miru.persistence.model.MovieImportDayBucket
import app.hononeko.miru.persistence.model.PersonalPatternPlayRow
import app.hononeko.miru.persistence.model.PriorMediaPlayRow
import java.time.Instant
import java.time.LocalDate
import java.time.Month
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

/** Increment whenever Timely Personal Highlights detector logic or payload semantics change. */
const val CURRENT_HIGHLIGHTS_DETECTOR_VERSION = 1

private const val MAX_HIGHLIGHT_CARDS = 3
private const val SECONDS_PER_HOUR = 3_600.0
private const val PERCENT_SCALE = 100.0
private const val MIN_RITUAL_PRIOR_YEARS = 2
private const val MIN_GENRE_TITLES = 3
private const val MIN_DIRECTOR_MOVIES = 2
private const val MAX_SAMPLE_TITLES = 3

private const val FESTIVE_RITUAL_START_DAY = 10
private const val FESTIVE_RITUAL_END_DAY = 26
private const val CHRISTMAS_EVE_DAY = 24
private const val CHRISTMAS_DAY = 25
private const val FESTIVE_LIFT_MIN_DEC_HOURS = 5.0
private const val FESTIVE_LIFT_MIN_MULTIPLIER = 1.25
private const val NON_DEC_MONTHS = 11.0

private const val HALLOWEEN_LAST_START_DAY = 30
private const val VALENTINES_RITUAL_START_DAY = 13
private const val VALENTINES_DAY = 14
private const val VALENTINES_RITUAL_END_DAY = 15
private const val NYE_DEC_DAY = 31
private const val NYE_JAN_END_DAY = 2

private const val SEASON_DELTA_MIN_INCOMING_HOURS = 5.0
private const val SEASON_DELTA_MIN_PREV_HOURS = 1.0
private const val SEASON_DELTA_MIN_ABS_PCT = 15.0

private const val ROLLING_STREAK_DAYS = 30L
private const val ROLLING_RECENT_DAYS = 90L
private const val ROLLING_YEAR_MONTHS = 12L
private const val EVERGREEN_STREAK_MIN_DAYS = 5

private const val SCORE_RITUAL_BASE = 90.0
private const val SCORE_RITUAL_YEAR_BONUS = 2.0
private const val SCORE_RITUAL_MAX = 98.0
private const val SCORE_LAST_YEAR_WATCH = 84.0
private const val SCORE_GENRE_BASE = 76.0
private const val SCORE_GENRE_TITLE_BONUS = 1.5
private const val SCORE_GENRE_MAX = 85.0
private const val SCORE_DIRECTOR_BASE = 80.0
private const val SCORE_DIRECTOR_MOVIE_BONUS = 3.0
private const val SCORE_DIRECTOR_MAX = 88.0
private const val SCORE_DEC_LIFT_BASE = 78.0
private const val SCORE_DEC_LIFT_SCALE = 8.0
private const val SCORE_DEC_LIFT_MAX = 87.0
private const val SCORE_SEASON_DELTA_BASE = 77.0
private const val SCORE_SEASON_DELTA_SCALE = 0.2
private const val SCORE_SEASON_DELTA_MAX = 86.0
private const val SCORE_EVERGREEN_STREAK_BASE = 76.0
private const val SCORE_EVERGREEN_STREAK_DAY_BONUS = 1.2
private const val SCORE_EVERGREEN_STREAK_MAX = 86.0

private val SHORT_DATE_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("MMM d", Locale.US)

private val HALLOWEEN_GENRES = setOf("horror", "thriller")
private val VALENTINES_GENRES = setOf("romance")

data class TimelyHighlightsContext(
    val today: LocalDate,
    val timeZone: ZoneId?,
    val hemisphere: Hemisphere = inferHemisphere(timeZone),
    val allPlays: List<PersonalPatternPlayRow>,
    val bulkImportedDays: Set<MovieImportDayBucket> = emptySet(),
    val watchedThresholdPercent: Int = DEFAULT_WATCHED_THRESHOLD_PERCENT,
    val enrichedMetadata: Map<MediaItemKey, EnrichedMediaMetadata> = emptyMap(),
) {
    val effectiveZone: ZoneId
        get() = timeZone ?: ZoneOffset.UTC

    internal val orderedPlays: List<PersonalPatternPlayRow> by lazy {
        allPlays.sortedWith(compareBy<PersonalPatternPlayRow> { it.stoppedAtMs }.thenBy { it.startedAtMs })
    }
}

data class TimelyHighlightsResult(
    val window: CalendarHighlightWindow,
    val patterns: List<WrappedPatternCandidate>,
)

/**
 * Evaluates calendar-gated Timely Personal Highlights for a single canonical viewer across all servers.
 *
 * When a Priority 1 holiday or Priority 2 astronomical season window is active, ONLY that window's detectors
 * run. If the active window yields 0 qualifying cards—or when today falls in [CalendarHighlightWindow.EVERGREEN]—
 * the engine falls back cleanly to non-seasonal Evergreen Rolling Personal Highlights (`window = EVERGREEN`,
 * `theme = null`).
 */
class TimelyHighlightsEngine(
    private val maxCards: Int = MAX_HIGHLIGHT_CARDS,
) {
    fun evaluate(ctx: TimelyHighlightsContext): TimelyHighlightsResult {
        val activeWindow = resolveCalendarHighlightWindow(ctx.today, ctx.hemisphere)
        if (ctx.allPlays.isEmpty() || maxCards <= 0) {
            return TimelyHighlightsResult(window = CalendarHighlightWindow.EVERGREEN, patterns = emptyList())
        }

        if (activeWindow != CalendarHighlightWindow.EVERGREEN) {
            val seasonalCandidates =
                when (activeWindow) {
                    CalendarHighlightWindow.HALLOWEEN -> detectHalloween(ctx)
                    CalendarHighlightWindow.FESTIVE -> detectFestive(ctx)
                    CalendarHighlightWindow.NEW_YEAR -> detectNewYear(ctx)
                    CalendarHighlightWindow.VALENTINES -> detectValentines(ctx)
                    CalendarHighlightWindow.SPRING,
                    CalendarHighlightWindow.SUMMER,
                    CalendarHighlightWindow.AUTUMN,
                    CalendarHighlightWindow.WINTER,
                    -> detectAstronomicalSeason(ctx, activeWindow)
                    CalendarHighlightWindow.EVERGREEN -> emptyList()
                }
            val selectedSeasonal = selectTopNonDuplicate(seasonalCandidates, maxCards)
            if (selectedSeasonal.isNotEmpty()) {
                return TimelyHighlightsResult(window = activeWindow, patterns = selectedSeasonal)
            }
        }

        val evergreenCandidates = detectEvergreen(ctx).map { it.copy(theme = null) }
        val selectedEvergreen = selectTopNonDuplicate(evergreenCandidates, maxCards)
        return TimelyHighlightsResult(
            window = CalendarHighlightWindow.EVERGREEN,
            patterns = selectedEvergreen,
        )
    }
}

private fun selectTopNonDuplicate(
    candidates: List<WrappedPatternCandidate>,
    maxCards: Int,
): List<WrappedPatternCandidate> {
    if (candidates.isEmpty() || maxCards <= 0) return emptyList()
    val sorted =
        candidates.sortedWith(
            compareByDescending<WrappedPatternCandidate> { it.surpriseScore }
                .thenBy { it.id },
        )
    val selected = ArrayList<WrappedPatternCandidate>(maxCards)
    val seenKeys = HashSet<String>()
    for (candidate in sorted) {
        if (selected.size >= maxCards) break
        val key = candidate.resolvedDedupeKey()
        if (key != null && !seenKeys.add(key)) continue
        selected += candidate
    }
    return selected
}

private data class DatedPlay(
    val play: PersonalPatternPlayRow,
    val localDate: LocalDate,
)

private fun TimelyHighlightsContext.datedPlays(): List<DatedPlay> {
    val zone = effectiveZone
    return orderedPlays.map { play ->
        DatedPlay(play = play, localDate = Instant.ofEpochMilli(play.stoppedAtMs).atZone(zone).toLocalDate())
    }
}

private fun displayTitleOf(play: PersonalPatternPlayRow): String =
    if (play.mediaType.equals("episode", ignoreCase = true)) {
        normalizeShowTitle(play.grandparentTitle, play.title)
    } else {
        play.title
    }

private fun canonicalTitleKey(play: PersonalPatternPlayRow): String? =
    when {
        play.mediaType.equals("movie", ignoreCase = true) -> "movie:${normalizeMovieKey(play.title, play.year)}"
        play.mediaType.equals("episode", ignoreCase = true) ->
            "show:${normalizeShowTitle(play.grandparentTitle, play.title).lowercase()}"
        else -> null
    }

private fun resolvePlayEnrichedMetadata(
    play: PersonalPatternPlayRow,
    enrichedMetadata: Map<MediaItemKey, EnrichedMediaMetadata>,
): EnrichedMediaMetadata? {
    if (enrichedMetadata.isEmpty()) return null
    if (play.mediaType.equals("episode", ignoreCase = true)) {
        val gpKey = play.grandparentRatingKey?.trim()?.takeIf { it.isNotEmpty() }
        if (gpKey != null) {
            enrichedMetadata[MediaItemKey(play.serverId, gpKey)]?.let { return it }
        }
    }
    return enrichedMetadata[MediaItemKey(play.serverId, play.ratingKey)]
}

private fun detectRecurringWindowRitual(
    datedPlays: List<DatedPlay>,
    idPrefix: String,
    kind: String,
    theme: SeasonTheme,
    headlinePrefix: String,
    periodLabel: String,
    yearBucketOf: (LocalDate) -> Int?,
    currentYearBucket: Int,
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
                val priorYears = years.filter { it < currentYearBucket }
                if (priorYears.size < MIN_RITUAL_PRIOR_YEARS) return@mapNotNull null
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
        surpriseScore = score,
        headline = "$headlinePrefix: $title",
        subtitle = "Watched during $periodLabel across $count years (${sortedYears.joinToString(", ")})",
        metricLabel = "$count years running",
        mediaRef = latestPlay.toMediaRef(),
        dedupeKey = titleKey,
    )
}

private fun detectGenreTrackRecordAndDirector(
    ctx: TimelyHighlightsContext,
    targetGenres: Set<String>,
    theme: SeasonTheme,
    genreId: String,
    genreHeadline: String,
    genreDescriptor: String,
    directorIdPrefix: String,
    directorHeadlinePrefix: String,
): List<WrappedPatternCandidate> {
    if (ctx.enrichedMetadata.isEmpty()) return emptyList()
    val matchedByTitle = LinkedHashMap<String, PersonalPatternPlayRow>()
    val moviesByDirector = LinkedHashMap<String, Pair<String, MutableMap<String, PersonalPatternPlayRow>>>()

    for (play in ctx.orderedPlays) {
        if (!play.isWatched) continue
        val meta = resolvePlayEnrichedMetadata(play, ctx.enrichedMetadata) ?: continue
        val matchesGenre = meta.genres.any { it.trim().lowercase() in targetGenres }
        if (!matchesGenre) continue
        val key = canonicalTitleKey(play) ?: continue
        matchedByTitle[key] = play

        if (play.mediaType.equals("movie", ignoreCase = true)) {
            val seenDirectors = HashSet<String>()
            for (rawDirector in meta.directors) {
                val display = rawDirector.trim()
                if (display.isEmpty()) continue
                val dKey = display.lowercase()
                if (!seenDirectors.add(dKey)) continue
                val (_, map) = moviesByDirector.getOrPut(dKey) { display to LinkedHashMap() }
                map[key] = play
            }
        }
    }

    val candidates = ArrayList<WrappedPatternCandidate>()
    if (matchedByTitle.size >= MIN_GENRE_TITLES) {
        val count = matchedByTitle.size
        val sampleTitles = matchedByTitle.values.map { displayTitleOf(it) }.distinct().take(MAX_SAMPLE_TITLES)
        val rep = matchedByTitle.values.last()
        val score = (SCORE_GENRE_BASE + (count - MIN_GENRE_TITLES) * SCORE_GENRE_TITLE_BONUS).coerceAtMost(SCORE_GENRE_MAX)
        candidates +=
            WrappedPatternCandidate(
                id = genreId,
                kind = genreId,
                family = PatternFamily.SEASONAL,
                theme = theme,
                surpriseScore = score,
                headline = genreHeadline,
                subtitle = "You've finished $count $genreDescriptor titles including ${sampleTitles.joinToString(", ")}",
                metricLabel = "$count titles",
                mediaRef = rep.toMediaRef(),
                dedupeKey = "genre:$genreId",
            )
    }

    val topDirector =
        moviesByDirector.entries
            .filter { it.value.second.size >= MIN_DIRECTOR_MOVIES }
            .maxWithOrNull(
                compareBy<Map.Entry<String, Pair<String, MutableMap<String, PersonalPatternPlayRow>>>> { it.value.second.size }
                    .thenByDescending { it.key },
            )
    if (topDirector != null) {
        val (directorName, moviesMap) = topDirector.value
        val count = moviesMap.size
        val sample = moviesMap.values.map { it.title }.distinct().take(MAX_SAMPLE_TITLES)
        val rep = moviesMap.values.last()
        val score =
            (SCORE_DIRECTOR_BASE + (count - MIN_DIRECTOR_MOVIES) * SCORE_DIRECTOR_MOVIE_BONUS)
                .coerceAtMost(SCORE_DIRECTOR_MAX)
        val slug = directorName.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_')
        candidates +=
            WrappedPatternCandidate(
                id = "$directorIdPrefix:$slug",
                kind = directorIdPrefix,
                family = PatternFamily.SEASONAL,
                theme = theme,
                surpriseScore = score,
                headline = "$directorHeadlinePrefix: $directorName",
                subtitle = "Watched $count $genreDescriptor films by $directorName including ${sample.joinToString(", ")}",
                metricLabel = "$count films",
                mediaRef = rep.toMediaRef(),
                dedupeKey = "director:${topDirector.key}",
            )
    }
    return candidates
}

private fun detectHalloween(ctx: TimelyHighlightsContext): List<WrappedPatternCandidate> {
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
        val dateLabel = lastHalloweenPlay.localDate.format(SHORT_DATE_FORMATTER)
        candidates +=
            WrappedPatternCandidate(
                id = "timely_halloween_last_year:$lastYear",
                kind = "timely_halloween_last_year",
                family = PatternFamily.SEASONAL,
                theme = SeasonTheme.HALLOWEEN,
                surpriseScore = SCORE_LAST_YEAR_WATCH,
                headline = "Last Halloween: $title",
                subtitle = "You celebrated Halloween $lastYear watching $title on $dateLabel",
                metricLabel = "$dateLabel, $lastYear",
                mediaRef = lastHalloweenPlay.play.toMediaRef(),
                dedupeKey = canonicalTitleKey(lastHalloweenPlay.play),
            )
    }

    return candidates
}

private fun detectFestive(ctx: TimelyHighlightsContext): List<WrappedPatternCandidate> {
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
    )?.let { candidates += it }

    detectDecemberWatchTimeLift(dated, ctx.today.year)?.let { candidates += it }

    val pastChristmasPlay =
        dated
            .lastOrNull { (play, d) ->
                play.isWatched &&
                    d.year < ctx.today.year &&
                    d.month == Month.DECEMBER &&
                    d.dayOfMonth in CHRISTMAS_EVE_DAY..CHRISTMAS_DAY
            }
    if (pastChristmasPlay != null) {
        val title = displayTitleOf(pastChristmasPlay.play)
        val dayLabel = if (pastChristmasPlay.localDate.dayOfMonth == CHRISTMAS_EVE_DAY) "Christmas Eve" else "Christmas Day"
        val year = pastChristmasPlay.localDate.year
        candidates +=
            WrappedPatternCandidate(
                id = "timely_festive_christmas:$year",
                kind = "timely_festive_christmas",
                family = PatternFamily.SEASONAL,
                theme = SeasonTheme.FESTIVE,
                surpriseScore = SCORE_LAST_YEAR_WATCH,
                headline = "$dayLabel Watch: $title",
                subtitle = "On $dayLabel $year you settled in with $title",
                metricLabel = "$dayLabel $year",
                mediaRef = pastChristmasPlay.play.toMediaRef(),
                dedupeKey = canonicalTitleKey(pastChristmasPlay.play),
            )
    }

    return candidates
}

private fun detectDecemberWatchTimeLift(
    dated: List<DatedPlay>,
    currentYear: Int,
): WrappedPatternCandidate? {
    val decSecByYear = HashMap<Int, Long>()
    val otherSecByYear = HashMap<Int, Long>()
    for ((play, d) in dated) {
        if (d.year >= currentYear) continue
        val sec = play.watchedDurationSec.coerceAtLeast(0).toLong()
        if (sec <= 0L) continue
        if (d.month == Month.DECEMBER) {
            decSecByYear[d.year] = (decSecByYear[d.year] ?: 0L) + sec
        } else {
            otherSecByYear[d.year] = (otherSecByYear[d.year] ?: 0L) + sec
        }
    }
    val qualifyingYears = decSecByYear.keys.filter { (otherSecByYear[it] ?: 0L) > 0L }
    if (qualifyingYears.isEmpty()) return null

    val avgDecHours = qualifyingYears.sumOf { decSecByYear[it] ?: 0L }.toDouble() / qualifyingYears.size / SECONDS_PER_HOUR
    val avgOtherMonthHours =
        qualifyingYears.sumOf { otherSecByYear[it] ?: 0L }.toDouble() / qualifyingYears.size / NON_DEC_MONTHS / SECONDS_PER_HOUR
    if (avgDecHours < FESTIVE_LIFT_MIN_DEC_HOURS || avgOtherMonthHours <= 0.0) return null

    val multiplier = avgDecHours / avgOtherMonthHours
    if (multiplier < FESTIVE_LIFT_MIN_MULTIPLIER) return null

    val liftPct = ((multiplier - 1.0) * PERCENT_SCALE).roundToInt()
    val score = (SCORE_DEC_LIFT_BASE + (multiplier - FESTIVE_LIFT_MIN_MULTIPLIER) * SCORE_DEC_LIFT_SCALE).coerceAtMost(SCORE_DEC_LIFT_MAX)
    return WrappedPatternCandidate(
        id = "timely_festive_december_lift",
        kind = "timely_festive_december_lift",
        family = PatternFamily.SEASONAL,
        theme = SeasonTheme.FESTIVE,
        surpriseScore = score,
        headline = "December Cozy Surge",
        subtitle =
            "Historically your December watch time averages ${avgDecHours.roundToInt()}h — " +
                "$liftPct% above your typical month",
        metricLabel = "+$liftPct% in Dec",
    )
}

private fun detectNewYear(ctx: TimelyHighlightsContext): List<WrappedPatternCandidate> {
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
        val dateLabel = lastNyPlay.localDate.format(SHORT_DATE_FORMATTER)
        val year = lastNyPlay.localDate.year
        candidates +=
            WrappedPatternCandidate(
                id = "timely_new_year_last_watch:$year",
                kind = "timely_new_year_last_watch",
                family = PatternFamily.SEASONAL,
                theme = SeasonTheme.NEW_YEAR,
                surpriseScore = SCORE_LAST_YEAR_WATCH,
                headline = "Past New Year's Watch: $title",
                subtitle = "You rang in the new year with $title on $dateLabel, $year",
                metricLabel = "$dateLabel, $year",
                mediaRef = lastNyPlay.play.toMediaRef(),
                dedupeKey = canonicalTitleKey(lastNyPlay.play),
            )
    }

    return candidates
}

private fun detectValentines(ctx: TimelyHighlightsContext): List<WrappedPatternCandidate> {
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
                val titles = distinctTitles.values.map { displayTitleOf(it) }.take(MAX_SAMPLE_TITLES)
                candidates +=
                    WrappedPatternCandidate(
                        id = "timely_valentines_feb14:$latestFeb14Year",
                        kind = "timely_valentines_feb14",
                        family = PatternFamily.SEASONAL,
                        theme = SeasonTheme.VALENTINES,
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

private enum class SeasonQuarter {
    DJF,
    MAM,
    JJA,
    SON,
}

private data class SeasonMapping(
    val incoming: SeasonQuarter,
    val preceding: SeasonQuarter,
    val incomingName: String,
    val precedingName: String,
)

private fun seasonMappingFor(
    window: CalendarHighlightWindow,
    hemisphere: Hemisphere,
): SeasonMapping? {
    val isNorth = hemisphere == Hemisphere.NORTHERN
    return when (window) {
        CalendarHighlightWindow.SPRING ->
            if (isNorth) {
                SeasonMapping(SeasonQuarter.MAM, SeasonQuarter.DJF, "Spring", "Winter")
            } else {
                SeasonMapping(SeasonQuarter.SON, SeasonQuarter.JJA, "Spring", "Winter")
            }
        CalendarHighlightWindow.SUMMER ->
            if (isNorth) {
                SeasonMapping(SeasonQuarter.JJA, SeasonQuarter.MAM, "Summer", "Spring")
            } else {
                SeasonMapping(SeasonQuarter.DJF, SeasonQuarter.SON, "Summer", "Spring")
            }
        CalendarHighlightWindow.AUTUMN ->
            if (isNorth) {
                SeasonMapping(SeasonQuarter.SON, SeasonQuarter.JJA, "Autumn", "Summer")
            } else {
                SeasonMapping(SeasonQuarter.MAM, SeasonQuarter.DJF, "Autumn", "Summer")
            }
        CalendarHighlightWindow.WINTER ->
            if (isNorth) {
                SeasonMapping(SeasonQuarter.DJF, SeasonQuarter.SON, "Winter", "Autumn")
            } else {
                SeasonMapping(SeasonQuarter.JJA, SeasonQuarter.MAM, "Winter", "Autumn")
            }
        else -> null
    }
}

private fun quarterOfDate(date: LocalDate): Pair<SeasonQuarter, Int> =
    when (date.month) {
        Month.DECEMBER -> SeasonQuarter.DJF to (date.year + 1)
        Month.JANUARY, Month.FEBRUARY -> SeasonQuarter.DJF to date.year
        Month.MARCH, Month.APRIL, Month.MAY -> SeasonQuarter.MAM to date.year
        Month.JUNE, Month.JULY, Month.AUGUST -> SeasonQuarter.JJA to date.year
        Month.SEPTEMBER, Month.OCTOBER, Month.NOVEMBER -> SeasonQuarter.SON to date.year
    }

private fun detectAstronomicalSeason(
    ctx: TimelyHighlightsContext,
    window: CalendarHighlightWindow,
): List<WrappedPatternCandidate> {
    val theme = window.theme ?: return emptyList()
    val mapping = seasonMappingFor(window, ctx.hemisphere) ?: return emptyList()
    val currentInstanceYear =
        if (mapping.incoming == SeasonQuarter.DJF && ctx.today.month == Month.DECEMBER) {
            ctx.today.year + 1
        } else {
            ctx.today.year
        }
    val dated = ctx.datedPlays()
    val candidates = ArrayList<WrappedPatternCandidate>()

    detectSeasonWatchDelta(dated, mapping, currentInstanceYear, theme)?.let { candidates += it }
    detectSeasonTopGenre(ctx, dated, mapping, currentInstanceYear, theme)?.let { candidates += it }
    detectRecurringWindowRitual(
        datedPlays = dated,
        idPrefix = "timely_season_ritual_${window.key}",
        kind = "timely_season_ritual",
        theme = theme,
        headlinePrefix = "${mapping.incomingName} Comfort Return",
        periodLabel = mapping.incomingName,
        yearBucketOf = { d ->
            val (q, instanceYear) = quarterOfDate(d)
            if (q == mapping.incoming) instanceYear else null
        },
        currentYearBucket = currentInstanceYear,
    )?.let { candidates += it }

    return candidates
}

private fun detectSeasonWatchDelta(
    dated: List<DatedPlay>,
    mapping: SeasonMapping,
    currentInstanceYear: Int,
    theme: SeasonTheme,
): WrappedPatternCandidate? {
    val incomingSecByYear = HashMap<Int, Long>()
    val prevSecByYear = HashMap<Int, Long>()
    for ((play, d) in dated) {
        val sec = play.watchedDurationSec.coerceAtLeast(0).toLong()
        if (sec <= 0L) continue
        val (q, instanceYear) = quarterOfDate(d)
        if (q == mapping.incoming && instanceYear < currentInstanceYear) {
            incomingSecByYear[instanceYear] = (incomingSecByYear[instanceYear] ?: 0L) + sec
        }
        val prevTargetYear =
            if (mapping.incoming == SeasonQuarter.DJF) {
                instanceYear + 1
            } else {
                instanceYear
            }
        if (q == mapping.preceding && prevTargetYear < currentInstanceYear) {
            prevSecByYear[prevTargetYear] = (prevSecByYear[prevTargetYear] ?: 0L) + sec
        }
    }
    val qualifyingYears = incomingSecByYear.keys.filter { (prevSecByYear[it] ?: 0L) > 0L }
    if (qualifyingYears.isEmpty()) return null

    val avgIncomingHours =
        qualifyingYears.sumOf { incomingSecByYear[it] ?: 0L }.toDouble() / qualifyingYears.size / SECONDS_PER_HOUR
    val avgPrevHours =
        qualifyingYears.sumOf { prevSecByYear[it] ?: 0L }.toDouble() / qualifyingYears.size / SECONDS_PER_HOUR
    if (avgIncomingHours < SEASON_DELTA_MIN_INCOMING_HOURS || avgPrevHours < SEASON_DELTA_MIN_PREV_HOURS) return null

    val deltaPct = ((avgIncomingHours - avgPrevHours) / avgPrevHours) * PERCENT_SCALE
    if (abs(deltaPct) < SEASON_DELTA_MIN_ABS_PCT) return null

    val roundedDelta = deltaPct.roundToInt()
    val sign = if (roundedDelta > 0) "+" else ""
    val headline =
        if (roundedDelta > 0) {
            "${mapping.incomingName} Watch Surge"
        } else {
            "Lighter ${mapping.incomingName} Viewing"
        }
    val score =
        (SCORE_SEASON_DELTA_BASE + (abs(deltaPct) - SEASON_DELTA_MIN_ABS_PCT) * SCORE_SEASON_DELTA_SCALE)
            .coerceAtMost(SCORE_SEASON_DELTA_MAX)
    return WrappedPatternCandidate(
        id = "timely_season_delta:${theme.code}",
        kind = "timely_season_delta",
        family = PatternFamily.SEASONAL,
        theme = theme,
        surpriseScore = score,
        headline = headline,
        subtitle =
            "Historically your ${mapping.incomingName} watch time shifts $sign$roundedDelta% " +
                "compared to ${mapping.precedingName}",
        metricLabel = "$sign$roundedDelta% vs ${mapping.precedingName}",
    )
}

private fun detectSeasonTopGenre(
    ctx: TimelyHighlightsContext,
    dated: List<DatedPlay>,
    mapping: SeasonMapping,
    currentInstanceYear: Int,
    theme: SeasonTheme,
): WrappedPatternCandidate? {
    if (ctx.enrichedMetadata.isEmpty()) return null
    val titlesByGenre = LinkedHashMap<String, Pair<String, MutableMap<String, PersonalPatternPlayRow>>>()
    for ((play, d) in dated) {
        if (!play.isWatched) continue
        val (q, instanceYear) = quarterOfDate(d)
        if (q != mapping.incoming || instanceYear >= currentInstanceYear) continue
        val meta = resolvePlayEnrichedMetadata(play, ctx.enrichedMetadata) ?: continue
        val titleKey = canonicalTitleKey(play) ?: continue
        val seenGenres = HashSet<String>()
        for (rawGenre in meta.genres) {
            val display = rawGenre.trim()
            if (display.isEmpty()) continue
            val gKey = display.lowercase()
            if (!seenGenres.add(gKey)) continue
            val (_, map) = titlesByGenre.getOrPut(gKey) { display to LinkedHashMap() }
            map[titleKey] = play
        }
    }
    val top =
        titlesByGenre.entries
            .filter { it.value.second.size >= MIN_GENRE_TITLES }
            .maxWithOrNull(
                compareBy<Map.Entry<String, Pair<String, MutableMap<String, PersonalPatternPlayRow>>>> { it.value.second.size }
                    .thenByDescending { it.key },
            ) ?: return null

    val (genreName, titleMap) = top.value
    val count = titleMap.size
    val sample = titleMap.values.map { displayTitleOf(it) }.distinct().take(MAX_SAMPLE_TITLES)
    val rep = titleMap.values.last()
    val score = (SCORE_GENRE_BASE + (count - MIN_GENRE_TITLES) * SCORE_GENRE_TITLE_BONUS).coerceAtMost(SCORE_GENRE_MAX)
    return WrappedPatternCandidate(
        id = "timely_season_genre:${theme.code}:${top.key}",
        kind = "timely_season_genre",
        family = PatternFamily.SEASONAL,
        theme = theme,
        surpriseScore = score,
        headline = "Your ${mapping.incomingName} Genre: $genreName",
        subtitle = "Across past ${mapping.incomingName}s you watched $count $genreName titles including ${sample.joinToString(", ")}",
        metricLabel = "$genreName • $count titles",
        mediaRef = rep.toMediaRef(),
        dedupeKey = "genre:${top.key}",
    )
}

private fun detectEvergreen(ctx: TimelyHighlightsContext): List<WrappedPatternCandidate> {
    val zone = ctx.effectiveZone
    val last30dStartMs = ctx.today.minusDays(ROLLING_STREAK_DAYS - 1L).atStartOfDay(zone).toInstant().toEpochMilli()
    val last90dStartMs = ctx.today.minusDays(ROLLING_RECENT_DAYS - 1L).atStartOfDay(zone).toInstant().toEpochMilli()
    val last12mStartMs = ctx.today.minusMonths(ROLLING_YEAR_MONTHS).atStartOfDay(zone).toInstant().toEpochMilli()

    val plays30d = ctx.orderedPlays.filter { it.stoppedAtMs >= last30dStartMs }
    val plays90d = ctx.orderedPlays.filter { it.stoppedAtMs >= last90dStartMs }
    val plays12m = ctx.orderedPlays.filter { it.stoppedAtMs >= last12mStartMs }
    val priorBefore90d =
        ctx.orderedPlays
            .filter { it.stoppedAtMs < last90dStartMs }
            .map { it.toPriorMediaPlayRow() }

    val ctx90d =
        WrappedPatternContext(
            year = ctx.today.year,
            timeZone = ctx.timeZone,
            hemisphere = ctx.hemisphere,
            plays = plays90d,
            priorPlays = priorBefore90d,
            bulkImportedDays = ctx.bulkImportedDays,
            watchedThresholdPercent = ctx.watchedThresholdPercent,
            enrichedMetadata = ctx.enrichedMetadata,
            referenceDate = ctx.today,
        )
    val ctx12m =
        WrappedPatternContext(
            year = ctx.today.year,
            timeZone = ctx.timeZone,
            hemisphere = ctx.hemisphere,
            plays = plays12m,
            priorPlays = emptyList(),
            bulkImportedDays = ctx.bulkImportedDays,
            watchedThresholdPercent = ctx.watchedThresholdPercent,
            enrichedMetadata = ctx.enrichedMetadata,
            referenceDate = ctx.today,
        )

    val candidates = ArrayList<WrappedPatternCandidate>()
    detectRecentWatchStreak(plays30d, ctx.today, zone)?.let { candidates += it }
    candidates += DirectorObsessionDetector.detect(ctx12m)

    val signatureGenre90d =
        SignatureGenreDetector.detect(
            ctx90d.copy(priorPlays = emptyList()),
        )
    if (signatureGenre90d.isNotEmpty()) {
        candidates += signatureGenre90d
    } else {
        candidates += SignatureGenreDetector.detect(ctx12m)
    }

    candidates += SeasonSpeedrunDetector.detect(ctx90d)
    candidates += DustCollectorDetector.detect(ctx90d)
    candidates += LongTimeNoSeeDetector.detect(ctx90d)
    candidates += MovieMarathonDetector.detect(ctx90d)
    candidates +=
        DataStreamedDetector.detect(ctx90d).map { candidate ->
            candidate.copy(
                id = "evergreen_data_streamed",
                subtitle = "Estimated total media data streamed over the last 90 days",
            )
        }
    return candidates
}

private fun detectRecentWatchStreak(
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
            "You've watched every day since ${streakStart.format(SHORT_DATE_FORMATTER)}"
        } else {
            "Watched every day from ${streakStart.format(SHORT_DATE_FORMATTER)} to ${streakEnd.format(SHORT_DATE_FORMATTER)}"
        }
    val score =
        (SCORE_EVERGREEN_STREAK_BASE + (longest - EVERGREEN_STREAK_MIN_DAYS) * SCORE_EVERGREEN_STREAK_DAY_BONUS)
            .coerceAtMost(SCORE_EVERGREEN_STREAK_MAX)
    return WrappedPatternCandidate(
        id = "evergreen_recent_streak:$longest",
        kind = "evergreen_recent_streak",
        family = PatternFamily.HABITS,
        theme = null,
        surpriseScore = score,
        headline = headline,
        subtitle = subtitle,
        metricLabel = "$longest days straight",
    )
}

private fun PersonalPatternPlayRow.toPriorMediaPlayRow(): PriorMediaPlayRow =
    PriorMediaPlayRow(
        mediaType = mediaType,
        title = title,
        grandparentTitle = grandparentTitle,
        year = year,
        parentIndex = parentIndex,
        mediaIndex = mediaIndex,
        durationMs = durationMs,
        watchedDurationSec = watchedDurationSec,
        isWatched = isWatched,
        stoppedAtMs = stoppedAtMs,
        serverId = serverId,
        ratingKey = ratingKey,
        grandparentRatingKey = grandparentRatingKey,
    )
