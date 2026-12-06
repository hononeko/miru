package app.hononeko.miru.analytics.service

import app.hononeko.miru.analytics.http.WrappedFavoriteDecadeDto
import app.hononeko.miru.analytics.http.WrappedHighlightsDto
import app.hononeko.miru.analytics.http.WrappedInstantWatchDto
import app.hononeko.miru.analytics.http.WrappedLongestUnbrokenDto
import app.hononeko.miru.analytics.http.WrappedMovieMarathonDto
import app.hononeko.miru.analytics.http.WrappedNightOwlDto
import app.hononeko.miru.analytics.http.WrappedStandoutPickDto
import app.hononeko.miru.analytics.rollup.DEFAULT_WATCHED_THRESHOLD_PERCENT
import app.hononeko.miru.analytics.rollup.MILLIS_PER_UTC_DAY
import app.hononeko.miru.analytics.rollup.effectiveCompletions
import app.hononeko.miru.analytics.rollup.normalizeMovieKey
import app.hononeko.miru.analytics.rollup.rollupUtcDay
import app.hononeko.miru.analytics.rollup.watchRatioToBp
import app.hononeko.miru.http.buildThumbUrl
import app.hononeko.miru.persistence.model.MovieImportDayBucket
import app.hononeko.miru.persistence.model.PersonalMoviePlayRow
import app.hononeko.miru.persistence.model.TopMoviesRankingMode
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToLong

private const val INSTANT_WATCH_CARD_MAX_DAYS = 14L
private const val INSTANT_WATCH_CARD_MAX_MS = INSTANT_WATCH_CARD_MAX_DAYS * MILLIS_PER_UTC_DAY
private const val INSTANT_WATCH_SCORE_MAX_HOURS = 168.0
private const val INSTANT_WATCH_DISTINGUISHING_MAX_HOURS = 72.0
private const val INSTANT_WATCH_DECAY_TAU_HOURS = 48.0
private const val INSTANT_WATCH_MAX_POINTS = 30.0

private const val SCENE_REPLAY_GLITCH_CAP = 1.5
private const val SCENE_REPLAY_EXCESS_DENOM = 0.25
private const val SCENE_REPLAY_MAX_POINTS = 25.0
private const val SCENE_REPLAY_DISTINGUISHING_RATIO = 1.15

private const val SINGLE_SITTING_POINTS = 15.0
private const val MULTI_SITTING_BASE_POINTS = 5.0
private const val PAUSE_FULL_POINTS_RATIO = 0.03
private const val PAUSE_ZERO_POINTS_RATIO = 0.25
private const val PAUSE_MAX_POINTS = 10.0
private const val COMPLETION_FULL_POINTS_PERCENT = 95.0
private const val COMPLETION_ZERO_POINTS_PERCENT = 85.0
private const val COMPLETION_MAX_POINTS = 5.0

private const val COMMITMENT_BASE_MINUTES = 90.0
private const val COMMITMENT_LOG_DENOM = 3.0
private const val COMMITMENT_MAX_POINTS = 10.0

private const val STANDOUT_ABSOLUTE_SCORE_GATE = 50.0
private const val STANDOUT_MARGIN_SCORE_GATE = 8.0

private const val LONGEST_UNBROKEN_MAX_PAUSE_RATIO = 0.05
private const val MARATHON_MIN_MOVIES = 2
private const val FAVORITE_DECADE_MIN_MOVIES = 3
private const val MIN_VALID_RELEASE_YEAR = 1880
private const val DECADE_SIZE = 10
private const val NIGHT_OWL_MAX_HOUR = 4

private const val MILLIS_PER_SECOND_LONG = 1_000L
private const val MILLIS_PER_SECOND_DOUBLE = 1_000.0
private const val MILLIS_PER_MINUTE_DOUBLE = 60_000.0
private const val MILLIS_PER_HOUR_DOUBLE = 3_600_000.0
private const val SECONDS_PER_MINUTE_DOUBLE = 60.0
private const val ROUND_TENTHS_SCALE = 10.0

private val LOCAL_TIME_FORMATTER: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT)

internal const val STANDOUT_REASON_INSTANT_WATCH = "instant_watch"
internal const val STANDOUT_REASON_SCENE_REPLAY = "scene_replay"
internal const val STANDOUT_REASON_UNBROKEN_WATCH = "unbroken_watch"

internal data class StandoutPickResult(
    val serverId: String,
    val ratingKey: String,
    val title: String,
    val year: Int?,
    val thumbPath: String?,
    val reasonCode: String,
    val watchDurationSec: Long,
    val arrivalDeltaHours: Double?,
    val pauseDurationSec: Long,
    val sessionCount: Int,
    val completionPercent: Double,
)

internal data class InstantWatchResult(
    val serverId: String,
    val ratingKey: String,
    val title: String,
    val year: Int?,
    val thumbPath: String?,
    val arrivalDeltaSec: Long,
    val addedAtMs: Long,
    val startedAtMs: Long,
)

internal data class LongestUnbrokenResult(
    val serverId: String,
    val ratingKey: String,
    val title: String,
    val year: Int?,
    val thumbPath: String?,
    val durationSec: Long,
    val watchDurationSec: Long,
    val pauseDurationSec: Long,
    val completionPercent: Double,
)

internal data class MovieMarathonResult(
    val movieCount: Int,
    val windowStartMs: Long,
    val windowEndMs: Long,
    val totalWatchDurationSec: Long,
    val titles: List<String>,
)

internal data class FavoriteDecadeResult(
    val decade: Int,
    val label: String,
    val movieCount: Int,
    val totalDatedMovies: Int,
    val oldestYear: Int,
    val newestYear: Int,
)

internal data class NightOwlResult(
    val serverId: String,
    val ratingKey: String,
    val title: String,
    val year: Int?,
    val thumbPath: String?,
    val stoppedAtMs: Long,
    val localTime: String,
    val timeZone: String,
)

internal data class WrappedHighlightsResult(
    val standoutPick: StandoutPickResult? = null,
    val instantWatch: InstantWatchResult? = null,
    val longestUnbroken: LongestUnbrokenResult? = null,
    val movieMarathon: MovieMarathonResult? = null,
    val favoriteDecade: FavoriteDecadeResult? = null,
    val nightOwl: NightOwlResult? = null,
) {
    fun isEmpty(): Boolean =
        standoutPick == null &&
            instantWatch == null &&
            longestUnbroken == null &&
            movieMarathon == null &&
            favoriteDecade == null &&
            nightOwl == null

    fun referencedMediaKeys(fallbackServerId: String?): List<Pair<String?, String>> =
        buildList {
            standoutPick?.let { add((it.serverId.ifBlank { fallbackServerId }) to it.ratingKey) }
            instantWatch?.let { add((it.serverId.ifBlank { fallbackServerId }) to it.ratingKey) }
            longestUnbroken?.let { add((it.serverId.ifBlank { fallbackServerId }) to it.ratingKey) }
            nightOwl?.let { add((it.serverId.ifBlank { fallbackServerId }) to it.ratingKey) }
        }

    fun toDto(
        mediaAvailability: Map<Pair<String?, String>, Boolean>,
        fallbackServerId: String?,
    ): WrappedHighlightsDto? {
        if (isEmpty()) return null
        return WrappedHighlightsDto(
            standoutPick =
                standoutPick?.let { pick ->
                    val effectiveServerId = pick.serverId.ifBlank { fallbackServerId }
                    val lookupKey = effectiveServerId to pick.ratingKey
                    WrappedStandoutPickDto(
                        ratingKey = pick.ratingKey,
                        title = pick.title,
                        year = pick.year,
                        thumbUrl = buildThumbUrl(pick.ratingKey, pick.thumbPath, effectiveServerId),
                        mediaAvailable = mediaAvailability[lookupKey],
                        reasonCode = pick.reasonCode,
                        watchDurationSec = pick.watchDurationSec,
                        arrivalDeltaHours = pick.arrivalDeltaHours,
                        pauseDurationSec = pick.pauseDurationSec,
                        sessionCount = pick.sessionCount,
                        completionPercent = pick.completionPercent,
                        serverId = effectiveServerId,
                    )
                },
            instantWatch =
                instantWatch?.let { iw ->
                    val effectiveServerId = iw.serverId.ifBlank { fallbackServerId }
                    val lookupKey = effectiveServerId to iw.ratingKey
                    WrappedInstantWatchDto(
                        ratingKey = iw.ratingKey,
                        title = iw.title,
                        year = iw.year,
                        thumbUrl = buildThumbUrl(iw.ratingKey, iw.thumbPath, effectiveServerId),
                        mediaAvailable = mediaAvailability[lookupKey],
                        arrivalDeltaSec = iw.arrivalDeltaSec,
                        addedAtMs = iw.addedAtMs,
                        startedAtMs = iw.startedAtMs,
                        serverId = effectiveServerId,
                    )
                },
            longestUnbroken =
                longestUnbroken?.let { lu ->
                    val effectiveServerId = lu.serverId.ifBlank { fallbackServerId }
                    val lookupKey = effectiveServerId to lu.ratingKey
                    WrappedLongestUnbrokenDto(
                        ratingKey = lu.ratingKey,
                        title = lu.title,
                        year = lu.year,
                        thumbUrl = buildThumbUrl(lu.ratingKey, lu.thumbPath, effectiveServerId),
                        mediaAvailable = mediaAvailability[lookupKey],
                        durationSec = lu.durationSec,
                        watchDurationSec = lu.watchDurationSec,
                        pauseDurationSec = lu.pauseDurationSec,
                        completionPercent = lu.completionPercent,
                        serverId = effectiveServerId,
                    )
                },
            movieMarathon =
                movieMarathon?.let { mm ->
                    WrappedMovieMarathonDto(
                        movieCount = mm.movieCount,
                        windowStartMs = mm.windowStartMs,
                        windowEndMs = mm.windowEndMs,
                        totalWatchDurationSec = mm.totalWatchDurationSec,
                        titles = mm.titles,
                    )
                },
            favoriteDecade =
                favoriteDecade?.let { fd ->
                    WrappedFavoriteDecadeDto(
                        decade = fd.decade,
                        label = fd.label,
                        movieCount = fd.movieCount,
                        totalDatedMovies = fd.totalDatedMovies,
                        oldestYear = fd.oldestYear,
                        newestYear = fd.newestYear,
                    )
                },
            nightOwl =
                nightOwl?.let { no ->
                    val effectiveServerId = no.serverId.ifBlank { fallbackServerId }
                    val lookupKey = effectiveServerId to no.ratingKey
                    WrappedNightOwlDto(
                        ratingKey = no.ratingKey,
                        title = no.title,
                        year = no.year,
                        thumbUrl = buildThumbUrl(no.ratingKey, no.thumbPath, effectiveServerId),
                        mediaAvailable = mediaAvailability[lookupKey],
                        stoppedAtMs = no.stoppedAtMs,
                        localTime = no.localTime,
                        timeZone = no.timeZone,
                        serverId = effectiveServerId,
                    )
                },
        )
    }
}

private data class ValidArrivalMatch(
    val deltaMs: Long,
    val addedAtMs: Long,
    val startedAtMs: Long,
)

private data class CompletedMovieAggregate(
    val movieKey: String,
    val serverId: String,
    val ratingKey: String,
    val title: String,
    val year: Int?,
    val thumbPath: String?,
    val plays: List<PersonalMoviePlayRow>,
    val effectiveCompletions: Long,
    val totalWatchDurationSec: Long,
    val totalPauseDurationSec: Long,
    val sessionCount: Int,
    val maxDurationMs: Long,
    val maxCompletionPercent: Double,
    val safeRawRatio: Double,
    val pauseRatio: Double,
    val fastestArrival: ValidArrivalMatch?,
)

private data class ScoredStandoutCandidate(
    val movie: CompletedMovieAggregate,
    val score: Double,
    val sceneReplayScore: Double,
    val instantWatchScore: Double,
    val arrivalDeltaHours: Double?,
)

/**
 * Pure Kotlin Candidate H3 engine for Personal Year in Review highlights and confidence-gated Standout Pick.
 * Shared across SQLite and PostgreSQL with zero schema changes.
 */
internal object WrappedHighlightsCalculator {
    /**
     * Collects distinct `(serverId, sectionKey, utcAddedDay)` buckets for plays with `0 <= startedAtMs - addedAtMs <= 14d`
     * so the repository only checks bulk-import density for days actually referenced by instant-watch candidates.
     */
    fun candidateImportDayBuckets(plays: List<PersonalMoviePlayRow>): Set<MovieImportDayBucket> {
        if (plays.isEmpty()) return emptySet()
        val buckets = HashSet<MovieImportDayBucket>()
        for (play in plays) {
            val addedAtMs = play.addedAtMs ?: continue
            val sectionKey = play.cachedSectionKey?.takeIf { it.isNotBlank() } ?: continue
            val deltaMs = play.startedAtMs - addedAtMs
            if (deltaMs in 0L..INSTANT_WATCH_CARD_MAX_MS) {
                buckets += MovieImportDayBucket(play.serverId, sectionKey, rollupUtcDay(addedAtMs))
            }
        }
        return buckets
    }

    fun compute(
        plays: List<PersonalMoviePlayRow>,
        bulkImportedDays: Set<MovieImportDayBucket>,
        topMoviesRankingMode: TopMoviesRankingMode?,
        timeZone: ZoneId?,
        watchedThresholdPercent: Int = DEFAULT_WATCHED_THRESHOLD_PERCENT,
    ): WrappedHighlightsResult {
        if (plays.isEmpty()) return WrappedHighlightsResult()
        val orderedPlays = plays.sortedWith(compareBy<PersonalMoviePlayRow> { it.stoppedAtMs }.thenBy { it.startedAtMs })
        val completedMovies = aggregateCompletedMovies(orderedPlays, bulkImportedDays, watchedThresholdPercent)
        if (completedMovies.isEmpty()) return WrappedHighlightsResult()

        val completedMovieKeys = completedMovies.mapTo(HashSet()) { it.movieKey }
        val completedWatchedPlays =
            orderedPlays.filter { play ->
                play.isWatched && normalizeMovieKey(play.title, play.year) in completedMovieKeys
            }

        val standoutPick =
            if (topMoviesRankingMode == TopMoviesRankingMode.LONGEST) {
                computeStandoutPick(completedMovies)
            } else {
                null
            }
        val instantWatch = computeInstantWatch(completedMovies)
        val longestUnbroken = computeLongestUnbroken(completedMovies)
        val movieMarathon = computeMovieMarathon(completedWatchedPlays)
        val favoriteDecade = computeFavoriteDecade(completedMovies)
        val nightOwl = if (timeZone != null) computeNightOwl(completedWatchedPlays, timeZone) else null

        return WrappedHighlightsResult(
            standoutPick = standoutPick,
            instantWatch = instantWatch,
            longestUnbroken = longestUnbroken,
            movieMarathon = movieMarathon,
            favoriteDecade = favoriteDecade,
            nightOwl = nightOwl,
        )
    }

    private fun aggregateCompletedMovies(
        orderedPlays: List<PersonalMoviePlayRow>,
        bulkImportedDays: Set<MovieImportDayBucket>,
        watchedThresholdPercent: Int,
    ): List<CompletedMovieAggregate> {
        val grouped = LinkedHashMap<String, MutableList<PersonalMoviePlayRow>>()
        for (play in orderedPlays) {
            val key = normalizeMovieKey(play.title, play.year)
            grouped.getOrPut(key) { ArrayList() } += play
        }
        val results = ArrayList<CompletedMovieAggregate>()
        for ((movieKey, groupPlays) in grouped) {
            val completedPlays = groupPlays.count { it.isWatched }.toLong()
            val watchRatioBp = groupPlays.sumOf { watchRatioToBp(it.watchedDurationSec, it.durationMs, it.isWatched) }
            val eff = effectiveCompletions(completedPlays, watchRatioBp, watchedThresholdPercent)
            if (eff < 1L) continue

            val latest = groupPlays.last()
            val thumbPath = groupPlays.lastOrNull { !it.thumbPath.isNullOrBlank() }?.thumbPath
            val totalWatchSec = groupPlays.sumOf { it.watchedDurationSec.coerceAtLeast(0).toLong() }
            val totalPauseSec = groupPlays.sumOf { it.pausedDurationSec.coerceAtLeast(0).toLong() }
            val maxDurationMs = groupPlays.maxOfOrNull { it.durationMs } ?: 0L
            val maxCompletion = groupPlays.maxOfOrNull { it.completionPercent } ?: 0.0
            val safeRawRatio = computeSafeRawRatio(groupPlays)
            val pauseRatio = computePauseRatio(totalPauseSec, totalWatchSec)
            val fastestArrival = findFastestValidArrival(groupPlays, bulkImportedDays)

            results +=
                CompletedMovieAggregate(
                    movieKey = movieKey,
                    serverId = latest.serverId,
                    ratingKey = latest.ratingKey,
                    title = latest.title,
                    year = latest.year,
                    thumbPath = thumbPath,
                    plays = groupPlays,
                    effectiveCompletions = eff,
                    totalWatchDurationSec = totalWatchSec,
                    totalPauseDurationSec = totalPauseSec,
                    sessionCount = groupPlays.size,
                    maxDurationMs = maxDurationMs,
                    maxCompletionPercent = maxCompletion,
                    safeRawRatio = safeRawRatio,
                    pauseRatio = pauseRatio,
                    fastestArrival = fastestArrival,
                )
        }
        return results
    }

    private fun computeSafeRawRatio(groupPlays: List<PersonalMoviePlayRow>): Double {
        var total = 0.0
        for (play in groupPlays) {
            if (play.durationMs > 0L && play.watchedDurationSec > 0) {
                val singleRowRawRatio =
                    (play.watchedDurationSec.toDouble() * MILLIS_PER_SECOND_DOUBLE) / play.durationMs.toDouble()
                // Guard against stuck-client glitches (> 1.5x in a single row) by capping anomalous rows to 1.0
                total += if (singleRowRawRatio <= SCENE_REPLAY_GLITCH_CAP) singleRowRawRatio else 1.0
            } else if (play.isWatched) {
                total += 1.0
            }
        }
        return total
    }

    private fun computePauseRatio(
        totalPauseSec: Long,
        totalWatchSec: Long,
    ): Double =
        when {
            totalPauseSec <= 0L -> 0.0
            totalWatchSec > 0L -> totalPauseSec.toDouble() / totalWatchSec.toDouble()
            else -> 1.0
        }

    private fun findFastestValidArrival(
        groupPlays: List<PersonalMoviePlayRow>,
        bulkImportedDays: Set<MovieImportDayBucket>,
    ): ValidArrivalMatch? {
        var best: ValidArrivalMatch? = null
        for (play in groupPlays) {
            val addedAtMs = play.addedAtMs ?: continue
            val deltaMs = play.startedAtMs - addedAtMs
            if (deltaMs !in 0L..INSTANT_WATCH_CARD_MAX_MS) continue
            val sectionKey = play.cachedSectionKey?.takeIf { it.isNotBlank() }
            if (sectionKey != null) {
                val bucket = MovieImportDayBucket(play.serverId, sectionKey, rollupUtcDay(addedAtMs))
                if (bucket in bulkImportedDays) continue
            }
            if (best == null || deltaMs < best.deltaMs) {
                best = ValidArrivalMatch(deltaMs = deltaMs, addedAtMs = addedAtMs, startedAtMs = play.startedAtMs)
            }
        }
        return best
    }

    private fun computeStandoutPick(completedMovies: List<CompletedMovieAggregate>): StandoutPickResult? {
        if (completedMovies.isEmpty()) return null
        val scored =
            completedMovies
                .map { scoreMovieForStandout(it) }
                .sortedWith(
                    compareByDescending<ScoredStandoutCandidate> { it.score }
                        .thenByDescending { it.movie.totalWatchDurationSec }
                        .thenByDescending { it.movie.maxCompletionPercent }
                        .thenBy { it.movie.title.lowercase() },
                )
        val top = scored.first()
        val secondScore = scored.getOrNull(1)?.score ?: 0.0
        val hasDistinguishingSignal =
            (top.arrivalDeltaHours != null && top.arrivalDeltaHours <= INSTANT_WATCH_DISTINGUISHING_MAX_HOURS) ||
                top.movie.safeRawRatio >= SCENE_REPLAY_DISTINGUISHING_RATIO
        val passesGate =
            top.score >= STANDOUT_ABSOLUTE_SCORE_GATE ||
                (top.score - secondScore >= STANDOUT_MARGIN_SCORE_GATE && hasDistinguishingSignal)
        if (!passesGate) return null

        val reasonCode = resolveStandoutReasonCode(top)
        return StandoutPickResult(
            serverId = top.movie.serverId,
            ratingKey = top.movie.ratingKey,
            title = top.movie.title,
            year = top.movie.year,
            thumbPath = top.movie.thumbPath,
            reasonCode = reasonCode,
            watchDurationSec = top.movie.totalWatchDurationSec,
            arrivalDeltaHours = top.arrivalDeltaHours?.let(::roundToTenths),
            pauseDurationSec = top.movie.totalPauseDurationSec,
            sessionCount = top.movie.sessionCount,
            completionPercent = roundToTenths(top.movie.maxCompletionPercent),
        )
    }

    private fun scoreMovieForStandout(movie: CompletedMovieAggregate): ScoredStandoutCandidate {
        val replayExcess = (movie.safeRawRatio - 1.0).coerceAtLeast(0.0)
        val sceneReplayScore = (replayExcess / SCENE_REPLAY_EXCESS_DENOM).coerceAtMost(1.0) * SCENE_REPLAY_MAX_POINTS

        val sessionScore =
            if (movie.sessionCount == 1) {
                SINGLE_SITTING_POINTS
            } else {
                MULTI_SITTING_BASE_POINTS / movie.sessionCount.toDouble()
            }
        val pauseScore =
            when {
                movie.pauseRatio <= PAUSE_FULL_POINTS_RATIO -> PAUSE_MAX_POINTS
                movie.pauseRatio >= PAUSE_ZERO_POINTS_RATIO -> 0.0
                else ->
                    PAUSE_MAX_POINTS *
                        (PAUSE_ZERO_POINTS_RATIO - movie.pauseRatio) /
                        (PAUSE_ZERO_POINTS_RATIO - PAUSE_FULL_POINTS_RATIO)
            }
        val completionScore =
            when {
                movie.maxCompletionPercent >= COMPLETION_FULL_POINTS_PERCENT -> COMPLETION_MAX_POINTS
                movie.maxCompletionPercent <= COMPLETION_ZERO_POINTS_PERCENT -> 0.0
                else ->
                    COMPLETION_MAX_POINTS *
                        (movie.maxCompletionPercent - COMPLETION_ZERO_POINTS_PERCENT) /
                        (COMPLETION_FULL_POINTS_PERCENT - COMPLETION_ZERO_POINTS_PERCENT)
            }
        val attentionScore = sessionScore + pauseScore + completionScore

        val arrivalDeltaHours = movie.fastestArrival?.let { it.deltaMs.toDouble() / MILLIS_PER_HOUR_DOUBLE }
        val instantWatchScore =
            if (arrivalDeltaHours != null && arrivalDeltaHours in 0.0..INSTANT_WATCH_SCORE_MAX_HOURS) {
                INSTANT_WATCH_MAX_POINTS * exp(-arrivalDeltaHours / INSTANT_WATCH_DECAY_TAU_HOURS)
            } else {
                0.0
            }

        val durationMin =
            if (movie.maxDurationMs > 0L) {
                movie.maxDurationMs.toDouble() / MILLIS_PER_MINUTE_DOUBLE
            } else {
                movie.totalWatchDurationSec.toDouble() / SECONDS_PER_MINUTE_DOUBLE
            }
        val commitmentScore =
            COMMITMENT_MAX_POINTS *
                (ln(1.0 + durationMin / COMMITMENT_BASE_MINUTES) / ln(COMMITMENT_LOG_DENOM)).coerceAtMost(1.0)

        return ScoredStandoutCandidate(
            movie = movie,
            score = sceneReplayScore + attentionScore + instantWatchScore + commitmentScore,
            sceneReplayScore = sceneReplayScore,
            instantWatchScore = instantWatchScore,
            arrivalDeltaHours = arrivalDeltaHours,
        )
    }

    private fun resolveStandoutReasonCode(candidate: ScoredStandoutCandidate): String =
        when {
            candidate.instantWatchScore >= candidate.sceneReplayScore &&
                candidate.arrivalDeltaHours != null &&
                candidate.arrivalDeltaHours <= INSTANT_WATCH_DISTINGUISHING_MAX_HOURS -> STANDOUT_REASON_INSTANT_WATCH
            candidate.sceneReplayScore > 0.0 &&
                candidate.movie.safeRawRatio >= SCENE_REPLAY_DISTINGUISHING_RATIO -> STANDOUT_REASON_SCENE_REPLAY
            candidate.instantWatchScore > 0.0 &&
                candidate.instantWatchScore >= candidate.sceneReplayScore -> STANDOUT_REASON_INSTANT_WATCH
            candidate.sceneReplayScore > 0.0 -> STANDOUT_REASON_SCENE_REPLAY
            else -> STANDOUT_REASON_UNBROKEN_WATCH
        }

    private fun computeInstantWatch(completedMovies: List<CompletedMovieAggregate>): InstantWatchResult? {
        val best =
            completedMovies
                .mapNotNull { movie -> movie.fastestArrival?.let { movie to it } }
                .minWithOrNull(
                    compareBy<Pair<CompletedMovieAggregate, ValidArrivalMatch>> { it.second.deltaMs }
                        .thenByDescending { it.first.totalWatchDurationSec }
                        .thenBy { it.first.title.lowercase() },
                ) ?: return null
        val (movie, arrival) = best
        return InstantWatchResult(
            serverId = movie.serverId,
            ratingKey = movie.ratingKey,
            title = movie.title,
            year = movie.year,
            thumbPath = movie.thumbPath,
            arrivalDeltaSec = arrival.deltaMs / MILLIS_PER_SECOND_LONG,
            addedAtMs = arrival.addedAtMs,
            startedAtMs = arrival.startedAtMs,
        )
    }

    private fun computeLongestUnbroken(completedMovies: List<CompletedMovieAggregate>): LongestUnbrokenResult? {
        val candidates =
            completedMovies.filter { movie ->
                movie.sessionCount == 1 && movie.pauseRatio <= LONGEST_UNBROKEN_MAX_PAUSE_RATIO
            }
        val best =
            candidates.maxWithOrNull(
                compareBy<CompletedMovieAggregate> { effectiveRuntimeSec(it) }
                    .thenBy { it.totalWatchDurationSec }
                    .thenByDescending { it.totalPauseDurationSec }
                    .thenByDescending { it.title.lowercase() },
            ) ?: return null
        return LongestUnbrokenResult(
            serverId = best.serverId,
            ratingKey = best.ratingKey,
            title = best.title,
            year = best.year,
            thumbPath = best.thumbPath,
            durationSec = effectiveRuntimeSec(best),
            watchDurationSec = best.totalWatchDurationSec,
            pauseDurationSec = best.totalPauseDurationSec,
            completionPercent = roundToTenths(best.maxCompletionPercent),
        )
    }

    private fun effectiveRuntimeSec(movie: CompletedMovieAggregate): Long =
        if (movie.maxDurationMs > 0L) movie.maxDurationMs / MILLIS_PER_SECOND_LONG else movie.totalWatchDurationSec

    private fun computeMovieMarathon(completedWatchedPlays: List<PersonalMoviePlayRow>): MovieMarathonResult? {
        if (completedWatchedPlays.size < MARATHON_MIN_MOVIES) return null
        var best: MovieMarathonResult? = null
        var left = 0
        for (right in completedWatchedPlays.indices) {
            val endMs = completedWatchedPlays[right].stoppedAtMs
            while (left < right && endMs - completedWatchedPlays[left].stoppedAtMs > MILLIS_PER_UTC_DAY) {
                left++
            }
            val distinctTitles = LinkedHashMap<String, Pair<String, Long>>()
            for (idx in left..right) {
                val play = completedWatchedPlays[idx]
                val key = normalizeMovieKey(play.title, play.year)
                if (key !in distinctTitles) {
                    distinctTitles[key] = play.title to play.watchedDurationSec.coerceAtLeast(0).toLong()
                }
            }
            val movieCount = distinctTitles.size
            if (movieCount < MARATHON_MIN_MOVIES) continue
            val candidate =
                MovieMarathonResult(
                    movieCount = movieCount,
                    windowStartMs = completedWatchedPlays[left].stoppedAtMs,
                    windowEndMs = endMs,
                    totalWatchDurationSec = distinctTitles.values.sumOf { it.second },
                    titles = distinctTitles.values.map { it.first },
                )
            if (isBetterMarathon(candidate, best)) {
                best = candidate
            }
        }
        return best
    }

    private fun isBetterMarathon(
        candidate: MovieMarathonResult,
        currentBest: MovieMarathonResult?,
    ): Boolean {
        if (currentBest == null) return true
        if (candidate.movieCount != currentBest.movieCount) return candidate.movieCount > currentBest.movieCount
        if (candidate.totalWatchDurationSec != currentBest.totalWatchDurationSec) {
            return candidate.totalWatchDurationSec > currentBest.totalWatchDurationSec
        }
        val candidateSpan = candidate.windowEndMs - candidate.windowStartMs
        val bestSpan = currentBest.windowEndMs - currentBest.windowStartMs
        if (candidateSpan != bestSpan) return candidateSpan < bestSpan
        return candidate.windowStartMs < currentBest.windowStartMs
    }

    private fun computeFavoriteDecade(completedMovies: List<CompletedMovieAggregate>): FavoriteDecadeResult? {
        val dated = completedMovies.filter { it.year != null && it.year >= MIN_VALID_RELEASE_YEAR }
        if (dated.size < FAVORITE_DECADE_MIN_MOVIES) return null

        val byDecade = dated.groupBy { (checkNotNull(it.year) / DECADE_SIZE) * DECADE_SIZE }
        val winner =
            byDecade.entries.maxWithOrNull(
                compareBy<Map.Entry<Int, List<CompletedMovieAggregate>>> { it.value.size }
                    .thenBy { entry -> entry.value.sumOf { it.totalWatchDurationSec } }
                    .thenBy { it.key },
            ) ?: return null

        val oldestYear = dated.minOf { checkNotNull(it.year) }
        val newestYear = dated.maxOf { checkNotNull(it.year) }
        return FavoriteDecadeResult(
            decade = winner.key,
            label = "${winner.key}s",
            movieCount = winner.value.size,
            totalDatedMovies = dated.size,
            oldestYear = oldestYear,
            newestYear = newestYear,
        )
    }

    private fun computeNightOwl(
        completedWatchedPlays: List<PersonalMoviePlayRow>,
        timeZone: ZoneId,
    ): NightOwlResult? {
        var bestPlay: PersonalMoviePlayRow? = null
        var bestSecondOfDay = -1
        var bestFormattedTime = ""

        for (play in completedWatchedPlays) {
            val localDateTime = Instant.ofEpochMilli(play.stoppedAtMs).atZone(timeZone).toLocalTime()
            val isNightOwl =
                localDateTime.hour < NIGHT_OWL_MAX_HOUR ||
                    (
                        localDateTime.hour == NIGHT_OWL_MAX_HOUR &&
                            localDateTime.minute == 0 &&
                            localDateTime.second == 0 &&
                            localDateTime.nano == 0
                    )
            if (!isNightOwl) continue
            val secondOfDay = localDateTime.toSecondOfDay()
            val isBetter =
                bestPlay == null ||
                    secondOfDay > bestSecondOfDay ||
                    (secondOfDay == bestSecondOfDay && play.stoppedAtMs > bestPlay.stoppedAtMs) ||
                    (
                        secondOfDay == bestSecondOfDay &&
                            play.stoppedAtMs == bestPlay.stoppedAtMs &&
                            play.title.lowercase() < bestPlay.title.lowercase()
                    )
            if (isBetter) {
                bestPlay = play
                bestSecondOfDay = secondOfDay
                bestFormattedTime = localDateTime.format(LOCAL_TIME_FORMATTER)
            }
        }
        val winner = bestPlay ?: return null
        return NightOwlResult(
            serverId = winner.serverId,
            ratingKey = winner.ratingKey,
            title = winner.title,
            year = winner.year,
            thumbPath = winner.thumbPath,
            stoppedAtMs = winner.stoppedAtMs,
            localTime = bestFormattedTime,
            timeZone = timeZone.id,
        )
    }

    private fun roundToTenths(value: Double): Double =
        (value * ROUND_TENTHS_SCALE).roundToLong().toDouble() / ROUND_TENTHS_SCALE
}
