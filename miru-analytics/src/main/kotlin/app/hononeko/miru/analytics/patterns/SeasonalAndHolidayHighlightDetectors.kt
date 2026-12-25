package app.hononeko.miru.analytics.patterns

import app.hononeko.miru.analytics.rollup.MILLIS_PER_UTC_DAY
import app.hononeko.miru.domain.normalizeMovieKey
import app.hononeko.miru.persistence.model.PersonalPatternPlayRow
import java.time.Month
import kotlin.math.abs
import kotlin.math.roundToInt

private const val DAYS_PER_MONTH_APPROX = 30.4375

private const val MIN_GENRE_TITLES = 3
private const val MIN_DIRECTOR_MOVIES = 2
private const val SPRING_CLEANING_MIN_WAIT_MS = 365L * MILLIS_PER_UTC_DAY
private const val FRESH_SERIES_MIN_COUNT = 3
private const val WINTER_EPIC_MIN_DURATION_MS = 135L * 60L * 1_000L
private const val WINTER_EPIC_MIN_COUNT = 2
private const val CLOSING_YEAR_DEC_START = 15
private const val SEASON_DELTA_MIN_INCOMING_HOURS = 5.0
private const val SEASON_DELTA_MIN_PREV_HOURS = 1.0
private const val SEASON_DELTA_MIN_ABS_PCT = 15.0
private const val SCORE_GENRE_BASE = 76.0
private const val SCORE_GENRE_TITLE_BONUS = 1.5
private const val SCORE_GENRE_MAX = 85.0
private const val SCORE_DIRECTOR_BASE = 80.0
private const val SCORE_DIRECTOR_MOVIE_BONUS = 3.0
private const val SCORE_DIRECTOR_MAX = 88.0
private const val SCORE_SEASON_DELTA_BASE = 77.0
private const val SCORE_SEASON_DELTA_SCALE = 0.2
private const val SCORE_SEASON_DELTA_MAX = 86.0

private val SUMMER_BLOCKBUSTER_GENRES = setOf("action", "adventure", "sci-fi", "science fiction")
private val AUTUMN_MOOD_GENRES = setOf("drama", "mystery", "crime")
private val WINTER_EPIC_GENRES = setOf("fantasy", "sci-fi", "science fiction")
private val FESTIVE_COZY_GENRES = setOf("family", "animation", "comedy")

internal fun detectGenreTrackRecordAndDirector(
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
        val sampleTitles = matchedByTitle.values.map { displayTitleOf(it) }.distinct().take(HIGHLIGHTS_MAX_SAMPLE_TITLES)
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
        val sample = moviesMap.values.map { it.title }.distinct().take(HIGHLIGHTS_MAX_SAMPLE_TITLES)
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


internal fun detectAstronomicalSeason(
    ctx: TimelyHighlightsContext,
    window: CalendarHighlightWindow,
): List<WrappedPatternCandidate> {
    val theme = window.theme ?: return emptyList()
    val mapping = seasonMappingFor(window, ctx.hemisphere) ?: return emptyList()
    val currentInstanceYear =
        if (mapping.incoming == MeteorologicalQuarter.DJF && ctx.today.month == Month.DECEMBER) {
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
            val (q, instanceYear) = quarterInstanceOfDate(d)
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
    mapping: SeasonWindowMapping,
    currentInstanceYear: Int,
    theme: SeasonTheme,
): WrappedPatternCandidate? {
    val incomingSecByYear = HashMap<Int, Long>()
    val prevSecByYear = HashMap<Int, Long>()
    for ((play, d) in dated) {
        val sec = sanitizedWatchedDurationSec(play.watchedDurationSec, play.durationMs)
        if (sec <= 0L) continue
        val (q, instanceYear) = quarterInstanceOfDate(d)
        if (q == mapping.incoming && instanceYear < currentInstanceYear) {
            incomingSecByYear[instanceYear] = (incomingSecByYear[instanceYear] ?: 0L) + sec
        }
        val prevTargetYear =
            if (mapping.incoming == MeteorologicalQuarter.DJF) {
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
        qualifyingYears.sumOf { incomingSecByYear[it] ?: 0L }.toDouble() / qualifyingYears.size / PATTERN_SECONDS_PER_HOUR
    val avgPrevHours =
        qualifyingYears.sumOf { prevSecByYear[it] ?: 0L }.toDouble() / qualifyingYears.size / PATTERN_SECONDS_PER_HOUR
    if (avgIncomingHours < SEASON_DELTA_MIN_INCOMING_HOURS || avgPrevHours < SEASON_DELTA_MIN_PREV_HOURS) return null

    val deltaPct = ((avgIncomingHours - avgPrevHours) / avgPrevHours) * PATTERN_PERCENT_SCALE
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
    mapping: SeasonWindowMapping,
    currentInstanceYear: Int,
    theme: SeasonTheme,
): WrappedPatternCandidate? {
    if (ctx.enrichedMetadata.isEmpty()) return null
    val titlesByGenre = LinkedHashMap<String, Pair<String, MutableMap<String, PersonalPatternPlayRow>>>()
    for ((play, d) in dated) {
        if (!play.isWatched) continue
        val (q, instanceYear) = quarterInstanceOfDate(d)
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
    val sample = titleMap.values.map { displayTitleOf(it) }.distinct().take(HIGHLIGHTS_MAX_SAMPLE_TITLES)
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


internal fun detectSpringCleaning(
    ctx: TimelyHighlightsContext,
    dated: List<DatedPlay>,
    mapping: SeasonWindowMapping,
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
        val (q, instanceYear) = quarterInstanceOfDate(d)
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
    val waitYears = waitMonths / PATTERN_MONTHS_PER_YEAR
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

internal fun detectFreshSeriesStart(
    dated: List<DatedPlay>,
    mapping: SeasonWindowMapping,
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
            val (q, instanceYear) = quarterInstanceOfDate(d)
            q == mapping.incoming && instanceYear < currentInstanceYear
        }
    if (springStarted.size < FRESH_SERIES_MIN_COUNT) return null
    val count = springStarted.size
    val sample = springStarted.map { displayTitleOf(it.play) }.distinct().take(HIGHLIGHTS_MAX_SAMPLE_TITLES)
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


internal fun detectSummerBlockbusters(ctx: TimelyHighlightsContext): WrappedPatternCandidate? =
    detectSingleGenreTrackRecord(
        ctx = ctx,
        targetGenres = SUMMER_BLOCKBUSTER_GENRES,
        theme = SeasonTheme.SUMMER,
        id = "timely_summer_blockbusters",
        headline = "Summer Blockbusters",
        descriptor = "Action, Adventure & Sci-Fi",
    )


internal fun detectAutumnMood(
    ctx: TimelyHighlightsContext,
    dated: List<DatedPlay>,
    mapping: SeasonWindowMapping,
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
            val (q, instanceYear) = quarterInstanceOfDate(d)
            if (q == mapping.incoming) instanceYear else null
        },
        currentYearBucket = currentInstanceYear,
    )
}


internal fun detectWinterLongNightEpics(
    ctx: TimelyHighlightsContext,
    dated: List<DatedPlay>,
    mapping: SeasonWindowMapping,
    currentInstanceYear: Int,
): WrappedPatternCandidate? {
    val pastWinterMovies = LinkedHashMap<String, PersonalPatternPlayRow>()
    for ((play, d) in dated) {
        if (!play.isWatched || !play.mediaType.equals("movie", ignoreCase = true)) continue
        val (q, instanceYear) = quarterInstanceOfDate(d)
        if (q != mapping.incoming || instanceYear >= currentInstanceYear) continue
        pastWinterMovies[normalizeMovieKey(play.title, play.year)] = play
    }
    val longMovies = pastWinterMovies.values.filter { it.durationMs >= WINTER_EPIC_MIN_DURATION_MS }
    if (longMovies.size >= WINTER_EPIC_MIN_COUNT) {
        val longest = longMovies.maxBy { it.durationMs }
        val sample = longMovies.sortedByDescending { it.durationMs }.map { it.title }.distinct().take(HIGHLIGHTS_MAX_SAMPLE_TITLES)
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
            val sample = fantasySciFi.map { it.title }.distinct().take(HIGHLIGHTS_MAX_SAMPLE_TITLES)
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

internal fun detectFestiveFavorites(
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

internal fun detectCozyGenreCandidate(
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
    val sample = ranked.map { displayTitleOf(it.value) }.distinct().take(HIGHLIGHTS_MAX_SAMPLE_TITLES)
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


internal fun detectClosingYearGenre(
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
    val sample = map.values.map { displayTitleOf(it) }.distinct().take(HIGHLIGHTS_MAX_SAMPLE_TITLES)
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

internal fun detectSingleGenreTrackRecord(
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
    val sample = matchedByTitle.values.map { displayTitleOf(it) }.distinct().take(HIGHLIGHTS_MAX_SAMPLE_TITLES)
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

