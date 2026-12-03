@file:Suppress("TooManyFunctions")

package app.hononeko.miru.analytics.patterns

import app.hononeko.miru.adapter.PlayerPlatformNormalizer
import app.hononeko.miru.analytics.rollup.normalizeMovieKey
import app.hononeko.miru.analytics.rollup.normalizeShowTitle
import app.hononeko.miru.persistence.model.PersonalPatternPlayRow
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt

private const val SECONDS_PER_HOUR = 3_600.0
private const val PERCENT_SCALE = 100.0
private const val SHORT_DAY_FORMAT_PATTERN = "MMM d"

private val MOVIE_MILESTONES = listOf(100, 250, 500, 1_000, 2_500)
private const val MILESTONE_MOVIE_SCORE_BASE = 84.0
private val EPISODE_MILESTONES = listOf(1_000, 2_500, 5_000, 10_000)
private const val MILESTONE_EPISODE_SCORE_BASE = 82.0
private val HOUR_MILESTONES = listOf(500, 1_000, 2_500, 5_000)
private const val MILESTONE_HOUR_SCORE_BASE = 83.0
private const val MILESTONE_TIER_BONUS = 2.5
private const val MILESTONE_MAX_SCORE = 95.0

private const val RECORD_YEAR_MIN_PRIOR_YEARS = 2
private const val RECORD_YEAR_MIN_HOURS = 20.0
private const val RECORD_YEAR_MIN_LIFT = 1.10
private const val RECORD_YEAR_BASE_SCORE = 82.0
private const val RECORD_YEAR_LIFT_BONUS = 15.0
private const val RECORD_YEAR_MAX_SCORE = 91.0
private const val YOY_PACE_MIN_CHANGE = 0.30
private const val YOY_PACE_BASE_SCORE = 74.0
private const val YOY_PACE_CHANGE_BONUS = 10.0
private const val YOY_PACE_MAX_SCORE = 82.0

private const val WATCH_PACE_RECENT_DAYS = 30L
private const val WATCH_PACE_PRIOR_MONTHS = 6L
private const val WATCH_PACE_MIN_RECENT_HOURS = 15.0
private const val WATCH_PACE_MIN_MULTIPLIER = 1.6
private const val WATCH_PACE_BASE_SCORE = 78.0
private const val WATCH_PACE_MULT_BONUS = 6.0
private const val WATCH_PACE_MAX_SCORE = 88.0

private const val MOOD_PHASE_MIN_PLAYS_30D = 8
private const val MOOD_PHASE_MIN_SWING = 0.25
private const val MOOD_PHASE_BASE_SCORE = 75.0
private const val MOOD_PHASE_SWING_BONUS = 20.0
private const val MOOD_PHASE_MAX_SCORE = 85.0

private const val RECENT_GENRE_SHIFT_RECENT_DAYS = 90L
private const val RECENT_GENRE_SHIFT_TOTAL_MONTHS = 12L
private const val RECENT_GENRE_SHIFT_MIN_TITLES = 4
private const val RECENT_GENRE_SHIFT_BASE_SCORE = 77.0
private const val RECENT_GENRE_SHIFT_TITLE_BONUS = 1.5
private const val RECENT_GENRE_SHIFT_MAX_SCORE = 86.0

private const val BUSIEST_DAY_MIN_HOURS = 5.0
private const val BUSIEST_DAY_MIN_PLAYS = 3
private const val BUSIEST_DAY_BASE_SCORE = 70.0
private const val BUSIEST_DAY_HOUR_BONUS = 1.5
private const val BUSIEST_DAY_MAX_SCORE = 82.0

private const val SEASON_FINISHER_MIN_EPISODES = 6
private const val SEASON_FINISHER_DEFAULT_MIN_SEASONS = 3
private const val SEASON_FINISHER_BASE_SCORE = 71.0
private const val SEASON_FINISHER_EXTRA_BONUS = 2.0
private const val SEASON_FINISHER_MAX_SCORE = 82.0

private const val COMPLETION_RATE_MIN_STARTED_SEC = 600
private const val COMPLETION_RATE_MIN_MOVIES = 15
private const val COMPLETION_RATE_MIN_RATIO = 0.92
private const val COMPLETION_RATE_BASE_SCORE = 68.0
private const val COMPLETION_RATE_BONUS_SCALE = 80.0
private const val COMPLETION_RATE_MAX_SCORE = 76.0

private const val CINEMA_4K_MIN_MOVIES = 10
private const val CINEMA_4K_MIN_RATIO = 0.60
private const val CINEMA_4K_BASE_SCORE = 66.0
private const val CINEMA_4K_RATIO_BONUS = 20.0
private const val CINEMA_4K_MAX_SCORE = 76.0

private const val DEVICE_LOYALTY_MIN_PLAYS = 25
private const val DEVICE_LOYALTY_MIN_SHARE = 0.85
private const val DEVICE_LOYALTY_BASE_SCORE = 65.0
private const val DEVICE_LOYALTY_SHARE_BONUS = 40.0
private const val DEVICE_LOYALTY_MAX_SCORE = 74.0
private const val SCREEN_HOPPER_MIN_PLATFORMS = 4
private const val SCREEN_HOPPER_MIN_PLAYS_PER_PLATFORM = 3
private const val SCREEN_HOPPER_BASE_SCORE = 66.0
private const val SCREEN_HOPPER_EXTRA_PLATFORM_BONUS = 2.0
private const val SCREEN_HOPPER_MAX_SCORE = 74.0

private const val LAN_WAN_GUARD_MIN_SHARE = 0.10
private const val AWAY_FROM_HOME_MIN_HOURS = 5.0
private const val AWAY_FROM_HOME_BASE_SCORE = 69.0
private const val AWAY_FROM_HOME_HOUR_BONUS = 0.4
private const val AWAY_FROM_HOME_MAX_SCORE = 79.0

private val SHORT_DATE_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern(SHORT_DAY_FORMAT_PATTERN, Locale.US)

private val LIVING_ROOM_PLATFORMS =
    setOf(
        "apple tv",
        "android tv",
        "roku",
        "fire tv",
        "samsung",
        "lg",
        "webos",
        "tizen",
        "playstation",
        "xbox",
        "shield",
        "kodi",
        "tvos",
        "chromecast",
        "vizio",
        "hisense",
    )

/**
 * Shared reverse-proxy guard for `location`-based detectors: requires BOTH `lan` and `wan` to represent
 * at least 10% of overall plays so single-location reverse-proxy setups never false-trigger.
 */
internal fun hasBalancedLanWanTelemetry(plays: List<PersonalPatternPlayRow>): Boolean {
    if (plays.isEmpty()) return false
    var lanCount = 0
    var wanCount = 0
    for (play in plays) {
        when {
            play.location.equals("lan", ignoreCase = true) -> lanCount++
            play.location.equals("wan", ignoreCase = true) -> wanCount++
        }
    }
    val total = plays.size.toDouble()
    return (lanCount.toDouble() / total) >= LAN_WAN_GUARD_MIN_SHARE &&
        (wanCount.toDouble() / total) >= LAN_WAN_GUARD_MIN_SHARE
}

internal fun is4KResolution(rawResolution: String?): Boolean {
    val value = rawResolution?.trim()?.lowercase() ?: return false
    if (value.isEmpty()) return false
    return "4k" in value || "2160" in value
}

private fun playDisplayTitle(play: PersonalPatternPlayRow): String =
    if (play.mediaType.equals("episode", ignoreCase = true)) {
        normalizeShowTitle(play.grandparentTitle, play.title)
    } else {
        play.title
    }

private fun formatOrdinal(n: Int): String {
    val formatted = "%,d".format(Locale.US, n)
    val mod100 = n % 100
    val suffix =
        if (mod100 in 11..13) {
            "th"
        } else {
            when (n % 10) {
                1 -> "st"
                2 -> "nd"
                3 -> "rd"
                else -> "th"
            }
        }
    return "$formatted$suffix"
}

/**
 * Detects all-time cumulative milestones crossed during the target period (movies: 100/250/500/1000/2500,
 * episodes: 1000/2500/5000/10000, hours: 500/1000/2500/5000), naming the exact title that crossed the mark.
 */
object AllTimeMilestoneDetector : WrappedPatternDetector {
    override fun detect(ctx: WrappedPatternContext): List<WrappedPatternCandidate> {
        if (ctx.watchedMediaPlays.isEmpty()) return emptyList()
        var priorMovies = 0
        var priorEpisodes = 0
        var priorWatchSec = 0L
        for (play in ctx.watchedPriorPlays) {
            priorWatchSec += sanitizedWatchedDurationSec(play.watchedDurationSec, play.durationMs)
            if (!play.isWatched) continue
            when {
                play.mediaType.equals("movie", ignoreCase = true) -> priorMovies++
                play.mediaType.equals("episode", ignoreCase = true) -> priorEpisodes++
            }
        }
        val candidate =
            findBestMilestoneCrossed(
                priorMovies = priorMovies,
                priorEpisodes = priorEpisodes,
                priorWatchSec = priorWatchSec,
                targetOrderedPlays = ctx.watchedMediaPlays,
                periodSuffix = "in ${ctx.year}",
            ) ?: return emptyList()
        return listOf(candidate)
    }

    internal fun detectRecent(
        allOrderedPlays: List<PersonalPatternPlayRow>,
        recentStartMs: Long,
    ): WrappedPatternCandidate? {
        val watchedPlays = allOrderedPlays.filterNot { isMusicMediaType(it.mediaType) }
        if (watchedPlays.isEmpty()) return null
        var priorMovies = 0
        var priorEpisodes = 0
        var priorWatchSec = 0L
        val recentPlays = ArrayList<PersonalPatternPlayRow>()
        for (play in watchedPlays) {
            if (play.stoppedAtMs < recentStartMs) {
                priorWatchSec += sanitizedWatchedDurationSec(play.watchedDurationSec, play.durationMs)
                if (play.isWatched) {
                    when {
                        play.mediaType.equals("movie", ignoreCase = true) -> priorMovies++
                        play.mediaType.equals("episode", ignoreCase = true) -> priorEpisodes++
                    }
                }
            } else {
                recentPlays += play
            }
        }
        if (recentPlays.isEmpty()) return null
        return findBestMilestoneCrossed(
            priorMovies = priorMovies,
            priorEpisodes = priorEpisodes,
            priorWatchSec = priorWatchSec,
            targetOrderedPlays = recentPlays,
            periodSuffix = "this month",
        )
    }

    private fun findBestMilestoneCrossed(
        priorMovies: Int,
        priorEpisodes: Int,
        priorWatchSec: Long,
        targetOrderedPlays: List<PersonalPatternPlayRow>,
        periodSuffix: String,
    ): WrappedPatternCandidate? {
        var movieCount = priorMovies
        var episodeCount = priorEpisodes
        var totalWatchSec = priorWatchSec
        val crossed = ArrayList<WrappedPatternCandidate>()

        for (play in targetOrderedPlays) {
            val prevMovies = movieCount
            val prevEpisodes = episodeCount
            val prevHours = (totalWatchSec / SECONDS_PER_HOUR).toInt()

            totalWatchSec += sanitizedWatchedDurationSec(play.watchedDurationSec, play.durationMs)
            val afterHours = (totalWatchSec / SECONDS_PER_HOUR).toInt()
            if (play.isWatched) {
                when {
                    play.mediaType.equals("movie", ignoreCase = true) -> movieCount++
                    play.mediaType.equals("episode", ignoreCase = true) -> episodeCount++
                }
            }

            checkCrossedThreshold(
                prev = prevMovies,
                after = movieCount,
                thresholds = MOVIE_MILESTONES,
                baseScore = MILESTONE_MOVIE_SCORE_BASE,
            )?.let { (milestone, score) ->
                val title = playDisplayTitle(play)
                val ord = formatOrdinal(milestone)
                crossed +=
                    WrappedPatternCandidate(
                        id = "all_time_milestone:movies:$milestone",
                        kind = "all_time_milestone",
                        family = PatternFamily.MULTI_YEAR,
                        eyebrow = "Milestone",
                        surpriseScore = score,
                        headline = "$ord Movie Milestone",
                        subtitle = "$title became your $ord completed movie $periodSuffix",
                        metricLabel = "${"%,d".format(Locale.US, milestone)} movies",
                        mediaRef = play.toMediaRef(),
                    )
            }

            checkCrossedThreshold(
                prev = prevEpisodes,
                after = episodeCount,
                thresholds = EPISODE_MILESTONES,
                baseScore = MILESTONE_EPISODE_SCORE_BASE,
            )?.let { (milestone, score) ->
                val title = playDisplayTitle(play)
                val ord = formatOrdinal(milestone)
                crossed +=
                    WrappedPatternCandidate(
                        id = "all_time_milestone:episodes:$milestone",
                        kind = "all_time_milestone",
                        family = PatternFamily.MULTI_YEAR,
                        eyebrow = "Milestone",
                        surpriseScore = score,
                        headline = "$ord Episode Milestone",
                        subtitle = "$title pushed you past ${"%,d".format(Locale.US, milestone)} completed episodes $periodSuffix",
                        metricLabel = "${"%,d".format(Locale.US, milestone)} episodes",
                        mediaRef = play.toMediaRef(),
                    )
            }

            checkCrossedThreshold(
                prev = prevHours,
                after = afterHours,
                thresholds = HOUR_MILESTONES,
                baseScore = MILESTONE_HOUR_SCORE_BASE,
            )?.let { (milestone, score) ->
                val title = playDisplayTitle(play)
                val formatted = "%,d".format(Locale.US, milestone)
                crossed +=
                    WrappedPatternCandidate(
                        id = "all_time_milestone:hours:$milestone",
                        kind = "all_time_milestone",
                        family = PatternFamily.MULTI_YEAR,
                        eyebrow = "Milestone",
                        surpriseScore = score,
                        headline = "$formatted Hours Watched",
                        subtitle = "Crossed $formatted all-time watch hours while watching $title $periodSuffix",
                        metricLabel = "$formatted hrs all-time",
                        mediaRef = play.toMediaRef(),
                    )
            }
        }

        return crossed.maxWithOrNull(
            compareBy<WrappedPatternCandidate> { it.surpriseScore }
                .thenByDescending { it.id },
        )
    }

    private fun checkCrossedThreshold(
        prev: Int,
        after: Int,
        thresholds: List<Int>,
        baseScore: Double,
    ): Pair<Int, Double>? {
        if (after <= prev) return null
        var matchedIndex = -1
        for (idx in thresholds.indices) {
            val threshold = thresholds[idx]
            if (prev < threshold && after >= threshold) {
                matchedIndex = idx
            }
        }
        if (matchedIndex < 0) return null
        val score = (baseScore + matchedIndex * MILESTONE_TIER_BONUS).coerceAtMost(MILESTONE_MAX_SCORE)
        return thresholds[matchedIndex] to score
    }
}

/**
 * Compares total watched hours in `ctx.year` against all prior full years when >= 2 prior years exist.
 * Fires when `ctx.year` is a new personal record (>= 10% lift) or a notable YoY shift (>= 30%).
 */
object RecordYearPaceDetector : WrappedPatternDetector {
    override fun detect(ctx: WrappedPatternContext): List<WrappedPatternCandidate> {
        if (ctx.watchedPriorPlays.isEmpty() || ctx.watchedMediaPlays.isEmpty()) return emptyList()
        val zone = ctx.effectiveZone
        val priorSecByYear = HashMap<Int, Long>()
        for (play in ctx.watchedPriorPlays) {
            val sec = sanitizedWatchedDurationSec(play.watchedDurationSec, play.durationMs)
            if (sec <= 0L) continue
            val y = Instant.ofEpochMilli(play.stoppedAtMs).atZone(zone).year
            if (y < ctx.year) {
                priorSecByYear[y] = (priorSecByYear[y] ?: 0L) + sec
            }
        }
        if (priorSecByYear.size < RECORD_YEAR_MIN_PRIOR_YEARS) return emptyList()

        val currentHours =
            ctx.watchedMediaPlays.sumOf { sanitizedWatchedDurationSec(it.watchedDurationSec, it.durationMs) } / SECONDS_PER_HOUR
        if (currentHours < RECORD_YEAR_MIN_HOURS) return emptyList()

        val bestPrior = priorSecByYear.entries.maxByOrNull { it.value } ?: return emptyList()
        val bestPriorHours = bestPrior.value / SECONDS_PER_HOUR
        if (bestPriorHours > 0.0 && currentHours >= bestPriorHours * RECORD_YEAR_MIN_LIFT) {
            val liftRatio = currentHours / bestPriorHours
            val liftPct = ((liftRatio - 1.0) * PERCENT_SCALE).roundToInt()
            val score =
                (RECORD_YEAR_BASE_SCORE + (liftRatio - RECORD_YEAR_MIN_LIFT) * RECORD_YEAR_LIFT_BONUS)
                    .coerceAtMost(RECORD_YEAR_MAX_SCORE)
            return listOf(
                WrappedPatternCandidate(
                    id = "record_year:${ctx.year}",
                    kind = "record_year",
                    family = PatternFamily.MULTI_YEAR,
                    eyebrow = "Record Year",
                    surpriseScore = score,
                    headline = "Personal Record Year",
                    subtitle =
                        "Logged ${currentHours.roundToInt()}h in ${ctx.year} — " +
                            "$liftPct% above your previous best (${bestPrior.key})",
                    metricLabel = "+$liftPct% vs ${bestPrior.key}",
                ),
            )
        }

        val prevYear = ctx.year - 1
        val prevYearHours = (priorSecByYear[prevYear] ?: 0L) / SECONDS_PER_HOUR
        if (prevYearHours < RECORD_YEAR_MIN_HOURS) return emptyList()
        val changeRatio = (currentHours - prevYearHours) / prevYearHours
        if (abs(changeRatio) < YOY_PACE_MIN_CHANGE) return emptyList()

        val pct = (changeRatio * PERCENT_SCALE).roundToInt()
        val sign = if (pct > 0) "+" else ""
        val headline = if (pct > 0) "Big Year-over-Year Jump" else "Quieter Year-over-Year Pace"
        val score =
            (YOY_PACE_BASE_SCORE + (abs(changeRatio) - YOY_PACE_MIN_CHANGE) * YOY_PACE_CHANGE_BONUS)
                .coerceAtMost(YOY_PACE_MAX_SCORE)
        return listOf(
            WrappedPatternCandidate(
                id = "yoy_pace:${ctx.year}",
                kind = "yoy_pace",
                family = PatternFamily.MULTI_YEAR,
                eyebrow = "Year-over-Year",
                surpriseScore = score,
                headline = headline,
                subtitle = "Watched ${currentHours.roundToInt()}h in ${ctx.year} vs ${prevYearHours.roundToInt()}h in $prevYear",
                metricLabel = "$sign$pct% vs $prevYear",
            ),
        )
    }
}

/** Highest watch-time local calendar day (>= 5h and >= 3 plays). */
object BusiestSingleDayDetector : WrappedPatternDetector {
    override fun detect(ctx: WrappedPatternContext): List<WrappedPatternCandidate> {
        if (ctx.watchedMediaPlays.size < BUSIEST_DAY_MIN_PLAYS) return emptyList()
        val zone = ctx.effectiveZone
        val byDate = LinkedHashMap<LocalDate, MutableList<PersonalPatternPlayRow>>()
        for (play in ctx.watchedMediaPlays) {
            val date = Instant.ofEpochMilli(play.stoppedAtMs).atZone(zone).toLocalDate()
            byDate.getOrPut(date) { ArrayList() } += play
        }
        val best =
            byDate.entries
                .mapNotNull { (date, plays) ->
                    if (plays.size < BUSIEST_DAY_MIN_PLAYS) return@mapNotNull null
                    val totalSec = mergedLocalDayWatchSec(plays, date, zone)
                    if (totalSec / SECONDS_PER_HOUR < BUSIEST_DAY_MIN_HOURS) return@mapNotNull null
                    Triple(date, totalSec, plays)
                }.maxWithOrNull(
                    compareBy<Triple<LocalDate, Long, List<PersonalPatternPlayRow>>> { it.second }
                        .thenBy { it.third.size }
                        .thenBy { it.first },
                ) ?: return emptyList()

        val (date, totalSec, plays) = best
        val hours = totalSec / SECONDS_PER_HOUR
        val formattedHours = "%.1fh".format(Locale.US, hours)
        val dateLabel = date.format(SHORT_DATE_FORMATTER)
        val rep = plays.maxByOrNull { sanitizedWatchedDurationSec(it.watchedDurationSec, it.durationMs) } ?: plays.last()
        val score =
            (BUSIEST_DAY_BASE_SCORE + (hours - BUSIEST_DAY_MIN_HOURS) * BUSIEST_DAY_HOUR_BONUS)
                .coerceAtMost(BUSIEST_DAY_MAX_SCORE)
        return listOf(
            WrappedPatternCandidate(
                id = "busiest_single_day:$date",
                kind = "busiest_single_day",
                family = PatternFamily.HABITS,
                eyebrow = "Busiest Day",
                surpriseScore = score,
                headline = "Busiest Day: $dateLabel",
                subtitle = "Logged $formattedHours across ${plays.size} plays on $dateLabel",
                metricLabel = "$formattedHours • ${plays.size} plays",
                mediaRef = rep.toMediaRef(),
            ),
        )
    }
}

/** Distinct TV seasons with >= 6 completed episodes (>= 3 seasons in Year in Review, >= 2 in Evergreen 90d). */
object SeasonFinisherDetector : WrappedPatternDetector {
    override fun detect(ctx: WrappedPatternContext): List<WrappedPatternCandidate> =
        detectWithMinSeasons(ctx, SEASON_FINISHER_DEFAULT_MIN_SEASONS)

    internal fun detectWithMinSeasons(
        ctx: WrappedPatternContext,
        minSeasons: Int,
    ): List<WrappedPatternCandidate> {
        if (ctx.episodePlays.isEmpty()) return emptyList()
        val epsBySeason = LinkedHashMap<Pair<String, Int>, MutableMap<Int, PersonalPatternPlayRow>>()
        for (play in ctx.episodePlays) {
            if (!play.isWatched) continue
            val season = play.parentIndex ?: continue
            val episode = play.mediaIndex ?: continue
            if (season <= 0 || episode <= 0) continue
            val showKey = normalizeShowTitle(play.grandparentTitle, play.title).lowercase()
            val map = epsBySeason.getOrPut(showKey to season) { LinkedHashMap() }
            map[episode] = play
        }
        val finished =
            epsBySeason.entries
                .filter { it.value.size >= SEASON_FINISHER_MIN_EPISODES }
                .sortedWith(
                    compareByDescending<Map.Entry<Pair<String, Int>, MutableMap<Int, PersonalPatternPlayRow>>> { it.value.size }
                        .thenBy { it.key.first }
                        .thenBy { it.key.second },
                )
        if (finished.size < minSeasons) return emptyList()

        val count = finished.size
        val sampleShows =
            finished
                .map { entry -> playDisplayTitle(entry.value.values.last()) }
                .distinct()
                .take(3)
        val rep = finished.first().value.values.last()
        val score =
            (SEASON_FINISHER_BASE_SCORE + (count - minSeasons) * SEASON_FINISHER_EXTRA_BONUS)
                .coerceAtMost(SEASON_FINISHER_MAX_SCORE)
        return listOf(
            WrappedPatternCandidate(
                id = "season_finisher:$count",
                kind = "season_finisher",
                family = PatternFamily.HABITS,
                eyebrow = "Season Finisher",
                surpriseScore = score,
                headline = "Finished $count TV Seasons",
                subtitle = "Completed full season runs across ${sampleShows.joinToString(", ")}",
                metricLabel = "$count seasons",
                mediaRef = rep.toMediaRef(),
            ),
        )
    }
}

/** % of started movies (`watchedDurationSec >= 600`) that reached `isWatched == true` (>= 92% across >= 15 movies). */
object MovieCompletionRateDetector : WrappedPatternDetector {
    override fun detect(ctx: WrappedPatternContext): List<WrappedPatternCandidate> {
        if (ctx.moviePlays.isEmpty()) return emptyList()
        val startedStatus = LinkedHashMap<String, Boolean>()
        for (play in ctx.moviePlays) {
            if (play.watchedDurationSec < COMPLETION_RATE_MIN_STARTED_SEC && !play.isWatched) continue
            val key = normalizeMovieKey(play.title, play.year)
            val prev = startedStatus[key] ?: false
            startedStatus[key] = prev || play.isWatched
        }
        val totalStarted = startedStatus.size
        if (totalStarted < COMPLETION_RATE_MIN_MOVIES) return emptyList()
        val completed = startedStatus.values.count { it }
        val ratio = completed.toDouble() / totalStarted.toDouble()
        if (ratio < COMPLETION_RATE_MIN_RATIO) return emptyList()

        val pct = (ratio * PERCENT_SCALE).roundToInt()
        val score =
            (COMPLETION_RATE_BASE_SCORE + (ratio - COMPLETION_RATE_MIN_RATIO) * COMPLETION_RATE_BONUS_SCALE)
                .coerceAtMost(COMPLETION_RATE_MAX_SCORE)
        return listOf(
            WrappedPatternCandidate(
                id = "movie_completion_rate:$pct",
                kind = "movie_completion_rate",
                family = PatternFamily.HABITS,
                eyebrow = "Completionist",
                surpriseScore = score,
                headline = "Movie Completionist",
                subtitle = "Finished $completed of $totalStarted movies you started in ${ctx.year}",
                metricLabel = "$pct% finished",
            ),
        )
    }
}

/** Telemetry detector: completed movies with 4K/2160p resolution >= 60% across >= 10 movies with known resolution. */
object Cinema4KRatioDetector : WrappedPatternDetector {
    override fun detect(ctx: WrappedPatternContext): List<WrappedPatternCandidate> {
        val knownMovies =
            ctx.completedMovies.filter { movie ->
                movie.plays.any { !it.videoResolution.isNullOrBlank() }
            }
        if (knownMovies.size < CINEMA_4K_MIN_MOVIES) return emptyList()

        val fourKMovies =
            knownMovies.filter { movie ->
                movie.plays.any { is4KResolution(it.videoResolution) }
            }
        val ratio = fourKMovies.size.toDouble() / knownMovies.size.toDouble()
        if (ratio < CINEMA_4K_MIN_RATIO) return emptyList()

        val pct = (ratio * PERCENT_SCALE).roundToInt()
        val rep = fourKMovies.maxByOrNull { it.totalWatchDurationSec } ?: fourKMovies.last()
        val score =
            (CINEMA_4K_BASE_SCORE + (ratio - CINEMA_4K_MIN_RATIO) * CINEMA_4K_RATIO_BONUS)
                .coerceAtMost(CINEMA_4K_MAX_SCORE)
        return listOf(
            WrappedPatternCandidate(
                id = "cinema_4k_ratio:$pct",
                kind = "cinema_4k_ratio",
                family = PatternFamily.TELEMETRY,
                eyebrow = "4K Cinema",
                surpriseScore = score,
                headline = "$pct% 4K Cinema",
                subtitle = "${fourKMovies.size} of ${knownMovies.size} completed movies were streamed in 4K Ultra HD",
                metricLabel = "$pct% in 4K",
                mediaRef = rep.toMediaRef(),
            ),
        )
    }
}

/**
 * Telemetry detector: platform loyalty (>= 85% on one platform across >= 25 plays) OR
 * Screen Hopper (>= 4 distinct platforms with >= 3 plays each).
 */
object DeviceLoyaltyDetector : WrappedPatternDetector {
    override fun detect(ctx: WrappedPatternContext): List<WrappedPatternCandidate> {
        if (ctx.watchedMediaPlays.size < DEVICE_LOYALTY_MIN_PLAYS) return emptyList()
        val countsByPlatform = LinkedHashMap<String, Int>()
        var knownPlays = 0
        for (play in ctx.watchedMediaPlays) {
            val resolved =
                PlayerPlatformNormalizer.resolvePlatform(
                    platform = play.playerPlatform,
                    product = play.playerProduct,
                    title = play.playerName,
                ) ?: play.playerName?.trim()?.takeIf { it.isNotEmpty() }
                    ?: continue
            knownPlays++
            countsByPlatform[resolved] = (countsByPlatform[resolved] ?: 0) + 1
        }
        if (knownPlays < DEVICE_LOYALTY_MIN_PLAYS) return emptyList()

        val top =
            countsByPlatform.entries.maxWithOrNull(
                compareBy<Map.Entry<String, Int>> { it.value }.thenByDescending { it.key.lowercase() },
            ) ?: return emptyList()
        val topShare = top.value.toDouble() / knownPlays.toDouble()
        if (topShare >= DEVICE_LOYALTY_MIN_SHARE) {
            val pct = (topShare * PERCENT_SCALE).roundToInt()
            val isLivingRoom = top.key.lowercase() in LIVING_ROOM_PLATFORMS
            val headline = if (isLivingRoom) "Living Room Loyal" else "${top.key} Loyal"
            val score =
                (DEVICE_LOYALTY_BASE_SCORE + (topShare - DEVICE_LOYALTY_MIN_SHARE) * DEVICE_LOYALTY_SHARE_BONUS)
                    .coerceAtMost(DEVICE_LOYALTY_MAX_SCORE)
            return listOf(
                WrappedPatternCandidate(
                    id = "device_loyalty:${top.key.lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_')}",
                    kind = "device_loyalty",
                    family = PatternFamily.TELEMETRY,
                    eyebrow = "Device Habit",
                    surpriseScore = score,
                    headline = headline,
                    subtitle = "$pct% of your plays (${top.value} of $knownPlays) ran on ${top.key}",
                    metricLabel = "$pct% on ${top.key}",
                ),
            )
        }

        val activePlatforms = countsByPlatform.entries.filter { it.value >= SCREEN_HOPPER_MIN_PLAYS_PER_PLATFORM }
        if (activePlatforms.size >= SCREEN_HOPPER_MIN_PLATFORMS) {
            val count = activePlatforms.size
            val topThree = activePlatforms.sortedByDescending { it.value }.take(3).map { it.key }
            val score =
                (SCREEN_HOPPER_BASE_SCORE + (count - SCREEN_HOPPER_MIN_PLATFORMS) * SCREEN_HOPPER_EXTRA_PLATFORM_BONUS)
                    .coerceAtMost(SCREEN_HOPPER_MAX_SCORE)
            return listOf(
                WrappedPatternCandidate(
                    id = "device_screen_hopper:$count",
                    kind = "device_screen_hopper",
                    family = PatternFamily.TELEMETRY,
                    eyebrow = "Device Habit",
                    surpriseScore = score,
                    headline = "Screen Hopper",
                    subtitle = "Streamed regularly across $count platforms including ${topThree.joinToString(", ")}",
                    metricLabel = "$count platforms",
                ),
            )
        }
        return emptyList()
    }
}

/**
 * Telemetry detector: `location = "wan"` watch hours (>= 5h), strictly guarded so BOTH `lan` and `wan`
 * are >= 10% of overall plays (prevents reverse-proxy false positives).
 */
object AwayFromHomeDetector : WrappedPatternDetector {
    override fun detect(ctx: WrappedPatternContext): List<WrappedPatternCandidate> {
        if (!hasBalancedLanWanTelemetry(ctx.orderedPlays)) return emptyList()
        var wanSec = 0L
        var wanPlays = 0
        for (play in ctx.orderedPlays) {
            if (play.location.equals("wan", ignoreCase = true)) {
                wanSec += sanitizedWatchedDurationSec(play.watchedDurationSec, play.durationMs)
                wanPlays++
            }
        }
        val wanHours = wanSec / SECONDS_PER_HOUR
        if (wanHours < AWAY_FROM_HOME_MIN_HOURS) return emptyList()

        val roundedHours = wanHours.roundToInt()
        val score =
            (AWAY_FROM_HOME_BASE_SCORE + (wanHours - AWAY_FROM_HOME_MIN_HOURS) * AWAY_FROM_HOME_HOUR_BONUS)
                .coerceAtMost(AWAY_FROM_HOME_MAX_SCORE)
        return listOf(
            WrappedPatternCandidate(
                id = "away_from_home:$roundedHours",
                kind = "away_from_home",
                family = PatternFamily.TELEMETRY,
                eyebrow = "On the Road",
                surpriseScore = score,
                headline = "Away From Home",
                subtitle = "Logged ${roundedHours}h across $wanPlays remote streams outside your home network",
                metricLabel = "${roundedHours}h remote",
            ),
        )
    }
}

/** Evergreen rolling detector: 30d watch hours vs. prior 6-month monthly average (>= 1.6x and >= 15h). */
internal fun detectWatchPaceVsUsual(
    orderedPlays: List<PersonalPatternPlayRow>,
    today: LocalDate,
    zone: ZoneId,
): WrappedPatternCandidate? {
    val recentStartMs = today.minusDays(WATCH_PACE_RECENT_DAYS - 1L).atStartOfDay(zone).toInstant().toEpochMilli()
    val priorStartMs =
        today
            .minusDays(WATCH_PACE_RECENT_DAYS - 1L)
            .minusMonths(WATCH_PACE_PRIOR_MONTHS)
            .atStartOfDay(zone)
            .toInstant()
            .toEpochMilli()

    var recentSec = 0L
    var priorSec = 0L
    for (play in orderedPlays) {
        if (isMusicMediaType(play.mediaType)) continue
        val sec = sanitizedWatchedDurationSec(play.watchedDurationSec, play.durationMs)
        if (sec <= 0L) continue
        when {
            play.stoppedAtMs >= recentStartMs -> recentSec += sec
            play.stoppedAtMs >= priorStartMs -> priorSec += sec
        }
    }
    val recentHours = recentSec / SECONDS_PER_HOUR
    val avgPriorMonthHours = (priorSec / SECONDS_PER_HOUR) / WATCH_PACE_PRIOR_MONTHS.toDouble()
    if (recentHours < WATCH_PACE_MIN_RECENT_HOURS || avgPriorMonthHours <= 0.0) return null

    val multiplier = recentHours / avgPriorMonthHours
    if (multiplier < WATCH_PACE_MIN_MULTIPLIER) return null

    val formattedMult = "%.1f×".format(Locale.US, multiplier)
    val score =
        (WATCH_PACE_BASE_SCORE + (multiplier - WATCH_PACE_MIN_MULTIPLIER) * WATCH_PACE_MULT_BONUS)
            .coerceAtMost(WATCH_PACE_MAX_SCORE)
    return WrappedPatternCandidate(
        id = "evergreen_watch_pace",
        kind = "evergreen_watch_pace",
        family = PatternFamily.HABITS,
        eyebrow = "Watch Pace",
        surpriseScore = score,
        headline = "Busy Watch Month",
        subtitle =
            "Logged ${recentHours.roundToInt()}h over the last 30 days — " +
                "$formattedMult your 6-month average (${avgPriorMonthHours.roundToInt()}h/mo)",
        metricLabel = "$formattedMult usual pace",
    )
}

/** Evergreen rolling detector: 30d movie vs. show share swing >= 25pp compared to 12m baseline (>= 8 plays in 30d). */
internal fun detectMovieVsShowMoodPhase(
    plays30d: List<PersonalPatternPlayRow>,
    plays12m: List<PersonalPatternPlayRow>,
): WrappedPatternCandidate? {
    var recentCount = 0
    var recentMovieSec = 0L
    var recentShowSec = 0L
    for (play in plays30d) {
        val sec = sanitizedWatchedDurationSec(play.watchedDurationSec, play.durationMs)
        when {
            play.mediaType.equals("movie", ignoreCase = true) -> {
                recentCount++
                recentMovieSec += sec
            }
            play.mediaType.equals("episode", ignoreCase = true) -> {
                recentCount++
                recentShowSec += sec
            }
        }
    }
    val recentTotalSec = recentMovieSec + recentShowSec
    if (recentCount < MOOD_PHASE_MIN_PLAYS_30D || recentTotalSec <= 0L) return null

    var baseMovieSec = 0L
    var baseShowSec = 0L
    for (play in plays12m) {
        val sec = sanitizedWatchedDurationSec(play.watchedDurationSec, play.durationMs)
        when {
            play.mediaType.equals("movie", ignoreCase = true) -> baseMovieSec += sec
            play.mediaType.equals("episode", ignoreCase = true) -> baseShowSec += sec
        }
    }
    val baseTotalSec = baseMovieSec + baseShowSec
    if (baseTotalSec <= 0L) return null

    val recentMovieShare = recentMovieSec.toDouble() / recentTotalSec.toDouble()
    val baseMovieShare = baseMovieSec.toDouble() / baseTotalSec.toDouble()
    val movieSwing = recentMovieShare - baseMovieShare
    if (abs(movieSwing) < MOOD_PHASE_MIN_SWING) return null

    val swingPts = (abs(movieSwing) * PERCENT_SCALE).roundToInt()
    val score =
        (MOOD_PHASE_BASE_SCORE + (abs(movieSwing) - MOOD_PHASE_MIN_SWING) * MOOD_PHASE_SWING_BONUS)
            .coerceAtMost(MOOD_PHASE_MAX_SCORE)
    return if (movieSwing > 0.0) {
        val moviePct = (recentMovieShare * PERCENT_SCALE).roundToInt()
        WrappedPatternCandidate(
            id = "evergreen_mood_phase:movies",
            kind = "evergreen_mood_phase",
            family = PatternFamily.HABITS,
            eyebrow = "Mood Shift",
            surpriseScore = score,
            headline = "Movie Mood Phase",
            subtitle = "Movies made up $moviePct% of your watch time over the last 30 days (+${swingPts}pp vs your yearly baseline)",
            metricLabel = "+${swingPts}pp movies",
        )
    } else {
        val showPct = ((1.0 - recentMovieShare) * PERCENT_SCALE).roundToInt()
        WrappedPatternCandidate(
            id = "evergreen_mood_phase:shows",
            kind = "evergreen_mood_phase",
            family = PatternFamily.HABITS,
            eyebrow = "Mood Shift",
            surpriseScore = score,
            headline = "Series Binge Phase",
            subtitle = "TV episodes made up $showPct% of your watch time over the last 30 days (+${swingPts}pp vs your yearly baseline)",
            metricLabel = "+${swingPts}pp series",
        )
    }
}

/** Evergreen rolling detector: last 90d top genre vs. prior 9m top genre via enriched metadata (>= 4 titles in 90d). */
internal fun detectRecentGenreShift(
    orderedPlays: List<PersonalPatternPlayRow>,
    today: LocalDate,
    zone: ZoneId,
    enrichedMetadata: Map<MediaItemKey, EnrichedMediaMetadata>,
    watchedThresholdPercent: Int,
): WrappedPatternCandidate? {
    if (enrichedMetadata.isEmpty() || orderedPlays.isEmpty()) return null
    val recent90dStartMs = today.minusDays(RECENT_GENRE_SHIFT_RECENT_DAYS - 1L).atStartOfDay(zone).toInstant().toEpochMilli()
    val yearStartMs = today.minusMonths(RECENT_GENRE_SHIFT_TOTAL_MONTHS).atStartOfDay(zone).toInstant().toEpochMilli()

    val recentPlays = orderedPlays.filter { it.stoppedAtMs >= recent90dStartMs }
    val priorPlays = orderedPlays.filter { it.stoppedAtMs in yearStartMs until recent90dStartMs }
    if (recentPlays.isEmpty() || priorPlays.isEmpty()) return null

    val recentTop = topGenreForPlays(recentPlays, enrichedMetadata, watchedThresholdPercent) ?: return null
    val priorTop = topGenreForPlays(priorPlays, enrichedMetadata, watchedThresholdPercent) ?: return null
    if (recentTop.genreKey == priorTop.genreKey) return null

    val score =
        (RECENT_GENRE_SHIFT_BASE_SCORE + (recentTop.titleCount - RECENT_GENRE_SHIFT_MIN_TITLES) * RECENT_GENRE_SHIFT_TITLE_BONUS)
            .coerceAtMost(RECENT_GENRE_SHIFT_MAX_SCORE)
    return WrappedPatternCandidate(
        id = "evergreen_genre_shift:${priorTop.genreKey}_to_${recentTop.genreKey}",
        kind = "evergreen_genre_shift",
        family = PatternFamily.LIBRARY_ERA,
        eyebrow = "Mood Shift",
        surpriseScore = score,
        headline = "Genre Shift: ${recentTop.displayName}",
        subtitle =
            "Shifted from ${priorTop.displayName} earlier this year to ${recentTop.displayName} " +
                "(${recentTop.titleCount} titles in the last 90 days)",
        metricLabel = "${priorTop.displayName} → ${recentTop.displayName}",
        mediaRef = recentTop.representative.toMediaRef(),
        dedupeKey = "genre:${recentTop.genreKey}",
    )
}

private data class TopGenreWindowResult(
    val genreKey: String,
    val displayName: String,
    val titleCount: Int,
    val representative: CompletedTitleAggregate,
)

private fun topGenreForPlays(
    plays: List<PersonalPatternPlayRow>,
    enrichedMetadata: Map<MediaItemKey, EnrichedMediaMetadata>,
    watchedThresholdPercent: Int,
): TopGenreWindowResult? {
    val movies =
        aggregateCompletedTitles(
            plays.filter { it.mediaType.equals("movie", ignoreCase = true) },
            isMovie = true,
            watchedThresholdPercent = watchedThresholdPercent,
        )
    val shows =
        aggregateCompletedTitles(
            plays.filter { it.mediaType.equals("episode", ignoreCase = true) },
            isMovie = false,
            watchedThresholdPercent = watchedThresholdPercent,
        )
    val allTitles = movies + shows
    if (allTitles.size < RECENT_GENRE_SHIFT_MIN_TITLES) return null

    val byGenre = LinkedHashMap<String, Pair<String, MutableList<CompletedTitleAggregate>>>()
    for (title in allTitles) {
        val meta = resolveTitleEnrichedMetadata(title, enrichedMetadata) ?: continue
        val seen = HashSet<String>()
        for (raw in meta.genres) {
            val display = raw.trim()
            if (display.isEmpty()) continue
            val key = display.lowercase()
            if (!seen.add(key)) continue
            byGenre.getOrPut(key) { display to ArrayList() }.second += title
        }
    }
    val top =
        byGenre.entries
            .filter { it.value.second.size >= RECENT_GENRE_SHIFT_MIN_TITLES }
            .maxWithOrNull(
                compareBy<Map.Entry<String, Pair<String, MutableList<CompletedTitleAggregate>>>> { it.value.second.size }
                    .thenBy { entry -> entry.value.second.sumOf { it.totalWatchDurationSec } }
                    .thenByDescending { it.key },
            ) ?: return null

    val (display, titles) = top.value
    val rep =
        titles.maxWith(
            compareBy<CompletedTitleAggregate> { it.totalWatchDurationSec }
                .thenByDescending { it.title.lowercase() },
        )
    return TopGenreWindowResult(
        genreKey = top.key,
        displayName = display,
        titleCount = titles.size,
        representative = rep,
    )
}
