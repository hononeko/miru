package app.hononeko.miru.analytics.patterns

import app.hononeko.miru.analytics.rollup.DEFAULT_WATCHED_THRESHOLD_PERCENT
import app.hononeko.miru.domain.normalizeMovieKey
import app.hononeko.miru.domain.normalizeShowTitle
import app.hononeko.miru.persistence.model.MovieImportDayBucket
import app.hononeko.miru.persistence.model.PersonalPatternPlayRow
import app.hononeko.miru.persistence.model.PriorHistoryPatternSummary
import java.security.MessageDigest
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZoneOffset
import kotlin.math.exp
import kotlin.random.Random

/** Increment whenever Timely Personal Highlights detector logic or payload semantics change. */
const val CURRENT_HIGHLIGHTS_DETECTOR_VERSION = 10

private const val MAX_HIGHLIGHT_CARDS = 3
internal const val EVERGREEN_MAX_PER_FAMILY = 1
private const val SELECTION_WEIGHT_TEMPERATURE = 20.0
private const val MIN_SELECTION_WEIGHT = 1e-6

internal const val SCORE_SEASONAL_PERSONALITY_BASE = 79.0
internal const val SCORE_SEASONAL_PERSONALITY_BONUS = 2.0
internal const val SCORE_SEASONAL_PERSONALITY_MAX = 88.0
internal const val SCORE_MARATHON_BASE = 80.0
internal const val SCORE_MARATHON_EXTRA_BONUS = 3.0
internal const val SCORE_MARATHON_MAX = 89.0
internal const val HIGHLIGHTS_MARATHON_MIN_MOVIES = 2
internal const val HIGHLIGHTS_MAX_SAMPLE_TITLES = 3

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

internal data class DatedPlay(
    val play: PersonalPatternPlayRow,
    val localDate: LocalDate,
)

internal fun TimelyHighlightsContext.datedPlays(): List<DatedPlay> {
    val zone = effectiveZone
    return watchedOrderedPlays.map { play ->
        DatedPlay(play = play, localDate = Instant.ofEpochMilli(play.stoppedAtMs).atZone(zone).toLocalDate())
    }
}

internal fun displayTitleOf(play: PersonalPatternPlayRow): String =
    if (play.mediaType.equals("episode", ignoreCase = true)) {
        normalizeShowTitle(play.grandparentTitle, play.title)
    } else {
        play.title
    }

internal fun canonicalTitleKey(play: PersonalPatternPlayRow): String? =
    when {
        play.mediaType.equals("movie", ignoreCase = true) -> "movie:${normalizeMovieKey(play.title, play.year)}"
        play.mediaType.equals("episode", ignoreCase = true) ->
            "show:${normalizeShowTitle(play.grandparentTitle, play.title).lowercase()}"
        else -> null
    }

internal fun resolvePlayEnrichedMetadata(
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

