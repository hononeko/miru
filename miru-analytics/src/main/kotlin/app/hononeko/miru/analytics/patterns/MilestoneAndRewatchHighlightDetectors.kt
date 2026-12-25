package app.hononeko.miru.analytics.patterns

import app.hononeko.miru.analytics.rollup.rollupUtcDay
import app.hononeko.miru.persistence.model.MovieImportDayBucket
import app.hononeko.miru.persistence.model.PersonalPatternPlayRow
import app.hononeko.miru.persistence.model.PriorHistoryPatternSummary
import app.hononeko.miru.persistence.model.PriorMediaPlayRow
import app.hononeko.miru.persistence.model.PriorTitlePatternSummary
import kotlin.math.roundToInt

private const val ROLLING_STREAK_DAYS = 30L
internal const val ROLLING_RECENT_DAYS = 90L
private const val ROLLING_YEAR_MONTHS = 12L
private const val EVERGREEN_SEASON_FINISHER_MIN = 2
private const val AUTUMN_SERIES_MIN_HOURS = 5.0
private const val AUTUMN_SERIES_MIN_SWING = 0.15

internal fun detectEvergreen(ctx: TimelyHighlightsContext): List<WrappedPatternCandidate> {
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
            ctx90d.copy(priorPlays = emptyList(), priorSummary = null),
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


internal fun isBulkImportedPlay(
    play: PersonalPatternPlayRow,
    addedAtMs: Long,
    bulkImportedDays: Set<MovieImportDayBucket>,
): Boolean {
    val sectionKey = play.cachedSectionKey?.takeIf { it.isNotBlank() } ?: return false
    return MovieImportDayBucket(play.serverId, sectionKey, rollupUtcDay(addedAtMs)) in bulkImportedDays
}


internal fun detectSeriesSeasonReturns(
    dated: List<DatedPlay>,
    mapping: SeasonWindowMapping,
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
        val (q, instanceYear) = quarterInstanceOfDate(d)
        if (instanceYear >= currentInstanceYear) continue
        if (q == mapping.incoming) {
            autumnTotalSec += sec
            if (isEp) autumnEpSec += sec
        } else if (q == mapping.preceding) {
            summerTotalSec += sec
            if (isEp) summerEpSec += sec
        }
    }
    if (autumnTotalSec / PATTERN_SECONDS_PER_HOUR < AUTUMN_SERIES_MIN_HOURS ||
        summerTotalSec / PATTERN_SECONDS_PER_HOUR < AUTUMN_SERIES_MIN_HOURS
    ) {
        return null
    }
    val autumnShare = autumnEpSec.toDouble() / autumnTotalSec.toDouble()
    val summerShare = summerEpSec.toDouble() / summerTotalSec.toDouble()
    val swing = autumnShare - summerShare
    if (swing < AUTUMN_SERIES_MIN_SWING) return null

    val swingPts = (swing * PATTERN_PERCENT_SCALE).roundToInt()
    val autumnPct = (autumnShare * PATTERN_PERCENT_SCALE).roundToInt()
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
