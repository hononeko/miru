package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.CanonicalMediaGuidMatchRecord
import app.hononeko.miru.persistence.model.GrandparentItemRecord
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaItemEnrichedMetadataRecord
import app.hononeko.miru.persistence.model.MediaItemHistoryHydrationRecord
import app.hononeko.miru.persistence.model.MovieTargetLookup
import app.hononeko.miru.persistence.model.ResolvedMediaTarget
import app.hononeko.miru.persistence.model.ShowTargetLookup
import app.hononeko.miru.persistence.model.TrackTargetLookup
import arrow.core.Either

const val DEFAULT_HYDRATION_CHUNK_SIZE = 2_000

/**
 * Narrow CQRS read port for the Canonical Media Graph, cached media hierarchy lookups, availability
 * resolution, live target resolution, enriched metadata hydration, and chunked history hydration.
 */
interface MediaGraphReadRepository {
    /** The shows of episodes and artists of tracks with the [ratingKeys], by the rating key of the episode or track. */
    suspend fun findGrandparentKeys(
        serverId: String,
        ratingKeys: Set<String>,
    ): Either<MiruError.PersistenceError, Map<String, String>>

    /** Batch lookup of `grandparent_rating_key` across servers for `(serverId, ratingKey)` pairs. */
    suspend fun findGrandparentKeysForItems(
        keys: Set<Pair<String, String>>,
    ): Either<MiruError.PersistenceError, Map<Pair<String, String>, String>>

    /** Cached leaf `rating_key` values whose `grandparent_rating_key` is in [grandparentRatingKeys], optionally scoped by [serverId]. */
    suspend fun findLeafRatingKeysByGrandparentKeys(
        serverId: String? = null,
        grandparentRatingKeys: Set<String>,
    ): Either<MiruError.PersistenceError, Set<String>>

    /** Subset of [grandparentRatingKeys] that have at least one cached child item in `media_items_cache` for [serverId]. */
    suspend fun findCachedGrandparentKeys(
        serverId: String,
        grandparentRatingKeys: Set<String>,
    ): Either<MiruError.PersistenceError, Set<String>>

    /** Every show and artist that has cached items. */
    suspend fun findGrandparents(
        serverId: String,
    ): Either<MiruError.PersistenceError, List<GrandparentItemRecord>>

    /**
     * The cached show/artist entries for [grandparentRatingKey], plus any sibling entries on [serverId] sharing the
     * same grandparent title (for ambiguity checks). Returns an empty list when [grandparentRatingKey] is not a
     * grandparent (e.g., a movie), avoiding a full scan of `media_items_cache`.
     */
    suspend fun findGrandparentsForRatingKey(
        serverId: String,
        grandparentRatingKey: String,
    ): Either<MiruError.PersistenceError, List<GrandparentItemRecord>>

    /**
     * Cached leaf items (e.g. episodes of a show or tracks of an artist) belonging to [grandparentRatingKey] on
     * [serverId], excluding sections in `server_excluded_libraries`, optionally scoped to [allowedSectionKeys], and
     * ordered by `(parent_index ASC NULLS LAST, media_index ASC NULLS LAST, title ASC, rating_key ASC)`.
     */
    suspend fun findCachedChildrenByGrandparent(
        serverId: String,
        grandparentRatingKey: String,
        mediaType: String,
        allowedSectionKeys: Set<String>? = null,
        limit: Int = 5_001,
    ): Either<MiruError.PersistenceError, List<MediaItemCacheRecord>>

    /**
     * Batch availability check against `media_items_cache` for `(serverId, ratingKey)` pairs.
     *
     * Returns a map containing:
     * - `true` when `rating_key` or `grandparent_rating_key` exists in `media_items_cache` for the server (or any
     *   server when `serverId` is `null`),
     * - `false` when the relevant server(s) have completed a deep library sync and the key is absent,
     * - no entry (`null` on lookup) when sync completeness cannot be established, avoiding false positives.
     */
    suspend fun findMediaAvailability(
        keys: Set<Pair<String?, String>>,
    ): Either<MiruError.PersistenceError, Map<Pair<String?, String>, Boolean>>

    suspend fun resolveLiveShowTargets(
        lookups: Collection<ShowTargetLookup>,
        scopeServerId: String? = null,
    ): Either<MiruError.PersistenceError, Map<ShowTargetLookup, ResolvedMediaTarget>>

    suspend fun resolveLiveMovieTargets(
        lookups: Collection<MovieTargetLookup>,
        scopeServerId: String? = null,
    ): Either<MiruError.PersistenceError, Map<MovieTargetLookup, ResolvedMediaTarget>>

    suspend fun resolveLiveTrackTargets(
        lookups: Collection<TrackTargetLookup>,
        scopeServerId: String? = null,
    ): Either<MiruError.PersistenceError, Map<TrackTargetLookup, ResolvedMediaTarget>>

    /**
     * Loads enriched metadata (`genres`, `directors`, `cast`, `studio`) from `media_items_cache`
     * for the requested `(serverId, ratingKey)` pairs.
     */
    suspend fun findEnrichedMetadata(
        keys: Set<Pair<String, String>>,
    ): Either<MiruError.PersistenceError, Map<Pair<String, String>, MediaItemEnrichedMetadataRecord>>

    /**
     * Loads show-level enriched metadata (`genres`, `directors`, `cast`, `studio`) from cached episodes
     * in `media_items_cache` for the requested `(serverId, grandparentRatingKey)` pairs.
     */
    suspend fun findShowEnrichedMetadata(
        keys: Set<Pair<String, String>>,
    ): Either<MiruError.PersistenceError, Map<Pair<String, String>, MediaItemEnrichedMetadataRecord>>

    /**
     * Resolves a canonical external provider GUID (`tmdb://`, `tvdb://`, `imdb://`, `mbid://`) via the
     * Canonical Media Graph (`media_entity_guids` + `media_entities` + `media_entity_keys`), optionally
     * filtered to a single [mediaType] and/or [serverId].
     */
    suspend fun findMediaByExternalGuid(
        providerGuid: String,
        mediaType: String? = null,
        serverId: String? = null,
    ): Either<MiruError.PersistenceError, List<CanonicalMediaGuidMatchRecord>>

    /**
     * Batch-resolves canonical external provider GUIDs (`tmdb://`, `tvdb://`, etc.) for a given
     * [mediaType] (`movie` or `show`) into their Canonical Media Graph `entity_id`.
     */
    suspend fun resolveMediaEntityIdsByExternalGuids(
        mediaType: String,
        providerGuids: Collection<String>,
    ): Either<MiruError.PersistenceError, Map<String, Long>>

    /**
     * Batch-resolves media server `rating_key` values for a given [mediaType] (`movie` or `show`)
     * into their Canonical Media Graph `entity_id`, preferring live entries deterministically.
     */
    suspend fun resolveMediaEntityIdsByRatingKeys(
        mediaType: String,
        ratingKeys: Collection<String>,
    ): Either<MiruError.PersistenceError, Map<String, Long>>

    /**
     * Streams lightweight hydration metadata across all cached items in `media_items_cache` for
     * [serverId] in bounded keyset-paginated chunks of size [chunkSize] (ADR-004).
     */
    suspend fun forEachHistoryHydrationByServer(
        serverId: String,
        chunkSize: Int = DEFAULT_HYDRATION_CHUNK_SIZE,
        onChunk: (List<MediaItemHistoryHydrationRecord>) -> Unit,
    ): Either<MiruError.PersistenceError, Unit>

    /**
     * Loads a lightweight `ratingKey -> hydration metadata` map across all cached items in
     * `media_items_cache` for [serverId] using bounded keyset-paginated reads (ADR-004).
     */
    suspend fun findHistoryHydrationByServer(
        serverId: String,
        chunkSize: Int = DEFAULT_HYDRATION_CHUNK_SIZE,
    ): Either<MiruError.PersistenceError, Map<String, MediaItemHistoryHydrationRecord>>

    /**
     * Batch-loads lightweight hydration metadata from `media_items_cache` for only the specified
     * [ratingKeys] on [serverId], avoiding full-table retention during streaming history imports.
     */
    suspend fun findHistoryHydrationByRatingKeys(
        serverId: String,
        ratingKeys: Collection<String>,
    ): Either<MiruError.PersistenceError, Map<String, MediaItemHistoryHydrationRecord>> {
        val normalizedServerId = serverId.trim()
        val uniqueKeys = ratingKeys.mapNotNullTo(LinkedHashSet()) { it.trim().takeIf(String::isNotEmpty) }
        if (normalizedServerId.isEmpty() || uniqueKeys.isEmpty()) return Either.Right(emptyMap())
        return findHistoryHydrationByServer(normalizedServerId).map { all ->
            all.filterKeys { it in uniqueKeys }
        }
    }
}
