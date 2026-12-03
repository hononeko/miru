package app.hononeko.miru.analytics.patterns

import app.hononeko.miru.analytics.rollup.MILLIS_PER_UTC_DAY
import app.hononeko.miru.analytics.rollup.normalizeMovieKey
import app.hononeko.miru.analytics.rollup.normalizeShowTitle
import app.hononeko.miru.analytics.rollup.rollupUtcDay
import app.hononeko.miru.persistence.model.MovieImportDayBucket
import app.hononeko.miru.persistence.model.PersonalPatternPlayRow
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.util.Locale
import kotlin.math.roundToInt

private const val MILLIS_PER_SECOND = 1_000L
private const val MILLIS_PER_HOUR = 3_600_000L
private const val SECONDS_PER_MINUTE = 60L
private const val SECONDS_PER_HOUR = 3_600L
private const val HOURS_PER_DAY = 24L

private const val INSTANT_WATCH_MAX_DAYS = 14L
private const val INSTANT_WATCH_MAX_MS = INSTANT_WATCH_MAX_DAYS * MILLIS_PER_UTC_DAY
private const val INSTANT_WATCH_FAST_HOURS = 24L
private const val INSTANT_WATCH_FAST_SCORE = 81.0
private const val INSTANT_WATCH_STD_SCORE = 72.0

private const val MARATHON_MIN_MOVIES = 2
private const val MARATHON_BASE_SCORE = 68.0
private const val MARATHON_EXTRA_MOVIE_BONUS = 5.0
private const val MARATHON_MAX_SCORE = 84.0

private const val SPEEDRUN_MIN_EPISODES = 6
private const val SPEEDRUN_MAX_WINDOW_HOURS = 72L
private const val SPEEDRUN_MAX_WINDOW_MS = SPEEDRUN_MAX_WINDOW_HOURS * MILLIS_PER_HOUR
private const val SPEEDRUN_MIN_REAL_WATCH_RATIO = 0.70
private const val SPEEDRUN_BASE_SCORE = 74.0
private const val SPEEDRUN_EPISODE_BONUS = 1.5
private const val SPEEDRUN_MAX_SCORE = 85.0

private const val LONGEST_UNBROKEN_MAX_PAUSE_RATIO = 0.05
private const val LONGEST_UNBROKEN_BASE_SCORE = 54.0
private const val LONGEST_UNBROKEN_HOURS_BONUS = 3.0
private const val LONGEST_UNBROKEN_MAX_SCORE = 64.0

private const val MULTI_SITTING_MIN_NIGHTS = 3
private const val MULTI_SITTING_BASE_SCORE = 70.0
private const val MULTI_SITTING_NIGHT_BONUS = 3.0
private const val MULTI_SITTING_MAX_SCORE = 79.0

private const val DRY_SPELL_MIN_DAYS = 14L
private const val DRY_SPELL_BASE_SCORE = 71.0
private const val DRY_SPELL_WEEK_BONUS = 1.5
private const val DRY_SPELL_MAX_SCORE = 80.0

private const val STREAK_MIN_DAYS = 10
private const val STREAK_BASE_SCORE = 72.0
private const val STREAK_EXTRA_DAY_BONUS = 0.5
private const val STREAK_MAX_SCORE = 82.0

private const val NIGHT_OWL_MAX_HOUR = 4
private const val NIGHT_OWL_BASE_SCORE = 67.0
private const val NIGHT_OWL_HOUR_BONUS = 1.5
private const val NIGHT_OWL_MAX_SCORE = 74.0

private const val CLOCKWORK_SLOT_HOURS = 3
private const val CLOCKWORK_TOTAL_SLOTS = 56.0
private const val CLOCKWORK_MIN_STARTS = 12
private const val CLOCKWORK_MIN_MULTIPLIER = 2.5
private const val CLOCKWORK_BASE_SCORE = 72.0
private const val CLOCKWORK_MULTIPLIER_BONUS = 3.0
private const val CLOCKWORK_MAX_SCORE = 82.0

private const val DUST_COLLECTOR_MIN_DAYS = 365L
private const val DUST_COLLECTOR_MIN_MS = DUST_COLLECTOR_MIN_DAYS * MILLIS_PER_UTC_DAY
private const val DAYS_PER_MONTH_APPROX = 30.4375
private const val DUST_COLLECTOR_BASE_SCORE = 58.0
private const val DUST_COLLECTOR_YEAR_BONUS = 2.5
private const val DUST_COLLECTOR_MAX_SCORE = 68.0

private const val MIN_VALID_RELEASE_YEAR = 1900
private const val FAVORITE_DECADE_MIN_MOVIES = 3
private const val DECADE_SIZE = 10
private const val FAVORITE_DECADE_SCORE = 56.0

private const val TIME_JUMP_MIN_SPAN_YEARS = 40
private const val TIME_JUMP_BASE_SCORE = 56.0
private const val TIME_JUMP_DECADE_BONUS = 2.0
private const val TIME_JUMP_MAX_SCORE = 66.0

private const val BYTES_PER_GB = 1_000_000_000.0
private const val GB_PER_TB = 1_000.0
private const val BITS_PER_BYTE = 8.0
private const val KB_TO_BITS = 1_000.0
private const val FILE_RATIO_CAP = 1.5
private const val DATA_STREAMED_MIN_GB = 1.0
private const val DATA_STREAMED_BASE_SCORE = 55.0
private const val DATA_STREAMED_PER_100GB_BONUS = 1.5
private const val DATA_STREAMED_MAX_SCORE = 65.0

private const val YEAR_BOOKENDS_SCORE = 25.0

private val LOCAL_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)
private val SHORT_DATE_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("MMM d", Locale.US)

private fun isBulkImported(
    play: PersonalPatternPlayRow,
    addedAtMs: Long,
    bulkImportedDays: Set<MovieImportDayBucket>,
): Boolean {
    val sectionKey = play.cachedSectionKey?.takeIf { it.isNotBlank() } ?: return false
    return MovieImportDayBucket(play.serverId, sectionKey, rollupUtcDay(addedAtMs)) in bulkImportedDays
}

/** Tier 2 detector: Completed movie played soonest after being added to the library (bulk-import guarded). */
object InstantWatchDetector : WrappedPatternDetector {
    override fun detect(ctx: WrappedPatternContext): List<WrappedPatternCandidate> {
        var bestMovie: CompletedTitleAggregate? = null
        var bestDeltaMs = Long.MAX_VALUE
        for (movie in ctx.completedMovies) {
            for (play in movie.plays) {
                val addedAtMs = play.addedAtMs ?: continue
                val deltaMs = play.startedAtMs - addedAtMs
                if (deltaMs !in 0L..INSTANT_WATCH_MAX_MS) continue
                if (isBulkImported(play, addedAtMs, ctx.bulkImportedDays)) continue
                val isEarlierTie = deltaMs == bestDeltaMs && bestMovie != null && movie.title.lowercase() < bestMovie.title.lowercase()
                if (deltaMs < bestDeltaMs || isEarlierTie) {
                    bestDeltaMs = deltaMs
                    bestMovie = movie
                }
            }
        }
        val winner = bestMovie ?: return emptyList()
        val deltaHours = bestDeltaMs / MILLIS_PER_HOUR
        val deltaMin = (bestDeltaMs / (MILLIS_PER_SECOND * SECONDS_PER_MINUTE)).coerceAtLeast(1L)
        val deltaShort =
            when {
                deltaHours < 1L -> "${deltaMin}m"
                deltaHours < HOURS_PER_DAY -> "${deltaHours}h"
                else -> "${deltaHours / HOURS_PER_DAY}d"
            }
        val deltaLabel = "$deltaShort after arrival"
        val score = if (deltaHours <= INSTANT_WATCH_FAST_HOURS) INSTANT_WATCH_FAST_SCORE else INSTANT_WATCH_STD_SCORE
        return listOf(
            WrappedPatternCandidate(
                id = "instant_watch:${winner.mediaKey}",
                kind = "instant_watch",
                family = PatternFamily.HABITS,
                eyebrow = "Instant Watch",
                surpriseScore = score,
                headline = "Instant Watch: ${winner.title}",
                subtitle = "Started ${winner.title} $deltaShort after arrival",
                metricLabel = deltaLabel,
                mediaRef = winner.toMediaRef(),
                dedupeKey = "movie:${winner.mediaKey}",
            ),
        )
    }
}

/** Tier 2 detector: Most distinct completed movies finished within any rolling 24-hour window. */
object MovieMarathonDetector : WrappedPatternDetector {
    override fun detect(ctx: WrappedPatternContext): List<WrappedPatternCandidate> {
        val completedKeys = ctx.completedMovies.mapTo(HashSet()) { it.mediaKey }
        val watchedPlays =
            ctx.moviePlays.filter { it.isWatched && normalizeMovieKey(it.title, it.year) in completedKeys }
        if (watchedPlays.size < MARATHON_MIN_MOVIES) return emptyList()

        var bestCount = 0
        var bestWatchSec = 0L
        var bestTitles: List<String> = emptyList()
        var bestFirst: PersonalPatternPlayRow? = null
        var left = 0
        for (right in watchedPlays.indices) {
            val endMs = watchedPlays[right].stoppedAtMs
            while (left < right && endMs - watchedPlays[left].stoppedAtMs > MILLIS_PER_UTC_DAY) {
                left++
            }
            val distinct = LinkedHashMap<String, PersonalPatternPlayRow>()
            for (idx in left..right) {
                val p = watchedPlays[idx]
                distinct.putIfAbsent(normalizeMovieKey(p.title, p.year), p)
            }
            if (distinct.size < MARATHON_MIN_MOVIES) continue
            val totalWatchSec = distinct.values.sumOf { sanitizedWatchedDurationSec(it.watchedDurationSec, it.durationMs) }
            if (distinct.size > bestCount || (distinct.size == bestCount && totalWatchSec > bestWatchSec)) {
                bestCount = distinct.size
                bestWatchSec = totalWatchSec
                bestTitles = distinct.values.map { it.title }
                bestFirst = distinct.values.first()
            }
        }
        if (bestCount < MARATHON_MIN_MOVIES) return emptyList()
        val hours = (bestWatchSec.toDouble() / SECONDS_PER_HOUR).roundToInt().coerceAtLeast(1)
        val score = (MARATHON_BASE_SCORE + (bestCount - MARATHON_MIN_MOVIES) * MARATHON_EXTRA_MOVIE_BONUS).coerceAtMost(MARATHON_MAX_SCORE)
        return listOf(
            WrappedPatternCandidate(
                id = "movie_marathon:$bestCount",
                kind = "movie_marathon",
                family = PatternFamily.HABITS,
                eyebrow = "Marathon",
                surpriseScore = score,
                headline = "$bestCount-Movie Marathon",
                subtitle = "Watched ${bestTitles.take(3).joinToString(", ")} within 24 hours",
                metricLabel = "$bestCount movies • ${hours}h",
                mediaRef = bestFirst?.toMediaRef(),
            ),
        )
    }
}

private data class SpeedrunMatch(
    val showKey: String,
    val showTitle: String,
    val seasonNumber: Int,
    val episodeCount: Int,
    val spanHours: Long,
    val representative: PersonalPatternPlayRow,
)

/** Tier 2 detector: >= 6 distinct episodes of one season completed in <= 72h with >= 70% real watch time. */
object SeasonSpeedrunDetector : WrappedPatternDetector {
    override fun detect(ctx: WrappedPatternContext): List<WrappedPatternCandidate> {
        val grouped = LinkedHashMap<Pair<String, Int>, MutableList<PersonalPatternPlayRow>>()
        for (play in ctx.episodePlays) {
            val season = play.parentIndex ?: continue
            val ep = play.mediaIndex ?: continue
            if (season <= 0 || ep <= 0) continue
            val showKey = normalizeShowTitle(play.grandparentTitle, play.title).lowercase()
            grouped.getOrPut(showKey to season) { ArrayList() } += play
        }
        var best: SpeedrunMatch? = null
        for ((key, plays) in grouped) {
            if (plays.size < SPEEDRUN_MIN_EPISODES) continue
            var left = 0
            for (right in plays.indices) {
                val endMs = plays[right].stoppedAtMs
                while (left < right && endMs - plays[left].stoppedAtMs > SPEEDRUN_MAX_WINDOW_MS) {
                    left++
                }
                val byEp = LinkedHashMap<Int, MutableList<PersonalPatternPlayRow>>()
                for (i in left..right) {
                    val p = plays[i]
                    val epNum = p.mediaIndex ?: continue
                    byEp.getOrPut(epNum) { ArrayList() } += p
                }
                if (byEp.size < SPEEDRUN_MIN_EPISODES) continue
                val totalWatchedMs =
                    byEp.values.flatten().sumOf { sanitizedWatchedDurationSec(it.watchedDurationSec, it.durationMs) * MILLIS_PER_SECOND }
                val totalDurationMs = byEp.values.sumOf { epPlays -> epPlays.maxOfOrNull { it.durationMs } ?: 0L }
                if (totalDurationMs > 0L && totalWatchedMs.toDouble() / totalDurationMs.toDouble() < SPEEDRUN_MIN_REAL_WATCH_RATIO) {
                    continue
                }
                val spanHours = ((endMs - plays[left].startedAtMs).coerceAtLeast(MILLIS_PER_HOUR) / MILLIS_PER_HOUR).coerceAtLeast(1L)
                val rep = plays[right]
                val candidate =
                    SpeedrunMatch(
                        showKey = key.first,
                        showTitle = normalizeShowTitle(rep.grandparentTitle, rep.title),
                        seasonNumber = key.second,
                        episodeCount = byEp.size,
                        spanHours = spanHours,
                        representative = rep,
                    )
                val isFasterTie = best != null && candidate.episodeCount == best.episodeCount && candidate.spanHours < best.spanHours
                if (best == null || candidate.episodeCount > best.episodeCount || isFasterTie) {
                    best = candidate
                }
            }
        }
        val winner = best ?: return emptyList()
        val score =
            (SPEEDRUN_BASE_SCORE + (winner.episodeCount - SPEEDRUN_MIN_EPISODES) * SPEEDRUN_EPISODE_BONUS)
                .coerceAtMost(SPEEDRUN_MAX_SCORE)
        return listOf(
            WrappedPatternCandidate(
                id = "season_speedrun:${winner.showKey}:s${winner.seasonNumber}",
                kind = "season_speedrun",
                family = PatternFamily.HABITS,
                eyebrow = "Speedrun",
                surpriseScore = score,
                headline = "Season Speedrun: ${winner.showTitle}",
                subtitle = "Tore through ${winner.episodeCount} episodes of Season ${winner.seasonNumber} in ${winner.spanHours}h",
                metricLabel = "${winner.episodeCount} eps in ${winner.spanHours}h",
                mediaRef = winner.representative.toMediaRef(),
                dedupeKey = "show:${winner.showKey}",
            ),
        )
    }
}

/** Tier 3 detector: Longest single-sitting completed movie with <= 5% pause ratio. */
object LongestUnbrokenDetector : WrappedPatternDetector {
    override fun detect(ctx: WrappedPatternContext): List<WrappedPatternCandidate> {
        val best =
            ctx.completedMovies
                .filter { movie ->
                    val pauseRatio =
                        if (movie.totalPauseDurationSec <= 0L) {
                            0.0
                        } else if (movie.totalWatchDurationSec > 0L) {
                            movie.totalPauseDurationSec.toDouble() / movie.totalWatchDurationSec.toDouble()
                        } else {
                            1.0
                        }
                    movie.plays.size == 1 && pauseRatio <= LONGEST_UNBROKEN_MAX_PAUSE_RATIO
                }.maxWithOrNull(
                    compareBy<CompletedTitleAggregate> { effectiveRuntimeSec(it) }
                        .thenBy { it.totalWatchDurationSec }
                        .thenByDescending { it.title.lowercase() },
                ) ?: return emptyList()

        val runtimeSec = effectiveRuntimeSec(best)
        val hours = runtimeSec / SECONDS_PER_HOUR
        val mins = (runtimeSec % SECONDS_PER_HOUR) / SECONDS_PER_MINUTE
        val extraHours = (runtimeSec.toDouble() / SECONDS_PER_HOUR - 1.5).coerceAtLeast(0.0)
        val score = (LONGEST_UNBROKEN_BASE_SCORE + extraHours * LONGEST_UNBROKEN_HOURS_BONUS).coerceAtMost(LONGEST_UNBROKEN_MAX_SCORE)
        return listOf(
            WrappedPatternCandidate(
                id = "longest_unbroken:${best.mediaKey}",
                kind = "longest_unbroken",
                family = PatternFamily.HABITS,
                eyebrow = "Unbroken Watch",
                surpriseScore = score,
                headline = "Longest Unbroken Watch",
                subtitle = "Sat through ${best.title} in one continuous sitting without pausing",
                metricLabel = "${hours}h ${mins}m",
                mediaRef = best.toMediaRef(),
                dedupeKey = "movie:${best.mediaKey}",
            ),
        )
    }

    private fun effectiveRuntimeSec(movie: CompletedTitleAggregate): Long =
        if (movie.maxDurationMs > 0L) movie.maxDurationMs / MILLIS_PER_SECOND else movie.totalWatchDurationSec
}

/** Tier 2 detector: Completed movie (`E == 1`) finished across >= 3 separate nights/dates. */
object MultiSittingEpicDetector : WrappedPatternDetector {
    override fun detect(ctx: WrappedPatternContext): List<WrappedPatternCandidate> {
        val zone = ctx.effectiveZone
        val best =
            ctx.completedMovies
                .filter { it.effectiveCompletions == 1L }
                .mapNotNull { movie ->
                    val distinctDates =
                        movie.plays
                            .mapTo(HashSet()) { Instant.ofEpochMilli(it.stoppedAtMs).atZone(zone).toLocalDate() }
                    if (distinctDates.size < MULTI_SITTING_MIN_NIGHTS) null else movie to distinctDates.size
                }.maxWithOrNull(
                    compareBy<Pair<CompletedTitleAggregate, Int>> { it.second }
                        .thenBy { it.first.totalWatchDurationSec }
                        .thenByDescending { it.first.title.lowercase() },
                ) ?: return emptyList()

        val (movie, nights) = best
        val score =
            (MULTI_SITTING_BASE_SCORE + (nights - MULTI_SITTING_MIN_NIGHTS) * MULTI_SITTING_NIGHT_BONUS)
                .coerceAtMost(MULTI_SITTING_MAX_SCORE)
        return listOf(
            WrappedPatternCandidate(
                id = "multi_sitting_epic:${movie.mediaKey}",
                kind = "multi_sitting_epic",
                family = PatternFamily.HABITS,
                eyebrow = "Multi-Sitting",
                surpriseScore = score,
                headline = "Multi-Sitting Epic: ${movie.title}",
                subtitle = "Finished ${movie.title} across $nights separate sittings",
                metricLabel = "$nights sittings",
                mediaRef = movie.toMediaRef(),
                dedupeKey = "movie:${movie.mediaKey}",
            ),
        )
    }
}

/** Tier 2 detector: Dry Spell Comeback (>= 14d gap naming comeback title) and Longest Streak (>= 10 consecutive days). */
object StreakAndDrySpellDetector : WrappedPatternDetector {
    override fun detect(ctx: WrappedPatternContext): List<WrappedPatternCandidate> {
        val zone = ctx.effectiveZone
        val firstPlayByDate = LinkedHashMap<LocalDate, PersonalPatternPlayRow>()
        for (play in ctx.watchedMediaPlays) {
            val date = Instant.ofEpochMilli(play.stoppedAtMs).atZone(zone).toLocalDate()
            firstPlayByDate.putIfAbsent(date, play)
        }
        val sortedDates = firstPlayByDate.keys.sorted()
        if (sortedDates.size < 2) return emptyList()

        val results = ArrayList<WrappedPatternCandidate>()
        detectDrySpell(sortedDates, firstPlayByDate)?.let { results += it }
        detectLongestStreak(sortedDates)?.let { results += it }
        return results
    }

    private fun detectDrySpell(
        sortedDates: List<LocalDate>,
        firstPlayByDate: Map<LocalDate, PersonalPatternPlayRow>,
    ): WrappedPatternCandidate? {
        var bestGapDays = 0L
        var comebackPlay: PersonalPatternPlayRow? = null
        for (i in 1 until sortedDates.size) {
            val gap = ChronoUnit.DAYS.between(sortedDates[i - 1], sortedDates[i]) - 1L
            if (gap >= DRY_SPELL_MIN_DAYS && gap > bestGapDays) {
                bestGapDays = gap
                comebackPlay = firstPlayByDate[sortedDates[i]]
            }
        }
        val play = comebackPlay ?: return null
        val displayTitle =
            if (play.mediaType.equals("episode", ignoreCase = true)) {
                normalizeShowTitle(play.grandparentTitle, play.title)
            } else {
                play.title
            }
        val score =
            (DRY_SPELL_BASE_SCORE + ((bestGapDays - DRY_SPELL_MIN_DAYS) / 7.0) * DRY_SPELL_WEEK_BONUS)
                .coerceAtMost(DRY_SPELL_MAX_SCORE)
        return WrappedPatternCandidate(
            id = "dry_spell_comeback:$bestGapDays",
            kind = "dry_spell_comeback",
            family = PatternFamily.HABITS,
            eyebrow = "Comeback",
            surpriseScore = score,
            headline = "Dry Spell Comeback",
            subtitle = "Broke a $bestGapDays-day watch break with $displayTitle",
            metricLabel = "$bestGapDays-day gap",
            mediaRef = play.toMediaRef(),
        )
    }

    private fun detectLongestStreak(sortedDates: List<LocalDate>): WrappedPatternCandidate? {
        var current = 1
        var longest = 1
        var streakEnd = sortedDates.first()
        for (i in 1 until sortedDates.size) {
            if (ChronoUnit.DAYS.between(sortedDates[i - 1], sortedDates[i]) == 1L) {
                current++
                if (current > longest) {
                    longest = current
                    streakEnd = sortedDates[i]
                }
            } else {
                current = 1
            }
        }
        if (longest < STREAK_MIN_DAYS) return null
        val streakStart = streakEnd.minusDays((longest - 1).toLong())
        val score =
            (STREAK_BASE_SCORE + (longest - STREAK_MIN_DAYS) * STREAK_EXTRA_DAY_BONUS)
                .coerceAtMost(STREAK_MAX_SCORE)
        return WrappedPatternCandidate(
            id = "longest_streak:$longest",
            kind = "longest_streak",
            family = PatternFamily.HABITS,
            eyebrow = "Watch Streak",
            surpriseScore = score,
            headline = "$longest-Day Watch Streak",
            subtitle = "Watched every day from ${streakStart.format(SHORT_DATE_FORMATTER)} to ${streakEnd.format(SHORT_DATE_FORMATTER)}",
            metricLabel = "$longest days straight",
        )
    }
}

/** Tier 2 TZ-gated detector: Latest completed watch finishing between 00:00 and 04:00 local time. */
object NightOwlDetector : WrappedPatternDetector {
    override fun detect(ctx: WrappedPatternContext): List<WrappedPatternCandidate> {
        val zone = ctx.timeZone ?: return emptyList()
        var bestPlay: PersonalPatternPlayRow? = null
        var bestSecondOfDay = -1
        var bestFormattedTime = ""
        for (play in ctx.watchedMediaPlays) {
            if (!play.isWatched) continue
            val localTime = Instant.ofEpochMilli(play.stoppedAtMs).atZone(zone).toLocalTime()
            val isNightOwl =
                localTime.hour < NIGHT_OWL_MAX_HOUR ||
                    (localTime.hour == NIGHT_OWL_MAX_HOUR && localTime.minute == 0 && localTime.second == 0 && localTime.nano == 0)
            if (!isNightOwl) continue
            val secondOfDay = localTime.toSecondOfDay()
            if (bestPlay == null || secondOfDay > bestSecondOfDay) {
                bestPlay = play
                bestSecondOfDay = secondOfDay
                bestFormattedTime = localTime.format(LOCAL_TIME_FORMATTER)
            }
        }
        val winner = bestPlay ?: return emptyList()
        val displayTitle =
            if (winner.mediaType.equals("episode", ignoreCase = true)) {
                normalizeShowTitle(winner.grandparentTitle, winner.title)
            } else {
                winner.title
            }
        val score =
            (NIGHT_OWL_BASE_SCORE + (bestSecondOfDay.toDouble() / SECONDS_PER_HOUR) * NIGHT_OWL_HOUR_BONUS)
                .coerceAtMost(NIGHT_OWL_MAX_SCORE)
        return listOf(
            WrappedPatternCandidate(
                id = "night_owl:${winner.ratingKey}",
                kind = "night_owl",
                family = PatternFamily.HABITS,
                eyebrow = "Night Owl",
                surpriseScore = score,
                headline = "Night Owl: $bestFormattedTime",
                subtitle = "Finished $displayTitle at $bestFormattedTime local time",
                metricLabel = bestFormattedTime,
                mediaRef = winner.toMediaRef(),
            ),
        )
    }
}

/** Tier 2 TZ-gated detector: Dominant `(dayOfWeek, 3h)` viewing slot with >= 12 starts and >= 2.5x baseline. */
object ClockworkSlotDetector : WrappedPatternDetector {
    override fun detect(ctx: WrappedPatternContext): List<WrappedPatternCandidate> {
        val zone = ctx.timeZone ?: return emptyList()
        val watchedPlays = ctx.watchedMediaPlays
        if (watchedPlays.size < CLOCKWORK_MIN_STARTS) return emptyList()

        val counts = HashMap<Pair<DayOfWeek, Int>, Int>()
        for (play in watchedPlays) {
            val zdt = Instant.ofEpochMilli(play.startedAtMs).atZone(zone)
            val block = (zdt.hour / CLOCKWORK_SLOT_HOURS) * CLOCKWORK_SLOT_HOURS
            val key = zdt.dayOfWeek to block
            counts[key] = (counts[key] ?: 0) + 1
        }
        val top =
            counts.entries.maxWithOrNull(
                compareBy<Map.Entry<Pair<DayOfWeek, Int>, Int>> { it.value }
                    .thenByDescending { it.key.first.value }
                    .thenByDescending { it.key.second },
            ) ?: return emptyList()

        val baseline = watchedPlays.size.toDouble() / CLOCKWORK_TOTAL_SLOTS
        val multiplier = if (baseline > 0.0) top.value.toDouble() / baseline else 0.0
        if (top.value < CLOCKWORK_MIN_STARTS || multiplier < CLOCKWORK_MIN_MULTIPLIER) return emptyList()

        val (dayOfWeek, startHour) = top.key
        val endHour = (startHour + CLOCKWORK_SLOT_HOURS) % HOURS_PER_DAY.toInt()
        val dayName = dayOfWeek.getDisplayName(TextStyle.FULL, Locale.US)
        val slotLabel = "%s %02d:00–%02d:00".format(Locale.US, dayName, startHour, endHour)
        val score =
            (CLOCKWORK_BASE_SCORE + (multiplier - CLOCKWORK_MIN_MULTIPLIER) * CLOCKWORK_MULTIPLIER_BONUS)
                .coerceAtMost(CLOCKWORK_MAX_SCORE)
        return listOf(
            WrappedPatternCandidate(
                id = "clockwork_slot:${dayOfWeek.name.lowercase()}_$startHour",
                kind = "clockwork_slot",
                family = PatternFamily.HABITS,
                eyebrow = "Viewing Ritual",
                surpriseScore = score,
                headline = "Like Clockwork",
                subtitle = "$slotLabel was your prime ritual slot (${top.value} starts, ${"%.1f".format(Locale.US, multiplier)}× average)",
                metricLabel = slotLabel,
            ),
        )
    }
}

/** Tier 3 detector: Completed movie that sat >= 12 months in the library before being played (bulk-import guarded). */
object DustCollectorDetector : WrappedPatternDetector {
    override fun detect(ctx: WrappedPatternContext): List<WrappedPatternCandidate> {
        var bestMovie: CompletedTitleAggregate? = null
        var bestWaitMs = 0L
        for (movie in ctx.completedMovies) {
            val earliest = movie.plays.first()
            val addedAtMs = earliest.addedAtMs ?: continue
            val waitMs = earliest.startedAtMs - addedAtMs
            if (waitMs < DUST_COLLECTOR_MIN_MS) continue
            if (isBulkImported(earliest, addedAtMs, ctx.bulkImportedDays)) continue
            val isEarlierTie = waitMs == bestWaitMs && bestMovie != null && movie.title.lowercase() < bestMovie.title.lowercase()
            if (waitMs > bestWaitMs || isEarlierTie) {
                bestWaitMs = waitMs
                bestMovie = movie
            }
        }
        val winner = bestMovie ?: return emptyList()
        val waitDays = bestWaitMs / MILLIS_PER_UTC_DAY
        val waitMonths = (waitDays / DAYS_PER_MONTH_APPROX).roundToInt()
        val waitYears = waitMonths / 12
        val label = if (waitYears >= 2) "$waitYears years in library" else "$waitMonths months in library"
        val score =
            (DUST_COLLECTOR_BASE_SCORE + (waitYears - 1).coerceAtLeast(0) * DUST_COLLECTOR_YEAR_BONUS)
                .coerceAtMost(DUST_COLLECTOR_MAX_SCORE)
        return listOf(
            WrappedPatternCandidate(
                id = "dust_collector:${winner.mediaKey}",
                kind = "dust_collector",
                family = PatternFamily.LIBRARY_ERA,
                eyebrow = "Backlog Cleared",
                surpriseScore = score,
                headline = "Finally Off the Shelf: ${winner.title}",
                subtitle = "Waited $label before you pressed play",
                metricLabel = label,
                mediaRef = winner.toMediaRef(),
                dedupeKey = "movie:${winner.mediaKey}",
            ),
        )
    }
}

/** Tier 3 detector: Dominant release decade across completed movies (`1900 <= year <= wrappedYear + 1`). */
object FavoriteDecadeDetector : WrappedPatternDetector {
    override fun detect(ctx: WrappedPatternContext): List<WrappedPatternCandidate> {
        val maxValidYear = ctx.year + 1
        val dated = ctx.completedMovies.filter { it.year != null && it.year in MIN_VALID_RELEASE_YEAR..maxValidYear }
        if (dated.size < FAVORITE_DECADE_MIN_MOVIES) return emptyList()
        val sortedDecades =
            dated
                .groupBy { (checkNotNull(it.year) / DECADE_SIZE) * DECADE_SIZE }
                .entries
                .sortedWith(
                    compareByDescending<Map.Entry<Int, List<CompletedTitleAggregate>>> { it.value.size }
                        .thenByDescending { entry -> entry.value.sumOf { it.totalWatchDurationSec } }
                        .thenByDescending { it.key },
                )
        val winner = sortedDecades.firstOrNull() ?: return emptyList()
        val winnerCount = winner.value.size
        if (winnerCount < FAVORITE_DECADE_MIN_MOVIES) return emptyList()
        val secondCount = sortedDecades.getOrNull(1)?.value?.size
        if (secondCount != null && winnerCount <= secondCount) return emptyList()

        val decadeLabel = "${winner.key}s"
        val movieNoun = if (winnerCount == 1) "movie" else "movies"
        return listOf(
            WrappedPatternCandidate(
                id = "favorite_decade:${winner.key}",
                kind = "favorite_decade",
                family = PatternFamily.LIBRARY_ERA,
                eyebrow = "Cinema Era",
                surpriseScore = FAVORITE_DECADE_SCORE,
                headline = "$decadeLabel Cinema Fan",
                subtitle = "$winnerCount of your ${dated.size} dated movies came from the $decadeLabel",
                metricLabel = "$decadeLabel • $winnerCount $movieNoun",
            ),
        )
    }
}

/** Tier 3 detector: >= 40-year release span between oldest and newest completed movies (`1900 <= year <= wrappedYear + 1`). */
object WidestTimeJumpDetector : WrappedPatternDetector {
    override fun detect(ctx: WrappedPatternContext): List<WrappedPatternCandidate> {
        val maxValidYear = ctx.year + 1
        val dated = ctx.completedMovies.filter { it.year != null && it.year in MIN_VALID_RELEASE_YEAR..maxValidYear }
        if (dated.size < 2) return emptyList()
        val oldest =
            dated.minWithOrNull(
                compareBy<CompletedTitleAggregate> { checkNotNull(it.year) }.thenBy { it.title.lowercase() },
            ) ?: return emptyList()
        val newest =
            dated.maxWithOrNull(
                compareBy<CompletedTitleAggregate> { checkNotNull(it.year) }.thenByDescending { it.title.lowercase() },
            ) ?: return emptyList()
        val span = checkNotNull(newest.year) - checkNotNull(oldest.year)
        if (span < TIME_JUMP_MIN_SPAN_YEARS) return emptyList()

        val score =
            (TIME_JUMP_BASE_SCORE + ((span - TIME_JUMP_MIN_SPAN_YEARS) / DECADE_SIZE) * TIME_JUMP_DECADE_BONUS)
                .coerceAtMost(TIME_JUMP_MAX_SCORE)
        return listOf(
            WrappedPatternCandidate(
                id = "widest_time_jump:${oldest.year}_${newest.year}",
                kind = "widest_time_jump",
                family = PatternFamily.LIBRARY_ERA,
                eyebrow = "Time Jump",
                surpriseScore = score,
                headline = "$span-Year Time Jump",
                subtitle = "Spanned from ${oldest.title} (${oldest.year}) to ${newest.title} (${newest.year})",
                metricLabel = "${oldest.year} → ${newest.year}",
                mediaRef = oldest.toMediaRef(),
                dedupeKey = "movie:${oldest.mediaKey}",
            ),
        )
    }
}

/**
 * Tier 3 telemetry detector: Estimated GB/TB streamed using `bandwidth_kbps * watched_duration_sec / 8`
 * with fallback to `file_size_bytes * watch_ratio`.
 */
object DataStreamedDetector : WrappedPatternDetector {
    override fun detect(ctx: WrappedPatternContext): List<WrappedPatternCandidate> {
        var totalBytes = 0.0
        for (play in ctx.orderedPlays) {
            val watchedSec = sanitizedWatchedDurationSec(play.watchedDurationSec, play.durationMs)
            if (watchedSec <= 0L) continue
            val kbps = play.bandwidthKbps
            val fileSize = play.fileSizeBytes
            totalBytes +=
                when {
                    kbps != null && kbps > 0 -> (kbps.toDouble() * KB_TO_BITS / BITS_PER_BYTE) * watchedSec.toDouble()
                    fileSize != null && fileSize > 0L && play.durationMs > 0L -> {
                        val ratio = ((watchedSec.toDouble() * MILLIS_PER_SECOND) / play.durationMs.toDouble()).coerceIn(0.0, FILE_RATIO_CAP)
                        fileSize.toDouble() * ratio
                    }
                    else -> 0.0
                }
        }
        val totalGb = totalBytes / BYTES_PER_GB
        if (totalGb < DATA_STREAMED_MIN_GB) return emptyList()

        val formatted =
            if (totalGb >= GB_PER_TB) {
                "%.2f TB".format(Locale.US, totalGb / GB_PER_TB)
            } else {
                "%.1f GB".format(Locale.US, totalGb)
            }
        val score =
            (DATA_STREAMED_BASE_SCORE + (totalGb / 100.0) * DATA_STREAMED_PER_100GB_BONUS)
                .coerceAtMost(DATA_STREAMED_MAX_SCORE)
        return listOf(
            WrappedPatternCandidate(
                id = "data_streamed",
                kind = "data_streamed",
                family = PatternFamily.TELEMETRY,
                eyebrow = "Data Streamed",
                surpriseScore = score,
                headline = "$formatted Streamed",
                subtitle = "Estimated total media data streamed across your ${ctx.year} sessions",
                metricLabel = formatted,
            ),
        )
    }
}

/** Tier 4 fallback detector (TZ-gated): First and last completed watch of the year, surfaced only on sparse years. */
object YearBookendsDetector : WrappedPatternDetector {
    override fun detect(ctx: WrappedPatternContext): List<WrappedPatternCandidate> {
        val zone = ctx.timeZone ?: return emptyList()
        val completed = ctx.watchedMediaPlays.filter { it.isWatched }
        if (completed.size < 2) return emptyList()
        val first = completed.first()
        val last = completed.last()
        val firstTitle = resolveBookendTitle(first)
        val lastTitle = resolveBookendTitle(last)
        if (firstTitle.equals(lastTitle, ignoreCase = true)) return emptyList()

        val firstDate = Instant.ofEpochMilli(first.stoppedAtMs).atZone(zone).toLocalDate().format(SHORT_DATE_FORMATTER)
        val lastDate = Instant.ofEpochMilli(last.stoppedAtMs).atZone(zone).toLocalDate().format(SHORT_DATE_FORMATTER)
        return listOf(
            WrappedPatternCandidate(
                id = "year_bookends:${ctx.year}",
                kind = "year_bookends",
                family = PatternFamily.FALLBACK,
                eyebrow = "Year Bookends",
                surpriseScore = YEAR_BOOKENDS_SCORE,
                headline = "Year Bookends",
                subtitle = "Opened with $firstTitle ($firstDate) and closed with $lastTitle ($lastDate)",
                metricLabel = "$firstDate → $lastDate",
            ),
        )
    }

    private fun resolveBookendTitle(play: PersonalPatternPlayRow): String =
        if (play.mediaType.equals("episode", ignoreCase = true)) {
            normalizeShowTitle(play.grandparentTitle, play.title)
        } else {
            play.title
        }
}
