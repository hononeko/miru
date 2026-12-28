package app.hononeko.miru.service

import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.BoundedTtlCache
import app.hononeko.miru.domain.MediaPlaybackSemantics
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.ResolvedLibraryAccess
import app.hononeko.miru.persistence.repository.ActiveSessionRepository
import app.hononeko.miru.persistence.repository.HistoryReadRepository
import app.hononeko.miru.persistence.repository.LibraryAccessRepository
import app.hononeko.miru.persistence.repository.LibraryCatalogRepository
import app.hononeko.miru.persistence.repository.LibraryRepository
import app.hononeko.miru.persistence.repository.UserRepository
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.util.concurrent.ConcurrentHashMap

/**
 * Enforces per-principal library-section access permissions for direct media metadata and artwork lookups.
 *
 * `ADMIN` principals always bypass section restrictions; `USER` principals fail closed when unlinked
 * or when their linked Plex shares omit the media item's library section.
 */
class MediaSectionAccessChecker(
    private val libraryAccessRepository: LibraryAccessRepository?,
    private val libraryCatalogRepository: LibraryCatalogRepository?,
    private val adapterResolver: ServerAdapterResolver,
    clock: () -> Long = System::currentTimeMillis,
    cacheTtlMs: Long = DEFAULT_CACHE_TTL_MS,
    maxCacheEntries: Int = DEFAULT_MAX_CACHE_ENTRIES,
    private val isCacheActive: () -> Boolean = { true },
    private val userRepository: UserRepository? = null,
    private val ownsLiveTvRatingKey: (suspend (serverId: String?, ratingKey: String, userIds: Set<String>) -> Boolean)? = null,
) {
    constructor(
        libraryRepository: LibraryRepository?,
        adapterResolver: ServerAdapterResolver,
        clock: () -> Long = System::currentTimeMillis,
        cacheTtlMs: Long = DEFAULT_CACHE_TTL_MS,
        maxCacheEntries: Int = DEFAULT_MAX_CACHE_ENTRIES,
        isCacheActive: () -> Boolean = { true },
        userRepository: UserRepository? = null,
        ownsLiveTvRatingKey: (suspend (serverId: String?, ratingKey: String, userIds: Set<String>) -> Boolean)? = null,
    ) : this(
        libraryAccessRepository = libraryRepository,
        libraryCatalogRepository = libraryRepository,
        adapterResolver = adapterResolver,
        clock = clock,
        cacheTtlMs = cacheTtlMs,
        maxCacheEntries = maxCacheEntries,
        isCacheActive = isCacheActive,
        userRepository = userRepository,
        ownsLiveTvRatingKey = ownsLiveTvRatingKey,
    )

    constructor(
        libraryRepository: LibraryRepository?,
        adapter: MediaServerAdapter,
        clock: () -> Long = System::currentTimeMillis,
        cacheTtlMs: Long = DEFAULT_CACHE_TTL_MS,
        maxCacheEntries: Int = DEFAULT_MAX_CACHE_ENTRIES,
        isCacheActive: () -> Boolean = { true },
        userRepository: UserRepository? = null,
        ownsLiveTvRatingKey: (suspend (serverId: String?, ratingKey: String, userIds: Set<String>) -> Boolean)? = null,
    ) : this(
        libraryAccessRepository = libraryRepository,
        libraryCatalogRepository = libraryRepository,
        adapterResolver = ServerAdapterResolver.single(adapter),
        clock = clock,
        cacheTtlMs = cacheTtlMs,
        maxCacheEntries = maxCacheEntries,
        isCacheActive = isCacheActive,
        userRepository = userRepository,
        ownsLiveTvRatingKey = ownsLiveTvRatingKey,
    )

    private val sectionCache =
        BoundedTtlCache<String, String?>(
            maxEntries = maxCacheEntries,
            defaultTtlMs = cacheTtlMs,
            clock = clock,
            initialCapacity = INITIAL_CACHE_CAPACITY,
        )
    private val dbSectionKeysCache =
        BoundedTtlCache<String, Set<Pair<String, String>>>(
            maxEntries = maxCacheEntries,
            defaultTtlMs = cacheTtlMs,
            clock = clock,
            initialCapacity = INITIAL_CACHE_CAPACITY,
        )
    private val accessCache =
        BoundedTtlCache<Set<String>, ResolvedLibraryAccess>(
            maxEntries = MAX_ACCESS_CACHE_ENTRIES,
            defaultTtlMs = cacheTtlMs,
            clock = clock,
            initialCapacity = ACCESS_CACHE_INITIAL_CAPACITY,
        )
    private val knownSectionCache =
        BoundedTtlCache<Pair<String?, String>, List<LibrarySectionRecord>>(
            maxEntries = MAX_SECTION_META_ENTRIES,
            defaultTtlMs = cacheTtlMs,
            clock = clock,
            initialCapacity = ACCESS_CACHE_INITIAL_CAPACITY,
        )
    private val inFlightSectionLookups = ConcurrentHashMap<String, CompletableDeferred<Either<MiruError, String?>>>()

    fun invalidateCache() {
        sectionCache.clear()
        dbSectionKeysCache.clear()
        accessCache.clear()
        knownSectionCache.clear()
    }

    private fun <K : Any, V> getCached(
        cache: BoundedTtlCache<K, V>,
        key: K,
    ): BoundedTtlCache.Entry<V>? {
        if (!isCacheActive()) return null
        return cache.getEntry(key)
    }

    private fun <K : Any, V> putCached(
        cache: BoundedTtlCache<K, V>,
        key: K,
        value: V,
    ) {
        if (!isCacheActive()) return
        cache.put(key, value)
    }

    suspend fun requireAnyLibraryAccess(
        principal: MiruPrincipal,
        ratingKey: String,
    ): Either<MiruError, ResolvedLibraryAccess?> =
        either {
            if (principal.isAdmin()) {
                return@either null
            }
            val repo =
                libraryAccessRepository ?: raise(forbiddenError(ratingKey))
            if (principal.linkedMediaUserIds.isEmpty()) {
                raise(forbiddenError(ratingKey))
            }
            val accessKey = principal.linkedMediaUserIds.toSet()
            val access =
                getCached(accessCache, accessKey)?.value
                    ?: resolveEffectiveAccess(repo, accessKey).bind().also {
                        putCached(accessCache, accessKey, it)
                    }
            ensure(access.allLibrariesServerIds.isNotEmpty() || access.allowedSections.isNotEmpty()) {
                forbiddenError(ratingKey)
            }
            access
        }

    /**
     * Returns `true` when [principal] is linked to at least one media user that owns an active or
     * historical `live_tv` play matching [ratingKey] (optionally scoped to [serverId]).
     */
    suspend fun hasOwnLiveTvAccess(
        principal: MiruPrincipal,
        ratingKey: String,
        serverId: String? = null,
    ): Boolean {
        if (principal.isAdmin()) return true
        if (principal.linkedMediaUserIds.isEmpty()) return false
        val checker = ownsLiveTvRatingKey ?: return false
        val normalizedServerId = serverId?.trim()?.takeIf { it.isNotEmpty() }
        return checker(normalizedServerId, ratingKey, principal.linkedMediaUserIds)
    }

    suspend fun requireAccessForKnownSection(
        principal: MiruPrincipal,
        ratingKey: String,
        sectionKey: String?,
        preloadedAccess: ResolvedLibraryAccess? = null,
        serverId: String? = null,
    ): Either<MiruError, Unit> =
        either {
            if (principal.isAdmin()) {
                return@either
            }
            val normalizedSection = sectionKey?.trim()?.takeIf { it.isNotEmpty() }
            val access =
                preloadedAccess
                    ?: when (val result = requireAnyLibraryAccess(principal, ratingKey)) {
                        is Either.Right -> result.value ?: return@either
                        is Either.Left -> {
                            if (result.value is MiruError.Forbidden &&
                                normalizedSection == null &&
                                hasOwnLiveTvAccess(principal, ratingKey, serverId)
                            ) {
                                recordKnownSection(serverId = serverId, ratingKey = ratingKey, sectionKey = null)
                                return@either
                            }
                            raise(result.value)
                        }
                    }
            recordKnownSection(serverId = serverId, ratingKey = ratingKey, sectionKey = normalizedSection)
            val allowed =
                isSectionAccessible(access = access, sectionKey = normalizedSection, serverId = serverId).bind() ||
                    (normalizedSection == null && hasOwnLiveTvAccess(principal, ratingKey, serverId))
            ensure(allowed) { forbiddenError(ratingKey) }
        }

    /**
     * Lightweight DB/cache-only section access check (zero upstream media-server HTTP calls).
     *
     * `ADMIN` principals always return `true`; `USER` principals fail closed when unlinked,
     * when no [LibraryAccessRepository] is available, or when their resolved library access does not
     * permit `(serverId, sectionKey)`.
     */
    suspend fun canAccessKnownSection(
        principal: MiruPrincipal,
        serverId: String,
        sectionKey: String?,
    ): Either<MiruError, Boolean> =
        either {
            if (principal.isAdmin()) {
                return@either true
            }
            val repo = libraryAccessRepository ?: return@either false
            if (principal.linkedMediaUserIds.isEmpty()) {
                return@either false
            }
            val accessKey = principal.linkedMediaUserIds.toSet()
            val access =
                getCached(accessCache, accessKey)?.value
                    ?: resolveEffectiveAccess(repo, accessKey).bind().also {
                        putCached(accessCache, accessKey, it)
                    }
            if (access.allLibrariesServerIds.isEmpty() && access.allowedSections.isEmpty()) {
                return@either false
            }
            isSectionAccessible(access = access, sectionKey = sectionKey, serverId = serverId).bind()
        }

    suspend fun requireAccessForRatingKey(
        principal: MiruPrincipal,
        ratingKey: String,
        serverId: String? = null,
    ): Either<MiruError, Unit> =
        either {
            if (principal.isAdmin()) {
                return@either
            }
            val normalizedServerId = serverId?.trim()?.takeIf { it.isNotEmpty() }
            val access =
                when (val result = requireAnyLibraryAccess(principal, ratingKey)) {
                    is Either.Right -> result.value ?: return@either
                    is Either.Left -> {
                        if (result.value is MiruError.Forbidden &&
                            hasOwnLiveTvAccess(principal, ratingKey, normalizedServerId)
                        ) {
                            return@either
                        }
                        raise(result.value)
                    }
                }
            val repo = libraryAccessRepository ?: raise(forbiddenError(ratingKey))
            if (normalizedServerId != null && !access.hasAnyAccessToServer(normalizedServerId)) {
                if (hasOwnLiveTvAccess(principal, ratingKey, normalizedServerId)) {
                    return@either
                }
                raise(forbiddenError(ratingKey))
            }
            if (normalizedServerId != null &&
                (
                    normalizedServerId in access.allLibrariesServerIds ||
                        !adapterResolver.capabilitiesForServer(normalizedServerId).supportsLibraryAccess
                )
            ) {
                return@either
            }

            val matchingPairs = lookupMatchingDbSectionPairs(repo, ratingKey, normalizedServerId).bind()
            if (matchingPairs.isNotEmpty()) {
                val allowed = matchingPairs.any { (pairServerId, sectionKey) -> access.canAccess(pairServerId, sectionKey) }
                ensure(allowed) { forbiddenError(ratingKey) }
                return@either
            }

            if (normalizedServerId != null) {
                requireScopedUpstreamAccess(principal, access, ratingKey, normalizedServerId).bind()
                return@either
            }

            // Unscoped lookup across multiple servers: check each server with its own serverId so a user's
            // access to section "1" on Server A can never authorize an item in section "1" on forbidden Server B.
            val allowedAcrossServers =
                hasAccessibleSectionAcrossActiveServers(ratingKey = ratingKey, access = access, principal = principal).bind()
            ensure(allowedAcrossServers) { forbiddenError(ratingKey) }
        }

    /**
     * Returns the distinct server IDs known to own [ratingKey] from `media_items_cache`,
     * `playback_history`, or `active_sessions`, backed by [dbSectionKeysCache] when active.
     * Returns `null` when no [LibraryAccessRepository] is configured on this checker.
     */
    suspend fun findKnownServerIdsForRatingKey(
        ratingKey: String,
    ): Either<MiruError.PersistenceError, Set<String>?> =
        either {
            val repo = libraryAccessRepository ?: return@either null
            val pairs = lookupMatchingDbSectionPairs(repo, ratingKey, normalizedServerId = null).bind()
            pairs.mapTo(linkedSetOf()) { it.first }
        }

    private suspend fun lookupMatchingDbSectionPairs(
        repo: LibraryAccessRepository,
        ratingKey: String,
        normalizedServerId: String?,
    ): Either<MiruError.PersistenceError, List<Pair<String, String>>> =
        either {
            val dbPairs =
                getCached(dbSectionKeysCache, ratingKey)?.value
                    ?: repo.findSectionKeysByRatingKey(ratingKey).bind().also { pairs ->
                        if (pairs.isNotEmpty()) {
                            putCached(dbSectionKeysCache, ratingKey, pairs)
                        }
                    }
            if (normalizedServerId != null) dbPairs.filter { it.first == normalizedServerId } else dbPairs.toList()
        }

    private suspend fun requireScopedUpstreamAccess(
        principal: MiruPrincipal,
        access: ResolvedLibraryAccess,
        ratingKey: String,
        normalizedServerId: String,
    ): Either<MiruError, Unit> =
        either {
            val resolvedSectionKey =
                resolveSectionKeyCached(ratingKey = ratingKey, serverId = normalizedServerId).fold(
                    ifLeft = { error ->
                        if (error is MiruError.NotFound) {
                            if (hasOwnLiveTvAccess(principal, ratingKey, normalizedServerId)) {
                                return@either
                            }
                            raise(forbiddenError(ratingKey))
                        }
                        raise(error)
                    },
                    ifRight = { it },
                )
            val normalizedResolved = resolvedSectionKey?.trim()?.takeIf { it.isNotEmpty() }
            val allowed =
                isSectionAccessible(
                    access = access,
                    sectionKey = normalizedResolved,
                    serverId = normalizedServerId,
                ).bind() ||
                    (normalizedResolved == null && hasOwnLiveTvAccess(principal, ratingKey, normalizedServerId))
            ensure(allowed) { forbiddenError(ratingKey) }
        }

    private fun recordKnownSection(
        serverId: String?,
        ratingKey: String,
        sectionKey: String?,
    ) {
        val normalized = sectionKey?.trim()?.takeIf { it.isNotEmpty() }
        val cacheKey = sectionCacheKey(serverId, ratingKey)
        putCached(sectionCache, cacheKey, normalized)
    }

    internal suspend fun isSectionAccessibleFor(
        access: ResolvedLibraryAccess,
        sectionKey: String?,
        serverId: String?,
    ): Either<MiruError.PersistenceError, Boolean> =
        isSectionAccessible(access = access, sectionKey = sectionKey, serverId = serverId)

    private suspend fun hasAccessibleSectionAcrossActiveServers(
        ratingKey: String,
        access: ResolvedLibraryAccess,
        principal: MiruPrincipal,
    ): Either<MiruError, Boolean> =
        either {
            val candidates = adapterResolver.activeServerAdapters()
            if (candidates.isEmpty()) return@either false
            var nonNotFoundError: MiruError? = null
            for ((candidateServerId, candidateAdapter) in candidates) {
                val normalizedCandidateId = candidateServerId?.trim()?.takeIf { it.isNotEmpty() }
                if (normalizedCandidateId != null && !access.hasAnyAccessToServer(normalizedCandidateId)) {
                    if (hasOwnLiveTvAccess(principal, ratingKey, normalizedCandidateId)) {
                        return@either true
                    }
                    continue
                }
                if (!candidateAdapter.capabilities.supportsLibraryAccess) {
                    if (normalizedCandidateId == null || normalizedCandidateId in access.allLibrariesServerIds) {
                        return@either true
                    }
                    continue
                }
                val fetched =
                    resolveSectionKeyForAdapterCached(
                        ratingKey = ratingKey,
                        serverId = normalizedCandidateId,
                        adapter = candidateAdapter,
                    )
                when (fetched) {
                    is Either.Right -> {
                        val sectionKey = fetched.value?.trim()?.takeIf { it.isNotEmpty() }
                        val accessible =
                            isSectionAccessible(
                                access = access,
                                sectionKey = sectionKey,
                                serverId = normalizedCandidateId,
                            ).bind() ||
                                (sectionKey == null && hasOwnLiveTvAccess(principal, ratingKey, normalizedCandidateId))
                        if (accessible) {
                            return@either true
                        }
                    }

                    is Either.Left -> {
                        if (fetched.value is MiruError.NotFound) {
                            if (hasOwnLiveTvAccess(principal, ratingKey, normalizedCandidateId)) {
                                return@either true
                            }
                        } else if (nonNotFoundError == null) {
                            nonNotFoundError = fetched.value
                        }
                    }
                }
            }
            if (nonNotFoundError != null) raise(nonNotFoundError)
            false
        }

    private suspend fun resolveSectionKeyForAdapterCached(
        ratingKey: String,
        serverId: String?,
        adapter: MediaServerAdapter,
    ): Either<MiruError, String?> {
        val cacheKey = sectionCacheKey(serverId, ratingKey)
        while (true) {
            val cached = getCached(sectionCache, cacheKey)
            if (cached != null) {
                return Either.Right(cached.value)
            }
            val mine = CompletableDeferred<Either<MiruError, String?>>()
            val running = inFlightSectionLookups.putIfAbsent(cacheKey, mine)
            if (running != null) {
                try {
                    return running.await()
                } catch (e: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    continue
                }
            }
            return try {
                val detailsCapability =
                    adapter.mediaDetails
                        ?: return Either.Right<String?>(null).also { result ->
                            putCached(sectionCache, cacheKey, null)
                            mine.complete(result)
                        }
                val result =
                    detailsCapability.fetchMediaSectionKey(ratingKey).map { raw ->
                        val normalized = raw?.trim()?.takeIf { it.isNotEmpty() }
                        putCached(sectionCache, cacheKey, normalized)
                        normalized
                    }
                mine.complete(result)
                result
            } catch (e: Throwable) {
                mine.completeExceptionally(e)
                throw e
            } finally {
                inFlightSectionLookups.remove(cacheKey, mine)
            }
        }
    }

    private suspend fun resolveSectionKeyCached(
        ratingKey: String,
        serverId: String?,
    ): Either<MiruError, String?> =
        either {
            val targetAdapter =
                if (serverId != null) {
                    adapterResolver.adapterForServer(serverId) ?: return@either null
                } else {
                    adapterResolver.activeServerAdapters().singleOrNull()?.second ?: return@either null
                }
            resolveSectionKeyForAdapterCached(ratingKey = ratingKey, serverId = serverId, adapter = targetAdapter).bind()
        }

    private fun sectionCacheKey(
        serverId: String?,
        ratingKey: String,
    ): String {
        val normalizedServerId = serverId?.trim()?.takeIf { it.isNotEmpty() }
        return if (normalizedServerId != null) "$normalizedServerId:$ratingKey" else ratingKey
    }

    private suspend fun isSectionAccessible(
        access: ResolvedLibraryAccess,
        sectionKey: String?,
        serverId: String? = null,
    ): Either<MiruError.PersistenceError, Boolean> =
        either {
            val normalizedServerId = serverId?.trim()?.takeIf { it.isNotEmpty() }
            val normalized = sectionKey?.trim()?.takeIf { it.isNotEmpty() }
            if (normalized == null) {
                return@either if (normalizedServerId != null) {
                    normalizedServerId in access.allLibrariesServerIds
                } else {
                    access.allLibrariesServerIds.isNotEmpty()
                }
            }
            val repo = libraryCatalogRepository ?: return@either false
            val metaKey = normalizedServerId to normalized
            val knownSections =
                getCached(knownSectionCache, metaKey)?.value
                    ?: (
                        if (normalizedServerId != null) {
                            listOfNotNull(repo.findSection(normalizedServerId, normalized).bind())
                        } else {
                            repo.findSectionsByKey(normalized).bind()
                        }
                    ).also { sections ->
                        putCached(knownSectionCache, metaKey, sections)
                    }
            if (knownSections.isNotEmpty()) {
                knownSections.any { access.canAccess(it.serverId, it.sectionKey) }
            } else if (normalizedServerId != null) {
                access.canAccess(normalizedServerId, normalized)
            } else {
                access.allLibrariesServerIds.isNotEmpty() ||
                    access.allowedSections.any { it.second == normalized }
            }
        }

    /**
     * Resolves effective per-library access for [mediaUserIds], combining persisted
     * `user_library_access` rows with unrestricted access for active servers that do not enforce
     * per-library access control (`supportsLibraryAccess = false`).
     */
    suspend fun resolveEffectiveLibraryAccess(
        mediaUserIds: Set<String>,
    ): Either<MiruError, ResolvedLibraryAccess> =
        either {
            val repo = libraryAccessRepository ?: return@either ResolvedLibraryAccess(emptySet(), emptySet())
            if (mediaUserIds.isEmpty()) {
                return@either ResolvedLibraryAccess(emptySet(), emptySet())
            }
            getCached(accessCache, mediaUserIds)?.value
                ?: resolveEffectiveAccess(repo, mediaUserIds).bind().also { resolved ->
                    putCached(accessCache, mediaUserIds, resolved)
                }
        }

    private suspend fun resolveEffectiveAccess(
        repo: LibraryAccessRepository,
        mediaUserIds: Set<String>,
    ): Either<MiruError, ResolvedLibraryAccess> =
        either {
            val baseAccess = repo.findAccessibleLibrariesForMediaUsers(mediaUserIds).bind()
            val unrestrictedServerIds = resolveUnrestrictedServerIds(mediaUserIds).bind()
            if (unrestrictedServerIds.isEmpty()) {
                baseAccess
            } else {
                baseAccess.copy(allLibrariesServerIds = baseAccess.allLibrariesServerIds + unrestrictedServerIds)
            }
        }

    private suspend fun resolveUnrestrictedServerIds(
        mediaUserIds: Set<String>,
    ): Either<MiruError, Set<String>> =
        either {
            val userRepo = userRepository ?: return@either emptySet()
            val candidateServerIds =
                userRepo
                    .findByIds(mediaUserIds)
                    .bind()
                    .filterNot { it.isDeactivated }
                    .mapTo(linkedSetOf()) { it.serverId }
            val unrestricted = linkedSetOf<String>()
            for (serverId in candidateServerIds) {
                if (!adapterResolver.capabilitiesForServer(serverId).supportsLibraryAccess) {
                    unrestricted += serverId
                }
            }
            unrestricted
        }

    private fun forbiddenError(ratingKey: String): MiruError.Forbidden =
        MiruError.Forbidden("Access to media '$ratingKey' is forbidden")

    companion object {
        const val DEFAULT_MAX_CACHE_ENTRIES = 4_096
        const val DEFAULT_CACHE_TTL_MS = 10L * 60L * 1_000L
        private const val MAX_ACCESS_CACHE_ENTRIES = 512
        private const val MAX_SECTION_META_ENTRIES = 512
        private const val INITIAL_CACHE_CAPACITY = 256
        private const val ACCESS_CACHE_INITIAL_CAPACITY = 32

        fun createLiveTvOwnershipChecker(
            liveActiveSessionRepository: ActiveSessionRepository,
            historyReadRepository: HistoryReadRepository,
        ): suspend (serverId: String?, ratingKey: String, userIds: Set<String>) -> Boolean =
            { serverId, ratingKey, userIds ->
                if (userIds.isEmpty()) {
                    false
                } else {
                    val activeOwned =
                        liveActiveSessionRepository
                            .findAll()
                            .getOrNull()
                            .orEmpty()
                            .any { session ->
                                val matchesServer = serverId == null || session.serverId == serverId
                                val matchesKeyAndUser = session.media.ratingKey == ratingKey && session.userId in userIds
                                matchesServer && matchesKeyAndUser && MediaPlaybackSemantics.isLiveTv(session.media.mediaType)
                            }
                    activeOwned ||
                        historyReadRepository
                            .query(
                                HistoryFilter(
                                    serverId = serverId,
                                    userIds = userIds,
                                    ratingKeys = setOf(ratingKey),
                                    mediaTypes = setOf(MediaPlaybackSemantics.MEDIA_TYPE_LIVE_TV),
                                    limit = 1,
                                    includeTotal = false,
                                ),
                            ).getOrNull()
                            ?.items
                            ?.isNotEmpty() == true
                }
            }
    }
}
