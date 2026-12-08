package app.hononeko.miru.analytics.rollup

import app.hononeko.miru.persistence.model.RewatchedMediaRollupCandidate
import app.hononeko.miru.persistence.model.TopMediaRollupCandidate
import app.hononeko.miru.persistence.model.TopMediaSortMetric
import app.hononeko.miru.persistence.model.TopTrackRollupCandidate
import java.time.LocalDate
import java.time.ZoneOffset
import kotlin.math.roundToLong
import kotlin.math.sqrt

const val DEFAULT_WATCHED_THRESHOLD_PERCENT = 85
const val WATCH_RATIO_BP_MAX = 10_000L
const val EFFECTIVE_COMPLETIONS_OFFSET_BP = 1_000L
const val MAX_EFFECTIVE_COMPLETIONS_DIVISOR_BP = 8_500L
const val MILLIS_PER_UTC_HOUR = 3_600_000L
const val MILLIS_PER_UTC_DAY = 86_400_000L
const val MONTHS_PER_YEAR = 12
const val BULK_IMPORT_MOVIE_DAY_THRESHOLD = 20
private const val COMPLETION_BP_SCALE = 100.0
private const val WATCH_RATIO_BP_SCALE = 10_000.0
private const val MILLIS_PER_SECOND_DOUBLE = 1_000.0
private const val MIN_WATCHED_THRESHOLD_PERCENT = 1
private const val MAX_WATCHED_THRESHOLD_PERCENT = 100
private const val BP_PER_PERCENT = 100L

fun rollupUtcHour(stoppedAtMs: Long): Long = Math.floorDiv(stoppedAtMs, MILLIS_PER_UTC_HOUR)

fun rollupUtcDay(stoppedAtMs: Long): Long = Math.floorDiv(stoppedAtMs, MILLIS_PER_UTC_DAY)

fun rollupUtcMonth(stoppedAtMs: Long): Int {
    val date = LocalDate.ofEpochDay(rollupUtcDay(stoppedAtMs))
    return date.year * MONTHS_PER_YEAR + (date.monthValue - 1)
}

fun rollupUtcYear(stoppedAtMs: Long): Int = LocalDate.ofEpochDay(rollupUtcDay(stoppedAtMs)).year

fun utcMonthStartMs(utcMonth: Int): Long {
    val year = Math.floorDiv(utcMonth, MONTHS_PER_YEAR)
    val month = Math.floorMod(utcMonth, MONTHS_PER_YEAR) + 1
    return LocalDate.of(year, month, 1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()
}

fun utcMonthEndMs(utcMonth: Int): Long = utcMonthStartMs(utcMonth + 1) - 1L

fun completionPercentToBp(completionPercent: Double): Long = (completionPercent * COMPLETION_BP_SCALE).roundToLong()

fun averageCompletionPercentFromBp(
    sumBp: Long,
    totalPlays: Long,
): Double =
    if (totalPlays <= 0L) {
        0.0
    } else {
        (sumBp.toDouble() / totalPlays).roundToLong() / COMPLETION_BP_SCALE
    }

fun watchRatioToBp(
    watchedDurationSec: Int,
    durationMs: Long,
    isWatched: Boolean,
): Long =
    when {
        durationMs > 0L && watchedDurationSec > 0 ->
            ((watchedDurationSec.toDouble() * MILLIS_PER_SECOND_DOUBLE / durationMs.toDouble()) * WATCH_RATIO_BP_SCALE)
                .roundToLong()
                .coerceIn(0L, WATCH_RATIO_BP_MAX)
        isWatched -> WATCH_RATIO_BP_MAX
        else -> 0L
    }

fun effectiveCompletionsDivisor(watchedThresholdPercent: Int = DEFAULT_WATCHED_THRESHOLD_PERCENT): Long {
    val clamped = watchedThresholdPercent.coerceIn(MIN_WATCHED_THRESHOLD_PERCENT, MAX_WATCHED_THRESHOLD_PERCENT)
    return minOf(MAX_EFFECTIVE_COMPLETIONS_DIVISOR_BP, clamped.toLong() * BP_PER_PERCENT)
}

fun effectiveCompletions(
    completedPlays: Long,
    watchRatioBp: Long,
    watchedThresholdPercent: Int = DEFAULT_WATCHED_THRESHOLD_PERCENT,
): Long {
    if (completedPlays <= 0L || watchRatioBp <= 0L) return 0L
    val divisor = effectiveCompletionsDivisor(watchedThresholdPercent)
    val fromRatio = (watchRatioBp + EFFECTIVE_COMPLETIONS_OFFSET_BP) / divisor
    return minOf(completedPlays, fromRatio).coerceAtLeast(0L)
}

fun hybridSublinearWeight(value: Double): Double =
    when {
        value <= 0.0 -> 0.0
        value <= 1.0 -> value
        else -> sqrt(value)
    }

fun topCandidateComparator(metric: TopMediaSortMetric): Comparator<TopMediaRollupCandidate> =
    when (metric) {
        TopMediaSortMetric.PLAYS ->
            compareByDescending<TopMediaRollupCandidate> { it.playCount }
                .thenByDescending { it.watchDurationSec }
                .thenBy { it.title.lowercase() }
        TopMediaSortMetric.DURATION ->
            compareByDescending<TopMediaRollupCandidate> { it.watchDurationSec }
                .thenByDescending { it.playCount }
                .thenBy { it.title.lowercase() }
    }

fun rewatchedCandidateComparator(metric: TopMediaSortMetric): Comparator<RewatchedMediaRollupCandidate> =
    when (metric) {
        TopMediaSortMetric.PLAYS ->
            compareByDescending<RewatchedMediaRollupCandidate> { it.rewatchCount ?: 0L }
                .thenByDescending { it.completedPlayCount ?: 0L }
                .thenByDescending { it.watchDurationSec }
                .thenByDescending { it.playCount }
                .thenBy { it.title.lowercase() }
        TopMediaSortMetric.DURATION ->
            compareByDescending<RewatchedMediaRollupCandidate> { it.watchDurationSec }
                .thenByDescending { it.rewatchCount ?: 0L }
                .thenByDescending { it.completedPlayCount ?: 0L }
                .thenByDescending { it.playCount }
                .thenBy { it.title.lowercase() }
    }

fun topTrackCandidateComparator(metric: TopMediaSortMetric): Comparator<TopTrackRollupCandidate> =
    when (metric) {
        TopMediaSortMetric.PLAYS ->
            compareByDescending<TopTrackRollupCandidate> { it.playCount }
                .thenByDescending { it.listenDurationSec }
                .thenBy { it.title.lowercase() }
                .thenBy { it.artist.orEmpty().lowercase() }
        TopMediaSortMetric.DURATION ->
            compareByDescending<TopTrackRollupCandidate> { it.listenDurationSec }
                .thenByDescending { it.playCount }
                .thenBy { it.title.lowercase() }
                .thenBy { it.artist.orEmpty().lowercase() }
    }
