package app.hononeko.miru.analytics.service

import app.hononeko.miru.analytics.patterns.EnrichedMediaMetadata
import app.hononeko.miru.analytics.patterns.MediaItemKey
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.domain.normalizeShowTitle
import app.hononeko.miru.persistence.model.MediaItemEnrichedMetadataRecord
import app.hononeko.miru.persistence.model.MovieTargetLookup
import app.hononeko.miru.persistence.model.PersonalPatternPlayRow
import app.hononeko.miru.persistence.model.PriorMediaPlayRow
import app.hononeko.miru.persistence.model.ShowTargetLookup
import app.hononeko.miru.persistence.repository.MediaGraphReadRepository
import arrow.core.Either
import arrow.core.raise.either

private data class MetadataPlayDescriptor(
    val serverId: String,
    val ratingKey: String,
    val grandparentRatingKey: String?,
    val mediaType: String,
    val title: String,
    val grandparentTitle: String?,
    val year: Int?,
)

/**
 * Loads enriched metadata (`genres`, `directors`, `cast`, `studio`) for pattern detectors.
 *
 * Lookup tiers:
 * 1. Direct `(serverId, ratingKey)` and `(serverId, grandparentRatingKey)` lookup in `media_items_cache`.
 * 2. Show-level cached episode metadata by `(serverId, grandparentRatingKey)` when an episode's own key is missing.
 * 3. Canonical Media Graph fallback (`resolveLiveMovieTargets` / `resolveLiveShowTargets`) for replaced,
 *    upgraded, cross-server, or imported history items whose original `ratingKey` is no longer live.
 */
internal suspend fun loadEnrichedMetadataForPlays(
    libraryRepository: MediaGraphReadRepository?,
    plays: List<PersonalPatternPlayRow>,
    priorPlays: List<PriorMediaPlayRow> = emptyList(),
): Either<MiruError.PersistenceError, Map<MediaItemKey, EnrichedMediaMetadata>> {
    val repo = libraryRepository ?: return Either.Right(emptyMap())
    if (plays.isEmpty() && priorPlays.isEmpty()) return Either.Right(emptyMap())

    val descriptors = buildPlayDescriptors(plays, priorPlays)
    if (descriptors.isEmpty()) return Either.Right(emptyMap())

    return either {
        val result = LinkedHashMap<MediaItemKey, EnrichedMediaMetadata>()
        val directKeys = LinkedHashSet<Pair<String, String>>()
        val showGpKeys = LinkedHashSet<Pair<String, String>>()

        for (desc in descriptors) {
            directKeys += desc.serverId to desc.ratingKey
            desc.grandparentRatingKey?.let { gpKey ->
                directKeys += desc.serverId to gpKey
                if (desc.mediaType.equals("episode", ignoreCase = true)) {
                    showGpKeys += desc.serverId to gpKey
                }
            }
        }

        val directRaw = repo.findEnrichedMetadata(directKeys).bind()
        for ((key, record) in directRaw) {
            result[MediaItemKey(key.first, key.second)] = record.toEnrichedMediaMetadata()
        }

        val missingShowGpKeys = showGpKeys.filterTo(LinkedHashSet()) { (sid, gp) -> MediaItemKey(sid, gp) !in result }
        if (missingShowGpKeys.isNotEmpty()) {
            val showRaw = repo.findShowEnrichedMetadata(missingShowGpKeys).bind()
            for ((key, record) in showRaw) {
                result.putIfAbsent(MediaItemKey(key.first, key.second), record.toEnrichedMediaMetadata())
            }
        }

        resolveFallbackMetadataViaMediaGraph(repo, descriptors, result).bind()
        result
    }
}

private data class UnresolvedMediaLookups(
    val movies: Map<MovieTargetLookup, Set<MediaItemKey>>,
    val shows: Map<ShowTargetLookup, Set<MediaItemKey>>,
)

private suspend fun resolveFallbackMetadataViaMediaGraph(
    repo: MediaGraphReadRepository,
    descriptors: List<MetadataPlayDescriptor>,
    result: MutableMap<MediaItemKey, EnrichedMediaMetadata>,
): Either<MiruError.PersistenceError, Unit> =
    either {
        val lookups = collectUnresolvedLookups(descriptors, result)
        if (lookups.movies.isNotEmpty()) {
            resolveMovieFallbackMetadata(repo, lookups.movies, result).bind()
        }
        if (lookups.shows.isNotEmpty()) {
            resolveShowFallbackMetadata(repo, lookups.shows, result).bind()
        }
    }

private fun collectUnresolvedLookups(
    descriptors: List<MetadataPlayDescriptor>,
    resolved: Map<MediaItemKey, EnrichedMediaMetadata>,
): UnresolvedMediaLookups {
    val movieLookups = LinkedHashMap<MovieTargetLookup, MutableSet<MediaItemKey>>()
    val showLookups = LinkedHashMap<ShowTargetLookup, MutableSet<MediaItemKey>>()

    for (desc in descriptors) {
        val primaryKey = MediaItemKey(desc.serverId, desc.ratingKey)
        val gpKey = desc.grandparentRatingKey?.let { MediaItemKey(desc.serverId, it) }
        if (primaryKey in resolved || (gpKey != null && gpKey in resolved)) continue

        if (desc.mediaType.equals("movie", ignoreCase = true)) {
            val lookup =
                MovieTargetLookup(
                    preferredServerId = desc.serverId,
                    ratingKey = desc.ratingKey,
                    title = desc.title,
                    year = desc.year,
                )
            movieLookups.getOrPut(lookup) { LinkedHashSet() } += primaryKey
        } else if (desc.mediaType.equals("episode", ignoreCase = true)) {
            val lookup =
                ShowTargetLookup(
                    preferredServerId = desc.serverId,
                    ratingKey = desc.grandparentRatingKey ?: desc.ratingKey,
                    title = normalizeShowTitle(desc.grandparentTitle, desc.title),
                )
            val targetKeys = showLookups.getOrPut(lookup) { LinkedHashSet() }
            targetKeys += primaryKey
            if (gpKey != null) targetKeys += gpKey
        }
    }
    return UnresolvedMediaLookups(movies = movieLookups, shows = showLookups)
}

private suspend fun resolveMovieFallbackMetadata(
    repo: MediaGraphReadRepository,
    movieLookups: Map<MovieTargetLookup, Set<MediaItemKey>>,
    result: MutableMap<MediaItemKey, EnrichedMediaMetadata>,
): Either<MiruError.PersistenceError, Unit> =
    either {
        val resolvedMovies = repo.resolveLiveMovieTargets(movieLookups.keys, scopeServerId = null).bind()
        val liveMovieKeys =
            resolvedMovies.values
                .mapTo(LinkedHashSet()) { it.serverId to it.ratingKey }
                .filterTo(LinkedHashSet()) { (sid, rk) -> MediaItemKey(sid, rk) !in result }
        val liveMovieMeta =
            if (liveMovieKeys.isNotEmpty()) repo.findEnrichedMetadata(liveMovieKeys).bind() else emptyMap()

        for ((lookup, originKeys) in movieLookups) {
            val target = resolvedMovies[lookup] ?: continue
            val meta =
                result[MediaItemKey(target.serverId, target.ratingKey)]
                    ?: liveMovieMeta[target.serverId to target.ratingKey]?.toEnrichedMediaMetadata()
                    ?: continue
            for (originKey in originKeys) {
                result.putIfAbsent(originKey, meta)
            }
        }
    }

private suspend fun resolveShowFallbackMetadata(
    repo: MediaGraphReadRepository,
    showLookups: Map<ShowTargetLookup, Set<MediaItemKey>>,
    result: MutableMap<MediaItemKey, EnrichedMediaMetadata>,
): Either<MiruError.PersistenceError, Unit> =
    either {
        val resolvedShows = repo.resolveLiveShowTargets(showLookups.keys, scopeServerId = null).bind()
        val liveShowKeys =
            resolvedShows.values
                .mapTo(LinkedHashSet()) { it.serverId to it.ratingKey }
                .filterTo(LinkedHashSet()) { (sid, rk) -> MediaItemKey(sid, rk) !in result }
        val liveShowMeta =
            if (liveShowKeys.isNotEmpty()) repo.findShowEnrichedMetadata(liveShowKeys).bind() else emptyMap()
        val missingLiveShowKeys = liveShowKeys.filterTo(LinkedHashSet()) { it !in liveShowMeta }
        val directShowMeta =
            if (missingLiveShowKeys.isNotEmpty()) repo.findEnrichedMetadata(missingLiveShowKeys).bind() else emptyMap()

        for ((lookup, originKeys) in showLookups) {
            val target = resolvedShows[lookup] ?: continue
            val targetPair = target.serverId to target.ratingKey
            val meta =
                result[MediaItemKey(target.serverId, target.ratingKey)]
                    ?: liveShowMeta[targetPair]?.toEnrichedMediaMetadata()
                    ?: directShowMeta[targetPair]?.toEnrichedMediaMetadata()
                    ?: continue
            for (originKey in originKeys) {
                result.putIfAbsent(originKey, meta)
            }
        }
    }

private fun buildPlayDescriptors(
    plays: List<PersonalPatternPlayRow>,
    priorPlays: List<PriorMediaPlayRow>,
): List<MetadataPlayDescriptor> {
    val descriptors = ArrayList<MetadataPlayDescriptor>(plays.size + priorPlays.size)
    for (play in plays) {
        val serverId = play.serverId.trim()
        val ratingKey = play.ratingKey.trim()
        if (serverId.isEmpty() || ratingKey.isEmpty()) continue
        descriptors +=
            MetadataPlayDescriptor(
                serverId = serverId,
                ratingKey = ratingKey,
                grandparentRatingKey = play.grandparentRatingKey?.trim()?.takeIf { it.isNotEmpty() },
                mediaType = play.mediaType,
                title = play.title,
                grandparentTitle = play.grandparentTitle,
                year = play.year,
            )
    }
    for (prior in priorPlays) {
        val serverId = prior.serverId?.trim()?.takeIf { it.isNotEmpty() } ?: continue
        val ratingKey = prior.ratingKey?.trim()?.takeIf { it.isNotEmpty() } ?: continue
        descriptors +=
            MetadataPlayDescriptor(
                serverId = serverId,
                ratingKey = ratingKey,
                grandparentRatingKey = prior.grandparentRatingKey?.trim()?.takeIf { it.isNotEmpty() },
                mediaType = prior.mediaType,
                title = prior.title,
                grandparentTitle = prior.grandparentTitle,
                year = prior.year,
            )
    }
    return descriptors
}

private fun MediaItemEnrichedMetadataRecord.toEnrichedMediaMetadata(): EnrichedMediaMetadata =
    EnrichedMediaMetadata(
        genres = genres,
        directors = directors,
        cast = cast,
        studio = studio,
    )
