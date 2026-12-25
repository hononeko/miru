@file:Suppress("TooManyFunctions")

package app.hononeko.miru.analytics.patterns

import app.hononeko.miru.analytics.rollup.DEFAULT_WATCHED_THRESHOLD_PERCENT
import app.hononeko.miru.analytics.rollup.MILLIS_PER_UTC_DAY
import app.hononeko.miru.domain.normalizeMovieKey
import app.hononeko.miru.domain.normalizeShowTitle
import app.hononeko.miru.analytics.rollup.rollupUtcDay
import app.hononeko.miru.persistence.model.MovieImportDayBucket
import app.hononeko.miru.persistence.model.PersonalPatternPlayRow
import app.hononeko.miru.persistence.model.PriorHistoryPatternSummary
import app.hononeko.miru.persistence.model.PriorMediaPlayRow
import app.hononeko.miru.persistence.model.PriorTitlePatternSummary
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.Month
import java.time.ZoneId
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.roundToInt
import kotlin.random.Random

/** Increment whenever Timely Personal Highlights detector logic or payload semantics change. */
const val CURRENT_HIGHLIGHTS_DETECTOR_VERSION = 10

private const val MAX_HIGHLIGHT_CARDS = 3
private const val EVERGREEN_MAX_PER_FAMILY = 1
private const val SELECTION_WEIGHT_TEMPERATURE = 20.0
private const val MIN_SELECTION_WEIGHT = 1e-6
private const val SECONDS_PER_HOUR = 3_600.0
private const val MINUTES_PER_HOUR = 60.0
private const val HOURS_PER_DAY = 24
private const val PERCENT_SCALE = 100.0
private const val MIN_RITUAL_PRIOR_YEARS = 2
private const val MIN_GENRE_TITLES = 3
private const val MIN_DIRECTOR_MOVIES = 2
private const val MAX_SAMPLE_TITLES = 3
private const val DAYS_PER_MONTH_APPROX = 30.4375
private const val MONTHS_PER_YEAR = 12
private const val SPRING_CLEANING_MIN_WAIT_MS = 365L * MILLIS_PER_UTC_DAY
private const val FRESH_SERIES_MIN_COUNT = 3
private const val SUMMER_NIGHT_SHIFT_MIN_PLAYS = 10
private const val SUMMER_NIGHT_SHIFT_MIN_MINUTES = 45.0
private const val NIGHT_ANCHOR_HOUR = 5
private const val SUMMER_ROAD_MIN_HOURS = 2.0
private const val AUTUMN_SERIES_MIN_HOURS = 5.0
private const val AUTUMN_SERIES_MIN_SWING = 0.15
private const val MARATHON_MIN_MOVIES = 2
private const val WINTER_EPIC_MIN_DURATION_MS = 135L * 60L * 1_000L
private const val WINTER_EPIC_MIN_COUNT = 2
private const val DEC_BINGE_MIN_HOURS = 4.0
private const val DEC_BINGE_MIN_PLAYS = 3
private const val HALLOWEEN_MIDNIGHT_MAX_HOUR = 5
private const val HALLOWEEN_WEEK_START_DAY = 25
private const val HALLOWEEN_WEEK_MIN_MOVIES = 3
private const val NY_MARATHON_DEC_START = 26
private const val CLOSING_YEAR_DEC_START = 15
private const val EVERGREEN_SEASON_FINISHER_MIN = 2

private const val FESTIVE_RITUAL_START_DAY = 1
private const val FESTIVE_RITUAL_END_DAY = 26
private const val CHRISTMAS_EVE_DAY = 24
private const val CHRISTMAS_DAY = 25
private const val FESTIVE_LIFT_MIN_DEC_HOURS = 5.0
private const val FESTIVE_LIFT_MIN_MULTIPLIER = 1.25
private const val FESTIVE_LIFT_MIN_OTHER_MONTHS = 3
private const val FESTIVE_COZY_WEEK_DEC_START = 23
private const val FESTIVE_COZY_WEEK_MIN_HOURS = 8.0
private const val FESTIVE_COZY_WEEK_MIN_PLAYS = 4
private const val FESTIVE_TRAVEL_DEC_START = 20
private const val FESTIVE_TRAVEL_MIN_HOURS = 2.0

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
private const val SCORE_SEASONAL_PERSONALITY_BASE = 79.0
private const val SCORE_SEASONAL_PERSONALITY_BONUS = 2.0
private const val SCORE_SEASONAL_PERSONALITY_MAX = 88.0
private const val SCORE_MARATHON_BASE = 80.0
private const val SCORE_MARATHON_EXTRA_BONUS = 3.0
private const val SCORE_MARATHON_MAX = 89.0

private val SHORT_DATE_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("MMM d", Locale.US)
private val LOCAL_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)

private val HALLOWEEN_GENRES = setOf("horror", "thriller")
private val VALENTINES_GENRES = setOf("romance")
private val SUMMER_BLOCKBUSTER_GENRES = setOf("action", "adventure", "sci-fi", "science fiction")
private val AUTUMN_MOOD_GENRES = setOf("drama", "mystery", "crime")
private val WINTER_EPIC_GENRES = setOf("fantasy", "sci-fi", "science fiction")
private val FESTIVE_COZY_GENRES = setOf("family", "animation", "comedy")

private fun themeEyebrow(theme: SeasonTheme): String =
    when (theme) {
        SeasonTheme.FESTIVE -> "Festive Season"
        SeasonTheme.HALLOWEEN -> "Spooky Season"
        SeasonTheme.VALENTINES -> "Valentine's"
        SeasonTheme.NEW_YEAR -> "New Year's"
        SeasonTheme.SPRING -> "Hello Spring"
        SeasonTheme.SUMMER -> "Summer Mode"
        SeasonTheme.AUTUMN -> "Autumn Return"
        SeasonTheme.WINTER -> "Winter Mode"
    }

data class TimelyHighlightsContext(
    val today: LocalDate,
    val timeZone: ZoneId?,
    val hemisphere: Hemisphere = inferHemisphere(timeZone),
    val allPlays: List<PersonalPatternPlayRow>,
    val priorSummary: PriorHistoryPatternSummary? = null,
    val bulkImportedDays: Set<MovieImportDayBucket> = emptySet(),
    val watchedThresholdPercent: Int = DEFAULT_WATCHED_THRESHOLD_PERCENT,
    val enrichedMetadata: Map<MediaItemKey, EnrichedMediaMetadata> = emptyMap(),
) {
    val effectiveZone: ZoneId
        get() = timeZone ?: ZoneOffset.UTC

    internal val orderedPlays: List<PersonalPatternPlayRow> by lazy {
        allPlays.sortedWith(compareBy<PersonalPatternPlayRow> { it.stoppedAtMs }.thenBy { it.startedAtMs })
    }

    /** Non-music plays for watch/viewing seasonal highlights; music tracks are excluded from "watched" narratives. */
    internal val watchedOrderedPlays: List<PersonalPatternPlayRow> by lazy {
        orderedPlays.filterNot { isMusicMediaType(it.mediaType) }
    }
}

data class TimelyHighlightsResult(
    val window: CalendarHighlightWindow,
    val patterns: List<WrappedPatternCandidate>,
)

/**
 * Full qualifying candidate pools partitioned by priority tier (Seasonal > Evergreen) so
 * snapshots can persist the complete collection and rotate displayed cards at read time.
 */
data class TimelyHighlightsCandidatePool(
    val window: CalendarHighlightWindow,
    val seasonalCandidates: List<WrappedPatternCandidate>,
    val evergreenCandidates: List<WrappedPatternCandidate>,
)

/**
 * Computes a deterministic 64-bit rotation seed for `(viewerScopeKey, windowKey, rotationBucket)`
 * using SHA-256 so consecutive rotation buckets (e.g. adjacent local dates) produce well-dispersed,
 * cross-JVM-identical seeds.
 */
internal fun highlightsRotationSeed(
    viewerScopeKey: String,
    windowKey: String,
    rotationBucket: String,
): Long {
    val digest =
        MessageDigest
            .getInstance("SHA-256")
            .digest("$viewerScopeKey|$windowKey|$rotationBucket".toByteArray(Charsets.UTF_8))
    var seed = 0L
    for (i in 0 until Long.SIZE_BYTES) {
        seed = (seed shl Byte.SIZE_BITS) or (digest[i].toLong() and 0xFFL)
    }
    return seed
}

/**
 * Evaluates calendar-gated Timely Personal Highlights for a single canonical viewer across all servers.
 *
 * When a Priority 1 holiday or Priority 2 astronomical season window is active, seasonal highlights
 * strictly take priority over general/evergreen highlights:
 * - If enough non-conflicting seasonal highlights qualify to fill [maxCards], ONLY seasonal
 *   highlights are selected.
 * - If 1..<[maxCards] seasonal highlights qualify, they claim the leading slots and remaining
 *   slots are backfilled from qualifying Evergreen Rolling Personal Highlights (`theme = null`).
 * - If 0 seasonal highlights qualify—or when today falls in [CalendarHighlightWindow.EVERGREEN]—
 *   the engine falls back cleanly to Evergreen (`window = EVERGREEN`, `theme = null`).
 */
class TimelyHighlightsEngine(
    internal val maxCards: Int = MAX_HIGHLIGHT_CARDS,
) {
    /**
     * Evaluates the full qualifying candidate pools partitioned by priority tier without slicing to
     * [maxCards], enabling snapshot persistence and read-time rotation.
     */
    fun evaluatePools(ctx: TimelyHighlightsContext): TimelyHighlightsCandidatePool {
        val activeWindow = resolveCalendarHighlightWindow(ctx.today, ctx.hemisphere)
        if (ctx.allPlays.isEmpty() || maxCards <= 0) {
            return TimelyHighlightsCandidatePool(
                window = CalendarHighlightWindow.EVERGREEN,
                seasonalCandidates = emptyList(),
                evergreenCandidates = emptyList(),
            )
        }

        val seasonalCandidates =
            if (activeWindow != CalendarHighlightWindow.EVERGREEN) {
                canonicalizeCandidates(detectSeasonalWindow(ctx, activeWindow))
            } else {
                emptyList()
            }

        val seasonalFillsAllSlots =
            seasonalCandidates.isNotEmpty() &&
                countMaxSelectableSeasonal(seasonalCandidates) >= maxCards

        val evergreenCandidates =
            if (seasonalFillsAllSlots) {
                emptyList()
            } else {
                canonicalizeCandidates(detectEvergreen(ctx).map { it.copy(theme = null) })
            }

        val effectiveWindow =
            if (seasonalCandidates.isNotEmpty()) activeWindow else CalendarHighlightWindow.EVERGREEN

        return TimelyHighlightsCandidatePool(
            window = effectiveWindow,
            seasonalCandidates = seasonalCandidates,
            evergreenCandidates = evergreenCandidates,
        )
    }

    /**
     * Evaluates and selects up to [maxCards] highlights.
     *
     * When [rotationSeed] is provided, applies score-weighted stratified random sampling within
     * each priority tier (Seasonal first, Evergreen second) while preserving `maxPerFamily = 1` on
     * Evergreen and dedupe-key uniqueness across both tiers. When [rotationSeed] is `null`, selects
     * deterministically by highest `surpriseScore`.
     */
    fun evaluate(
        ctx: TimelyHighlightsContext,
        rotationSeed: Long? = null,
    ): TimelyHighlightsResult {
        val pool = evaluatePools(ctx)
        val selected =
            selectStratifiedHighlights(
                seasonalCandidates = pool.seasonalCandidates,
                evergreenCandidates = pool.evergreenCandidates,
                maxCards = maxCards,
                rotationSeed = rotationSeed,
                idOf = { it.id },
                familyOf = { it.family.code },
                scoreOf = { it.surpriseScore },
                dedupeKeyOf = { it.resolvedDedupeKey() },
            )
        return TimelyHighlightsResult(
            window = pool.window,
            patterns = selected,
        )
    }
}

private fun detectSeasonalWindow(
    ctx: TimelyHighlightsContext,
    activeWindow: CalendarHighlightWindow,
): List<WrappedPatternCandidate> =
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

private fun canonicalizeCandidates(candidates: List<WrappedPatternCandidate>): List<WrappedPatternCandidate> {
    if (candidates.isEmpty()) return emptyList()
    return canonicalizeItems(candidates, idOf = { it.id }, scoreOf = { it.surpriseScore })
}

private fun countMaxSelectableSeasonal(seasonalCandidates: List<WrappedPatternCandidate>): Int {
    var nullKeyCount = 0
    val distinctKeys = HashSet<String>()
    for (candidate in seasonalCandidates) {
        val key = candidate.resolvedDedupeKey()
        if (key == null) {
            nullKeyCount++
        } else {
            distinctKeys += key
        }
    }
    return nullKeyCount + distinctKeys.size
}

private fun <T> canonicalizeItems(
    items: List<T>,
    idOf: (T) -> String,
    scoreOf: (T) -> Double,
): List<T> {
    if (items.isEmpty()) return emptyList()
    val sorted =
        items.sortedWith(
            compareByDescending<T> { safeScore(scoreOf(it)) }
                .thenBy(idOf),
        )
    val seenIds = HashSet<String>(sorted.size)
    val unique = ArrayList<T>(sorted.size)
    for (item in sorted) {
        if (seenIds.add(idOf(item))) {
            unique += item
        }
    }
    return unique
}

/**
 * Selects up to [maxCards] highlights from prioritized [seasonalCandidates] (Tier 1) and
 * [evergreenCandidates] (Tier 2).
 *
 * Guarantees:
 * - Seasonal candidates strictly claim slots ahead of evergreen candidates and are never displaced.
 * - Deduplicates by `id` and resolved dedupe key across both tiers.
 * - Enforces [evergreenMaxPerFamily] (default `1`) within the evergreen tier.
 * - Returns all eligible items in deterministic score order when they fit without conflict.
 * - Uses score-weighted sampling without replacement when [rotationSeed] is non-null and a choice
 *   exists, ordering each tier's chosen cards by `surpriseScore desc, id asc`.
 */
@Suppress("LongParameterList")
internal fun <T> selectStratifiedHighlights(
    seasonalCandidates: List<T>,
    evergreenCandidates: List<T>,
    maxCards: Int,
    rotationSeed: Long?,
    idOf: (T) -> String,
    familyOf: (T) -> String,
    scoreOf: (T) -> Double,
    dedupeKeyOf: (T) -> String?,
    evergreenMaxPerFamily: Int = EVERGREEN_MAX_PER_FAMILY,
): List<T> {
    if (maxCards <= 0) return emptyList()
    val random = rotationSeed?.let { Random(it) }
    val seenIds = HashSet<String>()
    val seenKeys = HashSet<String>()

    val canonicalSeasonal = canonicalizeItems(seasonalCandidates, idOf, scoreOf)
    val selectedSeasonal =
        selectFromTier(
            candidates = canonicalSeasonal,
            slots = maxCards,
            maxPerFamily = Int.MAX_VALUE,
            random = random,
            seenIds = seenIds,
            seenKeys = seenKeys,
            idOf = idOf,
            familyOf = familyOf,
            scoreOf = scoreOf,
            dedupeKeyOf = dedupeKeyOf,
        )

    val remainingSlots = maxCards - selectedSeasonal.size
    if (remainingSlots <= 0 || evergreenCandidates.isEmpty()) {
        return selectedSeasonal
    }

    val canonicalEvergreen = canonicalizeItems(evergreenCandidates, idOf, scoreOf)
    val selectedEvergreen =
        selectFromTier(
            candidates = canonicalEvergreen,
            slots = remainingSlots,
            maxPerFamily = evergreenMaxPerFamily,
            random = random,
            seenIds = seenIds,
            seenKeys = seenKeys,
            idOf = idOf,
            familyOf = familyOf,
            scoreOf = scoreOf,
            dedupeKeyOf = dedupeKeyOf,
        )

    return selectedSeasonal + selectedEvergreen
}

@Suppress("LongParameterList")
private fun <T> selectFromTier(
    candidates: List<T>,
    slots: Int,
    maxPerFamily: Int,
    random: Random?,
    seenIds: MutableSet<String>,
    seenKeys: MutableSet<String>,
    idOf: (T) -> String,
    familyOf: (T) -> String,
    scoreOf: (T) -> Double,
    dedupeKeyOf: (T) -> String?,
): List<T> {
    if (candidates.isEmpty() || slots <= 0) return emptyList()
    val initiallyEligible =
        candidates.filter { candidate ->
            val id = idOf(candidate)
            val key = dedupeKeyOf(candidate)
            id !in seenIds && (key == null || key !in seenKeys)
        }
    if (initiallyEligible.isEmpty()) return emptyList()

    if (random == null || allFitWithoutConflict(initiallyEligible, slots, maxPerFamily, familyOf, dedupeKeyOf)) {
        return selectDeterministicallyFromTier(
            eligible = initiallyEligible,
            slots = slots,
            maxPerFamily = maxPerFamily,
            seenIds = seenIds,
            seenKeys = seenKeys,
            idOf = idOf,
            familyOf = familyOf,
            dedupeKeyOf = dedupeKeyOf,
        )
    }

    val remaining = initiallyEligible.toMutableList()
    val familyCounts = HashMap<String, Int>()
    val selected = ArrayList<T>(slots)

    while (selected.size < slots && remaining.isNotEmpty()) {
        remaining.removeAll { candidate ->
            val familyCount = familyCounts[familyOf(candidate)] ?: 0
            val key = dedupeKeyOf(candidate)
            familyCount >= maxPerFamily ||
                idOf(candidate) in seenIds ||
                (key != null && key in seenKeys)
        }
        if (remaining.isEmpty()) break

        val chosenIndex = weightedDrawIndex(remaining, scoreOf, random)
        val chosen = remaining.removeAt(chosenIndex)
        selected += chosen
        seenIds += idOf(chosen)
        dedupeKeyOf(chosen)?.let { seenKeys += it }
        val family = familyOf(chosen)
        familyCounts[family] = (familyCounts[family] ?: 0) + 1
    }

    return selected.sortedWith(
        compareByDescending<T> { safeScore(scoreOf(it)) }
            .thenBy(idOf),
    )
}

private fun <T> allFitWithoutConflict(
    candidates: List<T>,
    slots: Int,
    maxPerFamily: Int,
    familyOf: (T) -> String,
    dedupeKeyOf: (T) -> String?,
): Boolean {
    if (candidates.size > slots) return false
    val familyCounts = HashMap<String, Int>()
    val keys = HashSet<String>()
    for (candidate in candidates) {
        val family = familyOf(candidate)
        val count = (familyCounts[family] ?: 0) + 1
        if (count > maxPerFamily) return false
        familyCounts[family] = count
        val key = dedupeKeyOf(candidate)
        if (key != null && !keys.add(key)) return false
    }
    return true
}

@Suppress("LongParameterList")
private fun <T> selectDeterministicallyFromTier(
    eligible: List<T>,
    slots: Int,
    maxPerFamily: Int,
    seenIds: MutableSet<String>,
    seenKeys: MutableSet<String>,
    idOf: (T) -> String,
    familyOf: (T) -> String,
    dedupeKeyOf: (T) -> String?,
): List<T> {
    val selected = ArrayList<T>(slots)
    val familyCounts = HashMap<String, Int>()
    for (candidate in eligible) {
        if (selected.size >= slots) break
        val family = familyOf(candidate)
        val familyCount = familyCounts[family] ?: 0
        if (familyCount >= maxPerFamily) continue
        val key = dedupeKeyOf(candidate)
        if (key != null && key in seenKeys) continue
        selected += candidate
        seenIds += idOf(candidate)
        familyCounts[family] = familyCount + 1
        if (key != null) {
            seenKeys += key
        }
    }
    return selected
}

private fun <T> weightedDrawIndex(
    candidates: List<T>,
    scoreOf: (T) -> Double,
    random: Random,
): Int {
    if (candidates.size <= 1) return 0
    val maxScore = candidates.maxOf { safeScore(scoreOf(it)) }
    val weights = DoubleArray(candidates.size)
    var totalWeight = 0.0
    for (i in candidates.indices) {
        val score = safeScore(scoreOf(candidates[i]))
        val weight = exp((score - maxScore) / SELECTION_WEIGHT_TEMPERATURE).coerceAtLeast(MIN_SELECTION_WEIGHT)
        weights[i] = weight
        totalWeight += weight
    }
    var threshold = random.nextDouble() * totalWeight
    for (i in weights.indices) {
        threshold -= weights[i]
        if (threshold <= 0.0) return i
    }
    return candidates.lastIndex
}

private fun safeScore(score: Double): Double = if (score.isFinite()) score else 0.0

private data class DatedPlay(
    val play: PersonalPatternPlayRow,
    val localDate: LocalDate,
)

private fun TimelyHighlightsContext.datedPlays(): List<DatedPlay> {
    val zone = effectiveZone
    return watchedOrderedPlays.map { play ->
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

@Suppress("LongParameterList")
private fun detectRecurringWindowRitual(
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
                eyebrow = themeEyebrow(theme),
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
                eyebrow = themeEyebrow(theme),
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

private fun detectDecemberWatchTimeLift(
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

    val avgDecHours = qualifyingYears.sumOf { decSecByYear[it] ?: 0L }.toDouble() / qualifyingYears.size / SECONDS_PER_HOUR
    val totalOtherMonths = qualifyingYears.sumOf { otherMonthsByYear[it]?.size ?: 0 }
    val avgOtherMonthHours =
        qualifyingYears.sumOf { otherSecByYear[it] ?: 0L }.toDouble() / totalOtherMonths / SECONDS_PER_HOUR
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
        eyebrow = themeEyebrow(SeasonTheme.FESTIVE),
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

    when (window) {
        CalendarHighlightWindow.SPRING -> {
            detectSpringCleaning(ctx, dated, mapping, currentInstanceYear)?.let { candidates += it }
            detectFreshSeriesStart(dated, mapping, currentInstanceYear)?.let { candidates += it }
        }
        CalendarHighlightWindow.SUMMER -> {
            detectSummerNightShift(ctx, dated, mapping, currentInstanceYear)?.let { candidates += it }
            detectSummerBlockbusters(ctx)?.let { candidates += it }
            detectSummerOnTheRoad(ctx, dated, mapping, currentInstanceYear)?.let { candidates += it }
        }
        CalendarHighlightWindow.AUTUMN -> {
            detectSeriesSeasonReturns(dated, mapping, currentInstanceYear)?.let { candidates += it }
            detectAutumnMood(ctx, dated, mapping, currentInstanceYear)?.let { candidates += it }
        }
        CalendarHighlightWindow.WINTER -> {
            detectWinterMarathonRecord(dated, mapping, currentInstanceYear)?.let { candidates += it }
            detectWinterLongNightEpics(ctx, dated, mapping, currentInstanceYear)?.let { candidates += it }
        }
        else -> Unit
    }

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
        val sec = sanitizedWatchedDurationSec(play.watchedDurationSec, play.durationMs)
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
        eyebrow = themeEyebrow(theme),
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
        eyebrow = themeEyebrow(theme),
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
    val mergedPriorSummary =
        ctx.priorSummary?.let { older ->
            val inWindowPrior = buildPriorHistorySummaryFromRows(priorBefore90d, zone, ctx.enrichedMetadata)
            mergePriorHistorySummaries(older, inWindowPrior)
        }

    val ctx90d =
        WrappedPatternContext(
            year = ctx.today.year,
            timeZone = ctx.timeZone,
            hemisphere = ctx.hemisphere,
            plays = plays90d,
            priorPlays = if (mergedPriorSummary != null) emptyList() else priorBefore90d,
            priorSummary = mergedPriorSummary,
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
    AllTimeMilestoneDetector.detectRecent(ctx.orderedPlays, last30dStartMs, ctx.priorSummary)?.let { candidates += it }
    detectWatchPaceVsUsual(ctx.orderedPlays, ctx.today, zone)?.let { candidates += it }
    detectMovieVsShowMoodPhase(plays30d, plays12m)?.let { candidates += it }
    detectRecentGenreShift(
        orderedPlays = ctx.orderedPlays,
        today = ctx.today,
        zone = zone,
        enrichedMetadata = ctx.enrichedMetadata,
        watchedThresholdPercent = ctx.watchedThresholdPercent,
    )?.let { candidates += it }
    detectRecentWatchStreak(plays30d.filterNot { isMusicMediaType(it.mediaType) }, ctx.today, zone)?.let { candidates += it }
    candidates += DirectorObsessionDetector.detect(ctx12m)
    candidates += FrequentFaceDetector.detect(ctx12m)
    candidates += StudioAffinityDetector.detect(ctx12m)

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
    candidates += BusiestSingleDayDetector.detect(ctx90d)
    candidates += SeasonFinisherDetector.detectWithMinSeasons(ctx90d, EVERGREEN_SEASON_FINISHER_MIN)
    candidates += DustCollectorDetector.detect(ctx90d)
    candidates += InstantWatchDetector.detect(ctx90d)
    candidates += NightOwlDetector.detect(ctx90d)
    candidates += ClockworkSlotDetector.detect(ctx90d)
    candidates += LongTimeNoSeeDetector.detect(ctx90d)
    candidates += MultiYearSlowBurnDetector.detect(ctx90d)
    candidates += MovieMarathonDetector.detect(ctx90d)
    candidates += Cinema4KRatioDetector.detect(ctx90d)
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
        eyebrow = "Watch Streak",
        surpriseScore = score,
        headline = headline,
        subtitle = subtitle,
        metricLabel = "$longest days straight",
    )
}

private fun oppositeQuarter(quarter: SeasonQuarter): SeasonQuarter =
    when (quarter) {
        SeasonQuarter.DJF -> SeasonQuarter.JJA
        SeasonQuarter.MAM -> SeasonQuarter.SON
        SeasonQuarter.JJA -> SeasonQuarter.DJF
        SeasonQuarter.SON -> SeasonQuarter.MAM
    }

private fun isBulkImportedPlay(
    play: PersonalPatternPlayRow,
    addedAtMs: Long,
    bulkImportedDays: Set<MovieImportDayBucket>,
): Boolean {
    val sectionKey = play.cachedSectionKey?.takeIf { it.isNotBlank() } ?: return false
    return MovieImportDayBucket(play.serverId, sectionKey, rollupUtcDay(addedAtMs)) in bulkImportedDays
}

private fun detectSpringCleaning(
    ctx: TimelyHighlightsContext,
    dated: List<DatedPlay>,
    mapping: SeasonMapping,
    currentInstanceYear: Int,
): WrappedPatternCandidate? {
    val recentCutoff = ctx.today.minusDays(ROLLING_RECENT_DAYS - 1L)
    var bestPlay: PersonalPatternPlayRow? = null
    var bestWaitMs = 0L
    for ((play, d) in dated) {
        if (!play.isWatched || !play.mediaType.equals("movie", ignoreCase = true)) continue
        val addedAtMs = play.addedAtMs ?: continue
        val waitMs = play.startedAtMs - addedAtMs
        if (waitMs < SPRING_CLEANING_MIN_WAIT_MS) continue
        if (isBulkImportedPlay(play, addedAtMs, ctx.bulkImportedDays)) continue
        val (q, instanceYear) = quarterOfDate(d)
        val inPriorSpring = q == mapping.incoming && instanceYear < currentInstanceYear
        val inRecentWindow = !d.isBefore(recentCutoff)
        if (!inPriorSpring && !inRecentWindow) continue
        if (waitMs > bestWaitMs) {
            bestWaitMs = waitMs
            bestPlay = play
        }
    }
    val winner = bestPlay ?: return null
    val waitMonths = ((bestWaitMs / MILLIS_PER_UTC_DAY) / DAYS_PER_MONTH_APPROX).roundToInt()
    val waitYears = waitMonths / MONTHS_PER_YEAR
    val label = if (waitYears >= 2) "$waitYears years on the shelf" else "$waitMonths months on the shelf"
    val movieKey = normalizeMovieKey(winner.title, winner.year)
    val score =
        (SCORE_SEASONAL_PERSONALITY_BASE + (waitYears - 1).coerceAtLeast(0) * SCORE_SEASONAL_PERSONALITY_BONUS)
            .coerceAtMost(SCORE_SEASONAL_PERSONALITY_MAX)
    return WrappedPatternCandidate(
        id = "timely_spring_cleaning:$movieKey",
        kind = "timely_spring_cleaning",
        family = PatternFamily.SEASONAL,
        theme = SeasonTheme.SPRING,
        eyebrow = themeEyebrow(SeasonTheme.SPRING),
        surpriseScore = score,
        headline = "Spring Cleaning: ${winner.title}",
        subtitle = "Finally cleared ${winner.title} after $label",
        metricLabel = label,
        mediaRef = winner.toMediaRef(),
        dedupeKey = "movie:$movieKey",
    )
}

private fun detectFreshSeriesStart(
    dated: List<DatedPlay>,
    mapping: SeasonMapping,
    currentInstanceYear: Int,
): WrappedPatternCandidate? {
    val firstPlayByShow = LinkedHashMap<String, DatedPlay>()
    for (entry in dated) {
        if (!entry.play.mediaType.equals("episode", ignoreCase = true)) continue
        val key = canonicalTitleKey(entry.play) ?: continue
        firstPlayByShow.putIfAbsent(key, entry)
    }
    val springStarted =
        firstPlayByShow.values.filter { (_, d) ->
            val (q, instanceYear) = quarterOfDate(d)
            q == mapping.incoming && instanceYear < currentInstanceYear
        }
    if (springStarted.size < FRESH_SERIES_MIN_COUNT) return null
    val count = springStarted.size
    val sample = springStarted.map { displayTitleOf(it.play) }.distinct().take(MAX_SAMPLE_TITLES)
    val rep = springStarted.last().play
    val score =
        (SCORE_SEASONAL_PERSONALITY_BASE + (count - FRESH_SERIES_MIN_COUNT) * SCORE_SEASONAL_PERSONALITY_BONUS)
            .coerceAtMost(SCORE_SEASONAL_PERSONALITY_MAX)
    return WrappedPatternCandidate(
        id = "timely_spring_fresh_series:$count",
        kind = "timely_spring_fresh_series",
        family = PatternFamily.SEASONAL,
        theme = SeasonTheme.SPRING,
        eyebrow = themeEyebrow(SeasonTheme.SPRING),
        surpriseScore = score,
        headline = "Fresh Series Starts",
        subtitle = "Started $count brand-new series across past Springs including ${sample.joinToString(", ")}",
        metricLabel = "$count new series",
        mediaRef = rep.toMediaRef(),
        dedupeKey = "timely_spring_fresh_series:$count",
    )
}

private fun detectSummerNightShift(
    ctx: TimelyHighlightsContext,
    dated: List<DatedPlay>,
    mapping: SeasonMapping,
    currentInstanceYear: Int,
): WrappedPatternCandidate? {
    val zone = ctx.timeZone ?: return null
    val winterQuarter = oppositeQuarter(mapping.incoming)
    var summerMinSum = 0.0
    var summerCount = 0
    var winterMinSum = 0.0
    var winterCount = 0

    for ((play, d) in dated) {
        val (q, instanceYear) = quarterOfDate(d)
        if (instanceYear >= currentInstanceYear) continue
        if (q != mapping.incoming && q != winterQuarter) continue
        val localTime = Instant.ofEpochMilli(play.startedAtMs).atZone(zone).toLocalTime()
        val shiftedHour = if (localTime.hour < NIGHT_ANCHOR_HOUR) localTime.hour + HOURS_PER_DAY else localTime.hour
        val minutes = shiftedHour * MINUTES_PER_HOUR + localTime.minute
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
        if (roundedMin >= MINUTES_PER_HOUR.toInt()) {
            val h = roundedMin / MINUTES_PER_HOUR.toInt()
            val m = roundedMin % MINUTES_PER_HOUR.toInt()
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

private fun detectSummerBlockbusters(ctx: TimelyHighlightsContext): WrappedPatternCandidate? =
    detectSingleGenreTrackRecord(
        ctx = ctx,
        targetGenres = SUMMER_BLOCKBUSTER_GENRES,
        theme = SeasonTheme.SUMMER,
        id = "timely_summer_blockbusters",
        headline = "Summer Blockbusters",
        descriptor = "Action, Adventure & Sci-Fi",
    )

private fun detectSummerOnTheRoad(
    ctx: TimelyHighlightsContext,
    dated: List<DatedPlay>,
    mapping: SeasonMapping,
    currentInstanceYear: Int,
): WrappedPatternCandidate? {
    if (!hasBalancedLanWanTelemetry(ctx.watchedOrderedPlays)) return null
    var wanSec = 0L
    var wanPlays = 0
    for ((play, d) in dated) {
        val (q, instanceYear) = quarterOfDate(d)
        if (q != mapping.incoming || instanceYear >= currentInstanceYear) continue
        if (play.location.equals("wan", ignoreCase = true)) {
            wanSec += sanitizedWatchedDurationSec(play.watchedDurationSec, play.durationMs)
            wanPlays++
        }
    }
    val wanHours = wanSec / SECONDS_PER_HOUR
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

private fun detectSeriesSeasonReturns(
    dated: List<DatedPlay>,
    mapping: SeasonMapping,
    currentInstanceYear: Int,
): WrappedPatternCandidate? {
    var autumnEpSec = 0L
    var autumnTotalSec = 0L
    var summerEpSec = 0L
    var summerTotalSec = 0L
    for ((play, d) in dated) {
        val sec = sanitizedWatchedDurationSec(play.watchedDurationSec, play.durationMs)
        if (sec <= 0L) continue
        val isMovie = play.mediaType.equals("movie", ignoreCase = true)
        val isEp = play.mediaType.equals("episode", ignoreCase = true)
        if (!isMovie && !isEp) continue
        val (q, instanceYear) = quarterOfDate(d)
        if (instanceYear >= currentInstanceYear) continue
        if (q == mapping.incoming) {
            autumnTotalSec += sec
            if (isEp) autumnEpSec += sec
        } else if (q == mapping.preceding) {
            summerTotalSec += sec
            if (isEp) summerEpSec += sec
        }
    }
    if (autumnTotalSec / SECONDS_PER_HOUR < AUTUMN_SERIES_MIN_HOURS ||
        summerTotalSec / SECONDS_PER_HOUR < AUTUMN_SERIES_MIN_HOURS
    ) {
        return null
    }
    val autumnShare = autumnEpSec.toDouble() / autumnTotalSec.toDouble()
    val summerShare = summerEpSec.toDouble() / summerTotalSec.toDouble()
    val swing = autumnShare - summerShare
    if (swing < AUTUMN_SERIES_MIN_SWING) return null

    val swingPts = (swing * PERCENT_SCALE).roundToInt()
    val autumnPct = (autumnShare * PERCENT_SCALE).roundToInt()
    val score =
        (SCORE_SEASONAL_PERSONALITY_BASE + (swing - AUTUMN_SERIES_MIN_SWING) * 20.0)
            .coerceAtMost(SCORE_SEASONAL_PERSONALITY_MAX)
    return WrappedPatternCandidate(
        id = "timely_autumn_series_returns",
        kind = "timely_autumn_series_returns",
        family = PatternFamily.SEASONAL,
        theme = SeasonTheme.AUTUMN,
        eyebrow = themeEyebrow(SeasonTheme.AUTUMN),
        surpriseScore = score,
        headline = "Series Season Returns",
        subtitle = "TV episodes jump to $autumnPct% of your Autumn watch time (+${swingPts}pp vs Summer)",
        metricLabel = "+${swingPts}pp TV share",
    )
}

private fun detectAutumnMood(
    ctx: TimelyHighlightsContext,
    dated: List<DatedPlay>,
    mapping: SeasonMapping,
    currentInstanceYear: Int,
): WrappedPatternCandidate? {
    detectSingleGenreTrackRecord(
        ctx = ctx,
        targetGenres = AUTUMN_MOOD_GENRES,
        theme = SeasonTheme.AUTUMN,
        id = "timely_autumn_mood",
        headline = "Autumn Mood: Drama & Mystery",
        descriptor = "Drama, Mystery & Crime",
    )?.let { return it }

    val episodeOnly = dated.filter { it.play.mediaType.equals("episode", ignoreCase = true) }
    return detectRecurringWindowRitual(
        datedPlays = episodeOnly,
        idPrefix = "timely_autumn_comfort_series",
        kind = "timely_autumn_comfort_series",
        theme = SeasonTheme.AUTUMN,
        headlinePrefix = "Autumn Comfort Series",
        periodLabel = "Autumn",
        yearBucketOf = { d ->
            val (q, instanceYear) = quarterOfDate(d)
            if (q == mapping.incoming) instanceYear else null
        },
        currentYearBucket = currentInstanceYear,
    )
}

private fun detectWinterMarathonRecord(
    dated: List<DatedPlay>,
    mapping: SeasonMapping,
    currentInstanceYear: Int,
): WrappedPatternCandidate? {
    val pastWinterMovies =
        dated
            .filter { (play, d) ->
                val (q, instanceYear) = quarterOfDate(d)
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

private fun detectWinterLongNightEpics(
    ctx: TimelyHighlightsContext,
    dated: List<DatedPlay>,
    mapping: SeasonMapping,
    currentInstanceYear: Int,
): WrappedPatternCandidate? {
    val pastWinterMovies = LinkedHashMap<String, PersonalPatternPlayRow>()
    for ((play, d) in dated) {
        if (!play.isWatched || !play.mediaType.equals("movie", ignoreCase = true)) continue
        val (q, instanceYear) = quarterOfDate(d)
        if (q != mapping.incoming || instanceYear >= currentInstanceYear) continue
        pastWinterMovies[normalizeMovieKey(play.title, play.year)] = play
    }
    val longMovies = pastWinterMovies.values.filter { it.durationMs >= WINTER_EPIC_MIN_DURATION_MS }
    if (longMovies.size >= WINTER_EPIC_MIN_COUNT) {
        val longest = longMovies.maxBy { it.durationMs }
        val sample = longMovies.sortedByDescending { it.durationMs }.map { it.title }.distinct().take(MAX_SAMPLE_TITLES)
        val score =
            (SCORE_SEASONAL_PERSONALITY_BASE + (longMovies.size - WINTER_EPIC_MIN_COUNT) * SCORE_SEASONAL_PERSONALITY_BONUS)
                .coerceAtMost(SCORE_SEASONAL_PERSONALITY_MAX)
        return WrappedPatternCandidate(
            id = "timely_winter_long_night_epics:${longMovies.size}",
            kind = "timely_winter_long_night_epics",
            family = PatternFamily.SEASONAL,
            theme = SeasonTheme.WINTER,
            eyebrow = themeEyebrow(SeasonTheme.WINTER),
            surpriseScore = score,
            headline = "Long-Night Epics",
            subtitle = "Watched ${longMovies.size} epic films (2h 15m+) in past Winters including ${sample.joinToString(", ")}",
            metricLabel = "${longMovies.size} epic films",
            mediaRef = longest.toMediaRef(),
            dedupeKey = "movie:${normalizeMovieKey(longest.title, longest.year)}",
        )
    }

    if (ctx.enrichedMetadata.isNotEmpty()) {
        val fantasySciFi =
            pastWinterMovies.values.filter { play ->
                val meta = resolvePlayEnrichedMetadata(play, ctx.enrichedMetadata) ?: return@filter false
                meta.genres.any { it.trim().lowercase() in WINTER_EPIC_GENRES }
            }
        if (fantasySciFi.size >= WINTER_EPIC_MIN_COUNT) {
            val sample = fantasySciFi.map { it.title }.distinct().take(MAX_SAMPLE_TITLES)
            val rep = fantasySciFi.last()
            return WrappedPatternCandidate(
                id = "timely_winter_long_night_epics:genre:${fantasySciFi.size}",
                kind = "timely_winter_long_night_epics",
                family = PatternFamily.SEASONAL,
                theme = SeasonTheme.WINTER,
                eyebrow = themeEyebrow(SeasonTheme.WINTER),
                surpriseScore = SCORE_SEASONAL_PERSONALITY_BASE,
                headline = "Winter Fantasy & Sci-Fi",
                subtitle =
                    "Escaped into ${fantasySciFi.size} Fantasy & Sci-Fi films in past Winters " +
                        "including ${sample.joinToString(", ")}",
                metricLabel = "${fantasySciFi.size} films",
                mediaRef = rep.toMediaRef(),
                dedupeKey = "movie:${normalizeMovieKey(rep.title, rep.year)}",
            )
        }
    }
    return null
}

private fun detectFestiveFavorites(
    ctx: TimelyHighlightsContext,
    dated: List<DatedPlay>,
): WrappedPatternCandidate? {
    if (ctx.enrichedMetadata.isEmpty()) return null
    val decPlays = dated.filter { it.localDate.month == Month.DECEMBER && !it.localDate.isAfter(ctx.today) }.map { it.play }
    detectCozyGenreCandidate(
        plays = decPlays,
        enrichedMetadata = ctx.enrichedMetadata,
        subtitlePrefix = "Across Decembers you've finished",
    )?.let { return it }

    return detectCozyGenreCandidate(
        plays = ctx.watchedOrderedPlays,
        enrichedMetadata = ctx.enrichedMetadata,
        subtitlePrefix = "You've finished",
    )
}

private fun detectCozyGenreCandidate(
    plays: List<PersonalPatternPlayRow>,
    enrichedMetadata: Map<MediaItemKey, EnrichedMediaMetadata>,
    subtitlePrefix: String,
): WrappedPatternCandidate? {
    val countByTitle = HashMap<String, Int>()
    val latestByTitle = LinkedHashMap<String, PersonalPatternPlayRow>()
    for (play in plays) {
        if (!play.isWatched) continue
        val meta = resolvePlayEnrichedMetadata(play, enrichedMetadata) ?: continue
        if (meta.genres.none { it.trim().lowercase() in FESTIVE_COZY_GENRES }) continue
        val key = canonicalTitleKey(play) ?: continue
        countByTitle[key] = (countByTitle[key] ?: 0) + 1
        latestByTitle[key] = play
    }
    if (latestByTitle.size < MIN_GENRE_TITLES) return null

    val ranked =
        latestByTitle.entries.sortedWith(
            compareByDescending<Map.Entry<String, PersonalPatternPlayRow>> { countByTitle[it.key] ?: 0 }
                .thenByDescending { it.value.stoppedAtMs }
                .thenBy { displayTitleOf(it.value).lowercase() },
        )
    val count = ranked.size
    val sample = ranked.map { displayTitleOf(it.value) }.distinct().take(MAX_SAMPLE_TITLES)
    val rep = ranked.first().value
    val score = (SCORE_GENRE_BASE + (count - MIN_GENRE_TITLES) * SCORE_GENRE_TITLE_BONUS).coerceAtMost(SCORE_GENRE_MAX)
    return WrappedPatternCandidate(
        id = "timely_festive_cozy_genre",
        kind = "timely_festive_cozy_genre",
        family = PatternFamily.SEASONAL,
        theme = SeasonTheme.FESTIVE,
        eyebrow = themeEyebrow(SeasonTheme.FESTIVE),
        surpriseScore = score,
        headline = "Festive Cozy Favorites",
        subtitle = "$subtitlePrefix $count Family, Animation & Comedy titles including ${sample.joinToString(", ")}",
        metricLabel = "$count titles",
        mediaRef = rep.toMediaRef(),
        dedupeKey = "genre:timely_festive_cozy_genre",
    )
}

private fun detectHolidayCozyWeekRecord(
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
                if (totalSec / SECONDS_PER_HOUR < FESTIVE_COZY_WEEK_MIN_HOURS) return@mapNotNull null
                Triple(seasonYear, totalSec, entries.map { it.play })
            }.maxWithOrNull(
                compareBy<Triple<Int, Long, List<PersonalPatternPlayRow>>> { it.second }
                    .thenBy { it.third.size }
                    .thenBy { it.first },
            ) ?: return null

    val (seasonYear, totalSec, plays) = best
    val totalHours = totalSec / SECONDS_PER_HOUR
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

private fun detectFestiveHolidayTravel(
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
    val wanHours = wanSec / SECONDS_PER_HOUR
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

private fun detectDecemberBingeDay(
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
                if (totalSec / SECONDS_PER_HOUR < DEC_BINGE_MIN_HOURS) return@mapNotNull null
                Triple(date, totalSec, plays)
            }.maxWithOrNull(
                compareBy<Triple<LocalDate, Long, List<PersonalPatternPlayRow>>> { it.second }
                    .thenBy { it.third.size }
                    .thenBy { it.first },
            ) ?: return null

    val (date, totalSec, plays) = best
    val hours = "%.1fh".format(Locale.US, totalSec / SECONDS_PER_HOUR)
    val dateLabel = "${date.format(SHORT_DATE_FORMATTER)}, ${date.year}"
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

private fun detectHalloweenMidnightFinish(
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
            bestTimeLabel = localTime.format(LOCAL_TIME_FORMATTER)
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

private fun detectHalloweenWeekMoviePeak(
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
    val sample = best.value.values.map { it.title }.take(MAX_SAMPLE_TITLES)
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

private fun detectYearEndMarathon(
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

private fun detectClosingYearGenre(
    ctx: TimelyHighlightsContext,
    dated: List<DatedPlay>,
    currentYear: Int,
): WrappedPatternCandidate? {
    if (ctx.enrichedMetadata.isEmpty()) return null
    val titlesByGenre = LinkedHashMap<String, Pair<String, MutableMap<String, PersonalPatternPlayRow>>>()
    for ((play, d) in dated) {
        if (!play.isWatched || d.year >= currentYear) continue
        if (d.month != Month.DECEMBER || d.dayOfMonth < CLOSING_YEAR_DEC_START) continue
        val meta = resolvePlayEnrichedMetadata(play, ctx.enrichedMetadata) ?: continue
        val titleKey = canonicalTitleKey(play) ?: continue
        val seen = HashSet<String>()
        for (raw in meta.genres) {
            val display = raw.trim()
            if (display.isEmpty()) continue
            val gKey = display.lowercase()
            if (!seen.add(gKey)) continue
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
    val (genreName, map) = top.value
    val count = map.size
    val sample = map.values.map { displayTitleOf(it) }.distinct().take(MAX_SAMPLE_TITLES)
    val rep = map.values.last()
    val score = (SCORE_GENRE_BASE + (count - MIN_GENRE_TITLES) * SCORE_GENRE_TITLE_BONUS).coerceAtMost(SCORE_GENRE_MAX)
    return WrappedPatternCandidate(
        id = "timely_new_year_closing_genre:${top.key}",
        kind = "timely_new_year_closing_genre",
        family = PatternFamily.SEASONAL,
        theme = SeasonTheme.NEW_YEAR,
        eyebrow = themeEyebrow(SeasonTheme.NEW_YEAR),
        surpriseScore = score,
        headline = "How You Close the Year: $genreName",
        subtitle = "Late-December favorites lean $genreName ($count titles including ${sample.joinToString(", ")})",
        metricLabel = "$genreName • $count titles",
        mediaRef = rep.toMediaRef(),
        dedupeKey = "genre:${top.key}",
    )
}

private fun detectSingleGenreTrackRecord(
    ctx: TimelyHighlightsContext,
    targetGenres: Set<String>,
    theme: SeasonTheme,
    id: String,
    headline: String,
    descriptor: String,
): WrappedPatternCandidate? {
    if (ctx.enrichedMetadata.isEmpty()) return null
    val matchedByTitle = LinkedHashMap<String, PersonalPatternPlayRow>()
    for (play in ctx.orderedPlays) {
        if (!play.isWatched) continue
        val meta = resolvePlayEnrichedMetadata(play, ctx.enrichedMetadata) ?: continue
        if (meta.genres.none { it.trim().lowercase() in targetGenres }) continue
        val key = canonicalTitleKey(play) ?: continue
        matchedByTitle[key] = play
    }
    if (matchedByTitle.size < MIN_GENRE_TITLES) return null
    val count = matchedByTitle.size
    val sample = matchedByTitle.values.map { displayTitleOf(it) }.distinct().take(MAX_SAMPLE_TITLES)
    val rep = matchedByTitle.values.last()
    val score = (SCORE_GENRE_BASE + (count - MIN_GENRE_TITLES) * SCORE_GENRE_TITLE_BONUS).coerceAtMost(SCORE_GENRE_MAX)
    return WrappedPatternCandidate(
        id = id,
        kind = id,
        family = PatternFamily.SEASONAL,
        theme = theme,
        eyebrow = themeEyebrow(theme),
        surpriseScore = score,
        headline = headline,
        subtitle = "You've finished $count $descriptor titles including ${sample.joinToString(", ")}",
        metricLabel = "$count titles",
        mediaRef = rep.toMediaRef(),
        dedupeKey = "genre:$id",
    )
}

private fun detectBest24hMarathon(
    watchedMovies: List<PersonalPatternPlayRow>,
    idPrefix: String,
    kind: String,
    theme: SeasonTheme,
    headlinePrefix: String,
    contextLabel: String,
): WrappedPatternCandidate? {
    if (watchedMovies.size < MARATHON_MIN_MOVIES) return null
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
        if (distinct.size < MARATHON_MIN_MOVIES) continue
        val watchSec = distinct.values.sumOf { sanitizedWatchedDurationSec(it.watchedDurationSec, it.durationMs) }
        if (distinct.size > bestCount || (distinct.size == bestCount && watchSec > bestWatchSec)) {
            bestCount = distinct.size
            bestWatchSec = watchSec
            bestTitles = distinct.values.map { it.title }
            bestFirst = distinct.values.first()
        }
    }
    if (bestCount < MARATHON_MIN_MOVIES) return null
    val hours = (bestWatchSec.toDouble() / SECONDS_PER_HOUR).roundToInt().coerceAtLeast(1)
    val score =
        (SCORE_MARATHON_BASE + (bestCount - MARATHON_MIN_MOVIES) * SCORE_MARATHON_EXTRA_BONUS)
            .coerceAtMost(SCORE_MARATHON_MAX)
    return WrappedPatternCandidate(
        id = "$idPrefix:$bestCount",
        kind = kind,
        family = PatternFamily.SEASONAL,
        theme = theme,
        eyebrow = themeEyebrow(theme),
        surpriseScore = score,
        headline = "$headlinePrefix: $bestCount Movies",
        subtitle = "Watched ${bestTitles.take(MAX_SAMPLE_TITLES).joinToString(", ")} $contextLabel",
        metricLabel = "$bestCount movies • ${hours}h",
        mediaRef = bestFirst?.toMediaRef(),
        dedupeKey = "$idPrefix:$bestCount",
    )
}

private fun mergePriorHistorySummaries(
    older: PriorHistoryPatternSummary,
    newer: PriorHistoryPatternSummary,
): PriorHistoryPatternSummary {
    if (!older.hasAnyPriorPlays) return newer
    if (!newer.hasAnyPriorPlays) return older
    val mergedYears = HashMap(older.watchedDurationSecByYear)
    for ((year, sec) in newer.watchedDurationSecByYear) {
        mergedYears[year] = (mergedYears[year] ?: 0L) + sec
    }
    val mergedTitles = HashMap(older.titlesByKey)
    for ((key, newerTitle) in newer.titlesByKey) {
        val existing = mergedTitles[key]
        mergedTitles[key] = if (existing == null) newerTitle else mergePriorTitleSummary(existing, newerTitle)
    }
    val mergedGenres = LinkedHashMap(older.priorGenresByTitle)
    for ((key, genres) in newer.priorGenresByTitle) {
        mergedGenres.putIfAbsent(key, genres)
    }
    return PriorHistoryPatternSummary(
        hasAnyPriorPlays = true,
        completedMovieCount = older.completedMovieCount + newer.completedMovieCount,
        completedEpisodeCount = older.completedEpisodeCount + newer.completedEpisodeCount,
        totalWatchedDurationSec = older.totalWatchedDurationSec + newer.totalWatchedDurationSec,
        watchedDurationSecByYear = mergedYears,
        titlesByKey = mergedTitles,
        priorGenresByTitle = mergedGenres,
    )
}

private fun mergePriorTitleSummary(
    older: PriorTitlePatternSummary,
    newer: PriorTitlePatternSummary,
): PriorTitlePatternSummary {
    val olderMs = older.latestCompletedAtMs
    val newerMs = newer.latestCompletedAtMs
    val latestMs =
        when {
            olderMs == null -> newerMs
            newerMs == null -> olderMs
            else -> maxOf(olderMs, newerMs)
        }
    val (maxSeason, maxEpisode) = maxEpisodePosition(older.maxSeason, older.maxEpisode, newer.maxSeason, newer.maxEpisode)
    return PriorTitlePatternSummary(
        mediaType = older.mediaType,
        mediaKey = older.mediaKey,
        latestCompletedAtMs = latestMs,
        completedDates = older.completedDates + newer.completedDates,
        episodeProgressYears = older.episodeProgressYears + newer.episodeProgressYears,
        maxSeason = maxSeason,
        maxEpisode = maxEpisode,
    )
}

private fun maxEpisodePosition(
    s1: Int?,
    e1: Int?,
    s2: Int?,
    e2: Int?,
): Pair<Int?, Int?> {
    if (s1 == null || e1 == null) return s2 to e2
    if (s2 == null || e2 == null) return s1 to e1
    return if (s2 > s1 || (s2 == s1 && e2 > e1)) s2 to e2 else s1 to e1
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
