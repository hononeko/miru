package app.hononeko.miru.analytics.patterns

import app.hononeko.miru.analytics.rollup.normalizeMovieKey
import app.hononeko.miru.analytics.rollup.normalizeShowTitle
import app.hononeko.miru.persistence.model.PriorMediaPlayRow
import kotlin.math.roundToInt

private const val DIRECTOR_MIN_MOVIES = 3
private const val DIRECTOR_BASE_SCORE = 74.0
private const val DIRECTOR_EXTRA_MOVIE_BONUS = 3.5
private const val DIRECTOR_MAX_SCORE = 86.0

private const val GENRE_MIN_TITLES = 5
private const val SIGNATURE_GENRE_BASE_SCORE = 64.0
private const val SIGNATURE_GENRE_EXTRA_TITLE_BONUS = 1.5
private const val SIGNATURE_GENRE_MAX_SCORE = 74.0

private const val GENRE_SHIFT_MIN_DELTA_PCT = 10.0
private const val GENRE_SHIFT_BASE_SCORE = 76.0
private const val GENRE_SHIFT_DELTA_BONUS = 0.4
private const val GENRE_SHIFT_MAX_SCORE = 84.0
private const val PERCENT_SCALE = 100.0

private const val ACTOR_MIN_MOVIES = 4
private const val ACTOR_BASE_SCORE = 72.0
private const val ACTOR_EXTRA_MOVIE_BONUS = 3.0
private const val ACTOR_MAX_SCORE = 84.0

private const val STUDIO_MIN_TITLES = 4
private const val STUDIO_BASE_SCORE = 68.0
private const val STUDIO_EXTRA_TITLE_BONUS = 2.5
private const val STUDIO_MAX_SCORE = 80.0

private const val MAX_SAMPLE_TITLES = 3

private data class MetadataGroupBucket(
    val displayName: String,
    val titles: MutableList<CompletedTitleAggregate> = ArrayList(),
) {
    fun totalWatchDurationSec(): Long = titles.sumOf { it.totalWatchDurationSec }

    fun representativeTitle(): CompletedTitleAggregate =
        titles.maxWith(
            compareBy<CompletedTitleAggregate> { it.totalWatchDurationSec }
                .thenByDescending { it.title.lowercase() },
        )

    fun topTitleNames(): List<String> =
        titles
            .sortedWith(
                compareByDescending<CompletedTitleAggregate> { it.totalWatchDurationSec }
                    .thenBy { it.title.lowercase() },
            ).map { it.title }
            .distinct()
            .take(MAX_SAMPLE_TITLES)
}

internal fun resolveTitleEnrichedMetadata(
    title: CompletedTitleAggregate,
    enrichedMetadata: Map<MediaItemKey, EnrichedMediaMetadata>,
): EnrichedMediaMetadata? {
    if (enrichedMetadata.isEmpty()) return null
    val isShow = title.mediaType.equals("show", ignoreCase = true)
    if (isShow) {
        for (play in title.plays.asReversed()) {
            val gpKey = play.grandparentRatingKey?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            enrichedMetadata[MediaItemKey(play.serverId, gpKey)]?.let { return it }
        }
    }
    for (play in title.plays.asReversed()) {
        enrichedMetadata[MediaItemKey(play.serverId, play.ratingKey)]?.let { return it }
    }
    return null
}

private fun resolvePriorPlayEnrichedMetadata(
    play: PriorMediaPlayRow,
    enrichedMetadata: Map<MediaItemKey, EnrichedMediaMetadata>,
): EnrichedMediaMetadata? {
    val serverId = play.serverId?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    if (play.mediaType.equals("episode", ignoreCase = true)) {
        val gpKey = play.grandparentRatingKey?.trim()?.takeIf { it.isNotEmpty() }
        if (gpKey != null) {
            enrichedMetadata[MediaItemKey(serverId, gpKey)]?.let { return it }
        }
    }
    val ratingKey = play.ratingKey?.trim()?.takeIf { it.isNotEmpty() } ?: return null
    return enrichedMetadata[MediaItemKey(serverId, ratingKey)]
}

private fun selectTopBucket(
    buckets: Map<String, MetadataGroupBucket>,
    minCount: Int,
): Pair<String, MetadataGroupBucket>? =
    buckets.entries
        .filter { it.value.titles.size >= minCount }
        .maxWithOrNull(
            compareBy<Map.Entry<String, MetadataGroupBucket>> { it.value.titles.size }
                .thenBy { it.value.totalWatchDurationSec() }
                .thenByDescending { it.key },
        )?.let { it.key to it.value }

private fun normalizeTagKey(raw: String): String =
    raw.trim().lowercase().replace(Regex("[^a-z0-9]+"), "_").trim('_')

/** Metadata detector: >= 3 distinct completed movies by the same director in the year. */
object DirectorObsessionDetector : WrappedPatternDetector {
    override fun detect(ctx: WrappedPatternContext): List<WrappedPatternCandidate> {
        if (ctx.enrichedMetadata.isEmpty() || ctx.completedMovies.size < DIRECTOR_MIN_MOVIES) return emptyList()
        val byDirector = LinkedHashMap<String, MetadataGroupBucket>()
        for (movie in ctx.completedMovies) {
            val metadata = resolveTitleEnrichedMetadata(movie, ctx.enrichedMetadata) ?: continue
            val seenForMovie = HashSet<String>()
            for (rawDirector in metadata.directors) {
                val display = rawDirector.trim()
                if (display.isEmpty()) continue
                val key = display.lowercase()
                if (!seenForMovie.add(key)) continue
                byDirector.getOrPut(key) { MetadataGroupBucket(display) }.titles += movie
            }
        }
        val (directorKey, bucket) = selectTopBucket(byDirector, DIRECTOR_MIN_MOVIES) ?: return emptyList()
        val count = bucket.titles.size
        val score =
            (DIRECTOR_BASE_SCORE + (count - DIRECTOR_MIN_MOVIES) * DIRECTOR_EXTRA_MOVIE_BONUS)
                .coerceAtMost(DIRECTOR_MAX_SCORE)
        val sampleTitles = bucket.topTitleNames().joinToString(", ")
        val rep = bucket.representativeTitle()
        return listOf(
            WrappedPatternCandidate(
                id = "director_obsession:${normalizeTagKey(directorKey)}",
                kind = "director_obsession",
                family = PatternFamily.LIBRARY_ERA,
                eyebrow = "Director",
                surpriseScore = score,
                headline = "Director Spotlight: ${bucket.displayName}",
                subtitle = "Watched $count ${bucket.displayName} films including $sampleTitles",
                metricLabel = "$count films",
                mediaRef = rep.toMediaRef(),
                dedupeKey = "director:$directorKey",
            ),
        )
    }
}

/**
 * Metadata detector: Top genre across >= 5 distinct completed titles (movies & shows), upgrading to
 * `genre_shift` when prior-year enriched metadata shows a notable shift from a different dominant genre.
 */
object SignatureGenreDetector : WrappedPatternDetector {
    override fun detect(ctx: WrappedPatternContext): List<WrappedPatternCandidate> {
        if (ctx.enrichedMetadata.isEmpty()) return emptyList()
        val allCompleted = ctx.completedMovies + ctx.completedShows
        if (allCompleted.size < GENRE_MIN_TITLES) return emptyList()

        val byGenre = LinkedHashMap<String, MetadataGroupBucket>()
        var taggedTitlesCount = 0
        for (title in allCompleted) {
            val metadata = resolveTitleEnrichedMetadata(title, ctx.enrichedMetadata) ?: continue
            val cleanedGenres = metadata.genres.map { it.trim() }.filter { it.isNotEmpty() }
            if (cleanedGenres.isEmpty()) continue
            taggedTitlesCount++
            val seenForTitle = HashSet<String>()
            for (genre in cleanedGenres) {
                val key = genre.lowercase()
                if (!seenForTitle.add(key)) continue
                byGenre.getOrPut(key) { MetadataGroupBucket(genre) }.titles += title
            }
        }
        val (currentTopKey, currentTopBucket) = selectTopBucket(byGenre, GENRE_MIN_TITLES) ?: return emptyList()
        val currentCount = currentTopBucket.titles.size
        val currentSharePct = (currentCount.toDouble() / taggedTitlesCount.toDouble()) * PERCENT_SCALE

        detectGenreShift(
            ctx = ctx,
            currentTopKey = currentTopKey,
            currentTopBucket = currentTopBucket,
            currentSharePct = currentSharePct,
        )?.let { return listOf(it) }

        val score =
            (SIGNATURE_GENRE_BASE_SCORE + (currentCount - GENRE_MIN_TITLES) * SIGNATURE_GENRE_EXTRA_TITLE_BONUS)
                .coerceAtMost(SIGNATURE_GENRE_MAX_SCORE)
        val roundedPct = currentSharePct.roundToInt()
        val rep = currentTopBucket.representativeTitle()
        return listOf(
            WrappedPatternCandidate(
                id = "signature_genre:${normalizeTagKey(currentTopKey)}",
                kind = "signature_genre",
                family = PatternFamily.LIBRARY_ERA,
                eyebrow = "Genre",
                surpriseScore = score,
                headline = "Signature Genre: ${currentTopBucket.displayName}",
                subtitle =
                    "$currentCount of your $taggedTitlesCount genre-tagged titles were " +
                        "${currentTopBucket.displayName} ($roundedPct%)",
                metricLabel = "${currentTopBucket.displayName} • $currentCount titles",
                mediaRef = rep.toMediaRef(),
                dedupeKey = "genre:$currentTopKey",
            ),
        )
    }

    private fun detectGenreShift(
        ctx: WrappedPatternContext,
        currentTopKey: String,
        currentTopBucket: MetadataGroupBucket,
        currentSharePct: Double,
    ): WrappedPatternCandidate? {
        if (ctx.priorPlays.isEmpty()) return null
        val priorGenresByTitle = LinkedHashMap<String, Pair<String, Set<String>>>()
        val displayNames = HashMap<String, String>()
        for (play in ctx.priorPlays) {
            if (!play.isWatched) continue
            val metadata = resolvePriorPlayEnrichedMetadata(play, ctx.enrichedMetadata) ?: continue
            val cleaned = metadata.genres.map { it.trim() }.filter { it.isNotEmpty() }
            if (cleaned.isEmpty()) continue
            val titleKey = priorTitleKey(play) ?: continue
            val normalizedSet =
                cleaned.mapTo(LinkedHashSet()) { genre ->
                    val key = genre.lowercase()
                    displayNames.putIfAbsent(key, genre)
                    key
                }
            priorGenresByTitle.putIfAbsent(titleKey, titleKey to normalizedSet)
        }
        val priorTaggedCount = priorGenresByTitle.size
        if (priorTaggedCount < GENRE_MIN_TITLES) return null

        val priorCounts = HashMap<String, Int>()
        for ((_, genres) in priorGenresByTitle.values) {
            for (genreKey in genres) {
                priorCounts[genreKey] = (priorCounts[genreKey] ?: 0) + 1
            }
        }
        val priorTop =
            priorCounts.entries
                .filter { it.value >= GENRE_MIN_TITLES }
                .maxWithOrNull(compareBy<Map.Entry<String, Int>> { it.value }.thenByDescending { it.key })
                ?: return null
        if (priorTop.key == currentTopKey) return null

        val priorShareOfCurrentGenrePct =
            ((priorCounts[currentTopKey] ?: 0).toDouble() / priorTaggedCount.toDouble()) * PERCENT_SCALE
        val deltaPct = currentSharePct - priorShareOfCurrentGenrePct
        if (deltaPct < GENRE_SHIFT_MIN_DELTA_PCT) return null

        val priorTopName = displayNames[priorTop.key] ?: priorTop.key
        val score =
            (GENRE_SHIFT_BASE_SCORE + (deltaPct - GENRE_SHIFT_MIN_DELTA_PCT) * GENRE_SHIFT_DELTA_BONUS)
                .coerceAtMost(GENRE_SHIFT_MAX_SCORE)
        val rep = currentTopBucket.representativeTitle()
        return WrappedPatternCandidate(
            id = "genre_shift:${normalizeTagKey(priorTop.key)}_to_${normalizeTagKey(currentTopKey)}",
            kind = "genre_shift",
            family = PatternFamily.MULTI_YEAR,
            eyebrow = "Mood Shift",
            surpriseScore = score,
            headline = "Genre Shift: ${currentTopBucket.displayName}",
            subtitle =
                "Shifted from $priorTopName in prior years to ${currentTopBucket.displayName} " +
                    "(${currentTopBucket.titles.size} titles, ${currentSharePct.roundToInt()}%)",
            metricLabel = "$priorTopName → ${currentTopBucket.displayName}",
            mediaRef = rep.toMediaRef(),
            dedupeKey = "genre:$currentTopKey",
        )
    }

    private fun priorTitleKey(play: PriorMediaPlayRow): String? =
        when {
            play.mediaType.equals("movie", ignoreCase = true) -> "movie:${normalizeMovieKey(play.title, play.year)}"
            play.mediaType.equals("episode", ignoreCase = true) ->
                "show:${normalizeShowTitle(play.grandparentTitle, play.title).lowercase()}"
            else -> null
        }
}

/** Metadata detector: Same top-billed cast member appearing across >= 4 distinct completed movies in the year. */
object FrequentFaceDetector : WrappedPatternDetector {
    override fun detect(ctx: WrappedPatternContext): List<WrappedPatternCandidate> {
        if (ctx.enrichedMetadata.isEmpty() || ctx.completedMovies.size < ACTOR_MIN_MOVIES) return emptyList()
        val byActor = LinkedHashMap<String, MetadataGroupBucket>()
        for (movie in ctx.completedMovies) {
            val metadata = resolveTitleEnrichedMetadata(movie, ctx.enrichedMetadata) ?: continue
            val seenForMovie = HashSet<String>()
            for (rawActor in metadata.cast) {
                val display = rawActor.trim()
                if (display.isEmpty()) continue
                val key = display.lowercase()
                if (!seenForMovie.add(key)) continue
                byActor.getOrPut(key) { MetadataGroupBucket(display) }.titles += movie
            }
        }
        val (actorKey, bucket) = selectTopBucket(byActor, ACTOR_MIN_MOVIES) ?: return emptyList()
        val count = bucket.titles.size
        val score =
            (ACTOR_BASE_SCORE + (count - ACTOR_MIN_MOVIES) * ACTOR_EXTRA_MOVIE_BONUS)
                .coerceAtMost(ACTOR_MAX_SCORE)
        val sampleTitles = bucket.topTitleNames().joinToString(", ")
        val rep = bucket.representativeTitle()
        return listOf(
            WrappedPatternCandidate(
                id = "frequent_face:${normalizeTagKey(actorKey)}",
                kind = "frequent_face",
                family = PatternFamily.LIBRARY_ERA,
                eyebrow = "Actor",
                surpriseScore = score,
                headline = "Frequent Face: ${bucket.displayName}",
                subtitle = "Appeared in $count movies you watched including $sampleTitles",
                metricLabel = "$count movies",
                mediaRef = rep.toMediaRef(),
                dedupeKey = "actor:$actorKey",
            ),
        )
    }
}

/** Metadata detector: Same studio/network across >= 4 distinct completed titles in the year. */
object StudioAffinityDetector : WrappedPatternDetector {
    override fun detect(ctx: WrappedPatternContext): List<WrappedPatternCandidate> {
        if (ctx.enrichedMetadata.isEmpty()) return emptyList()
        val allCompleted = ctx.completedMovies + ctx.completedShows
        if (allCompleted.size < STUDIO_MIN_TITLES) return emptyList()

        val byStudio = LinkedHashMap<String, MetadataGroupBucket>()
        for (title in allCompleted) {
            val metadata = resolveTitleEnrichedMetadata(title, ctx.enrichedMetadata) ?: continue
            val display = metadata.studio?.trim()?.takeIf { it.isNotEmpty() } ?: continue
            val key = display.lowercase()
            byStudio.getOrPut(key) { MetadataGroupBucket(display) }.titles += title
        }
        val (studioKey, bucket) = selectTopBucket(byStudio, STUDIO_MIN_TITLES) ?: return emptyList()
        val count = bucket.titles.size
        val score =
            (STUDIO_BASE_SCORE + (count - STUDIO_MIN_TITLES) * STUDIO_EXTRA_TITLE_BONUS)
                .coerceAtMost(STUDIO_MAX_SCORE)
        val sampleTitles = bucket.topTitleNames().joinToString(", ")
        val rep = bucket.representativeTitle()
        return listOf(
            WrappedPatternCandidate(
                id = "studio_affinity:${normalizeTagKey(studioKey)}",
                kind = "studio_affinity",
                family = PatternFamily.LIBRARY_ERA,
                eyebrow = "Studio",
                surpriseScore = score,
                headline = "Studio Affinity: ${bucket.displayName}",
                subtitle = "$count titles from ${bucket.displayName} including $sampleTitles",
                metricLabel = "$count titles",
                mediaRef = rep.toMediaRef(),
                dedupeKey = "studio:$studioKey",
            ),
        )
    }
}
