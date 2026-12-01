package app.hononeko.miru.analytics.patterns

import app.hononeko.miru.analytics.rollup.MILLIS_PER_UTC_DAY
import app.hononeko.miru.analytics.rollup.normalizeMovieKey
import app.hononeko.miru.analytics.rollup.normalizeShowTitle
import java.time.Instant
import java.util.Locale
import kotlin.math.roundToInt

private const val LONG_TIME_NO_SEE_MIN_DAYS = 730L
private const val LONG_TIME_NO_SEE_MIN_MS = LONG_TIME_NO_SEE_MIN_DAYS * MILLIS_PER_UTC_DAY
private const val DAYS_PER_MONTH_APPROX = 30.4375
private const val MONTHS_PER_YEAR = 12
private const val LONG_TIME_NO_SEE_BASE_SCORE = 84.0
private const val LONG_TIME_NO_SEE_YEAR_BONUS = 2.0
private const val LONG_TIME_NO_SEE_MAX_SCORE = 92.0

private const val SLOW_BURN_MIN_YEARS = 2
private const val SLOW_BURN_BASE_SCORE = 82.0
private const val SLOW_BURN_YEAR_BONUS = 2.5
private const val SLOW_BURN_MAX_SCORE = 90.0

private const val DISCOVERY_MIN_MOVIES = 15
private const val DISCOVERY_FIRST_TIME_THRESHOLD = 0.85
private const val DISCOVERY_REWATCH_THRESHOLD = 0.35
private const val DISCOVERY_BASE_SCORE = 56.0
private const val DISCOVERY_SCORE_SCALE = 35.0
private const val DISCOVERY_MAX_SCORE = 66.0
private const val PERCENT_SCALE = 100.0

private data class LongTimeNoSeeMatch(
    val aggregate: CompletedTitleAggregate,
    val gapMs: Long,
    val priorYear: Int,
)

/**
 * Tier 1 detector: Completed title in `ctx.year` whose most recent prior completed watch was >= 24 months earlier.
 */
object LongTimeNoSeeDetector : WrappedPatternDetector {
    override fun detect(ctx: WrappedPatternContext): List<WrappedPatternCandidate> {
        if (ctx.priorPlays.isEmpty()) return emptyList()
        val zone = ctx.effectiveZone
        val latestPriorByKey = HashMap<String, Long>()
        for (play in ctx.priorPlays) {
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
            val existing = latestPriorByKey[key]
            if (existing == null || play.stoppedAtMs > existing) {
                latestPriorByKey[key] = play.stoppedAtMs
            }
        }
        if (latestPriorByKey.isEmpty()) return emptyList()

        val allCompleted = ctx.completedMovies + ctx.completedShows
        val best =
            allCompleted
                .mapNotNull { aggregate ->
                    val priorMs = latestPriorByKey["${aggregate.mediaType}:${aggregate.mediaKey}"] ?: return@mapNotNull null
                    val currentMs = aggregate.plays.firstOrNull { it.isWatched }?.stoppedAtMs ?: aggregate.plays.first().stoppedAtMs
                    val gapMs = currentMs - priorMs
                    if (gapMs < LONG_TIME_NO_SEE_MIN_MS) return@mapNotNull null
                    val priorYear = Instant.ofEpochMilli(priorMs).atZone(zone).year
                    LongTimeNoSeeMatch(aggregate = aggregate, gapMs = gapMs, priorYear = priorYear)
                }.maxWithOrNull(
                    compareBy<LongTimeNoSeeMatch> { it.gapMs }
                        .thenByDescending { it.aggregate.title.lowercase() },
                ) ?: return emptyList()

        val gapDays = best.gapMs / MILLIS_PER_UTC_DAY
        val gapMonths = (gapDays / DAYS_PER_MONTH_APPROX).roundToInt()
        val gapYears = gapMonths / MONTHS_PER_YEAR
        val gapLabel =
            if (gapYears >= 2) {
                "$gapYears-year gap"
            } else {
                "$gapMonths-month gap"
            }
        val score =
            (LONG_TIME_NO_SEE_BASE_SCORE + (gapYears - 2).coerceAtLeast(0) * LONG_TIME_NO_SEE_YEAR_BONUS)
                .coerceAtMost(LONG_TIME_NO_SEE_MAX_SCORE)
        return listOf(
            WrappedPatternCandidate(
                id = "long_time_no_see:${best.aggregate.mediaKey}",
                kind = "long_time_no_see",
                family = PatternFamily.MULTI_YEAR,
                eyebrow = "Return Watch",
                surpriseScore = score,
                headline = "Long Time No See: ${best.aggregate.title}",
                subtitle = "Returned to ${best.aggregate.title} after last finishing it in ${best.priorYear}",
                metricLabel = gapLabel,
                mediaRef = best.aggregate.toMediaRef(),
                dedupeKey = "${best.aggregate.mediaType}:${best.aggregate.mediaKey}",
            ),
        )
    }
}

private data class EpisodePosition(
    val season: Int,
    val episode: Int,
) : Comparable<EpisodePosition> {
    override fun compareTo(other: EpisodePosition): Int =
        compareValuesBy(this, other, { it.season }, { it.episode })
}

private data class PriorShowProgress(
    val years: MutableSet<Int> = HashSet(),
    var maxPosition: EpisodePosition? = null,
)

private data class SlowBurnMatch(
    val aggregate: CompletedTitleAggregate,
    val totalYears: Int,
    val firstYear: Int,
    val newMax: EpisodePosition,
)

/**
 * Tier 1 detector: Show watched across >= 2 calendar years reaching a new highest `(parent_index, media_index)`.
 */
object MultiYearSlowBurnDetector : WrappedPatternDetector {
    override fun detect(ctx: WrappedPatternContext): List<WrappedPatternCandidate> {
        if (ctx.priorPlays.isEmpty() || ctx.completedShows.isEmpty()) return emptyList()
        val zone = ctx.effectiveZone
        val priorByShow = HashMap<String, PriorShowProgress>()
        for (play in ctx.priorPlays) {
            if (!play.mediaType.equals("episode", ignoreCase = true)) continue
            val season = play.parentIndex ?: continue
            val episode = play.mediaIndex ?: continue
            if (season < 0 || episode < 0) continue
            val showKey = normalizeShowTitle(play.grandparentTitle, play.title).lowercase()
            val progress = priorByShow.getOrPut(showKey) { PriorShowProgress() }
            progress.years += Instant.ofEpochMilli(play.stoppedAtMs).atZone(zone).year
            val pos = EpisodePosition(season, episode)
            val prevMax = progress.maxPosition
            if (prevMax == null || pos > prevMax) {
                progress.maxPosition = pos
            }
        }
        if (priorByShow.isEmpty()) return emptyList()

        val best =
            ctx.completedShows
                .mapNotNull { show ->
                    val prior = priorByShow[show.mediaKey] ?: return@mapNotNull null
                    val priorMax = prior.maxPosition ?: return@mapNotNull null
                    val currentMax =
                        show.plays
                            .mapNotNull { play ->
                                val s = play.parentIndex ?: return@mapNotNull null
                                val e = play.mediaIndex ?: return@mapNotNull null
                                if (s < 0 || e < 0) null else EpisodePosition(s, e)
                            }.maxOrNull() ?: return@mapNotNull null
                    if (currentMax <= priorMax) return@mapNotNull null
                    val allYears = prior.years + ctx.year
                    if (allYears.size < SLOW_BURN_MIN_YEARS) return@mapNotNull null
                    SlowBurnMatch(
                        aggregate = show,
                        totalYears = allYears.size,
                        firstYear = allYears.min(),
                        newMax = currentMax,
                    )
                }.maxWithOrNull(
                    compareBy<SlowBurnMatch> { it.totalYears }
                        .thenBy { it.newMax }
                        .thenByDescending { it.aggregate.title.lowercase() },
                ) ?: return emptyList()

        val epCode = "S%02dE%02d".format(Locale.US, best.newMax.season, best.newMax.episode)
        val score =
            (SLOW_BURN_BASE_SCORE + (best.totalYears - SLOW_BURN_MIN_YEARS) * SLOW_BURN_YEAR_BONUS)
                .coerceAtMost(SLOW_BURN_MAX_SCORE)
        return listOf(
            WrappedPatternCandidate(
                id = "multi_year_slow_burn:${best.aggregate.mediaKey}",
                kind = "multi_year_slow_burn",
                family = PatternFamily.MULTI_YEAR,
                eyebrow = "Slow Burn",
                surpriseScore = score,
                headline = "Slow Burn: ${best.aggregate.title}",
                subtitle = "Progressed to $epCode across ${best.totalYears} calendar years since ${best.firstYear}",
                metricLabel = "${best.totalYears} years • $epCode",
                mediaRef = best.aggregate.toMediaRef(),
                dedupeKey = "show:${best.aggregate.mediaKey}",
            ),
        )
    }
}

/**
 * Tier 3 detector: Requires >= 15 completed movies in `ctx.year` and >= 1 prior year of history.
 * Fires when >= 85% are first-time watches or >= 35% are comfort rewatches.
 */
object DiscoveryRateDetector : WrappedPatternDetector {
    override fun detect(ctx: WrappedPatternContext): List<WrappedPatternCandidate> {
        if (ctx.priorPlays.isEmpty() || ctx.completedMovies.size < DISCOVERY_MIN_MOVIES) return emptyList()
        val priorMovieKeys =
            ctx.priorPlays
                .filter { it.mediaType.equals("movie", ignoreCase = true) && it.isWatched }
                .mapTo(HashSet()) { normalizeMovieKey(it.title, it.year) }

        val totalMovies = ctx.completedMovies.size
        val rewatchedCount = ctx.completedMovies.count { it.mediaKey in priorMovieKeys }
        val firstTimeCount = totalMovies - rewatchedCount
        val firstTimeShare = firstTimeCount.toDouble() / totalMovies.toDouble()
        val rewatchShare = rewatchedCount.toDouble() / totalMovies.toDouble()

        return when {
            firstTimeShare >= DISCOVERY_FIRST_TIME_THRESHOLD -> {
                val pct = (firstTimeShare * PERCENT_SCALE).roundToInt()
                val score =
                    (DISCOVERY_BASE_SCORE + (firstTimeShare - DISCOVERY_FIRST_TIME_THRESHOLD) * DISCOVERY_SCORE_SCALE)
                        .coerceAtMost(DISCOVERY_MAX_SCORE)
                listOf(
                    WrappedPatternCandidate(
                        id = "discovery_rate:explorer",
                        kind = "discovery_rate",
                        family = PatternFamily.MULTI_YEAR,
                        eyebrow = "Discovery",
                        surpriseScore = score,
                        headline = "First-Time Explorer",
                        subtitle = "$firstTimeCount of $totalMovies completed movies were first-time watches in ${ctx.year}",
                        metricLabel = "$pct% first-time",
                    ),
                )
            }
            rewatchShare >= DISCOVERY_REWATCH_THRESHOLD -> {
                val pct = (rewatchShare * PERCENT_SCALE).roundToInt()
                val score =
                    (DISCOVERY_BASE_SCORE + (rewatchShare - DISCOVERY_REWATCH_THRESHOLD) * DISCOVERY_SCORE_SCALE)
                        .coerceAtMost(DISCOVERY_MAX_SCORE)
                listOf(
                    WrappedPatternCandidate(
                        id = "discovery_rate:comfort_rewatcher",
                        kind = "discovery_rate",
                        family = PatternFamily.MULTI_YEAR,
                        eyebrow = "Rewatch Habit",
                        surpriseScore = score,
                        headline = "Comfort Rewatcher",
                        subtitle = "$rewatchedCount of $totalMovies completed movies were returning favorites",
                        metricLabel = "$pct% rewatches",
                    ),
                )
            }
            else -> emptyList()
        }
    }
}
