package app.hononeko.miru.service

import app.hononeko.miru.adapter.MediaServerAdapter
import app.hononeko.miru.adapter.ServerAdapterResolver
import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.ResolvedLibraryAccess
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
    private val libraryRepository: LibraryRepository?,
    private val adapterResolver: ServerAdapterResolver,
    private val clock: () -> Long = System::currentTimeMillis,
    private val cacheTtlMs: Long = DEFAULT_CACHE_TTL_MS,
    maxCacheEntries: Int = DEFAULT_MAX_CACHE_ENTRIES,
    private val isCacheActive: () -> Boolean = { true },
    private val userRepository: UserRepository? = null,
) {
    constructor(
        libraryRepository: LibraryRepository?,
        adapter: MediaServerAdapter,
        clock: () -> Long = System::currentTimeMillis,
        cacheTtlMs: Long = DEFAULT_CACHE_TTL_MS,
        maxCacheEntries: Int = DEFAULT_MAX_CACHE_ENTRIES,
        isCacheActive: () -> Boolean = { true },
        userRepository: UserRepository? = null,
    ) : this(
        libraryRepository = libraryRepository,
        adapterResolver = ServerAdapterResolver.single(adapter),
        clock = clock,
        cacheTtlMs = cacheTtlMs,
        maxCacheEntries = maxCacheEntries,
        isCacheActive = isCacheActive,
        userRepository = userRepository,
    )

    private data class CachedEntry<T>(
        val value: T,
        val cachedAtMs: Long,
    )

    private class BoundedLruCache<K, V>(
        private val maxEntries: Int,
        initialCapacity: Int = INITIAL_CACHE_CAPACITY,
    ) : LinkedHashMap<K, CachedEntry<V>>(initialCapacity, LRU_LOAD_FACTOR, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, CachedEntry<V>>?): Boolean =
            size > maxEntries
    }

    private val lock = Any()
    private val sectionCache = BoundedLruCache<String, String?>(maxCacheEntries)
    private val dbSectionKeysCache = BoundedLruCache<String, Set<Pair<String, String>>>(maxCacheEntries)
    private val accessCache = BoundedLruCache<Set<String>, ResolvedLibraryAccess>(MAX_ACCESS_CACHE_ENTRIES, ACCESS_CACHE_INITIAL_CAPACITY)
    private val knownSectionCache =
        BoundedLruCache<Pair<String?, String>, List<LibrarySectionRecord>>(
            MAX_SECTION_META_ENTRIES,
            ACCESS_CACHE_INITIAL_CAPACITY,
        )
    private val inFlightSectionLookups = ConcurrentHashMap<String, CompletableDeferred<Either<MiruError, String?>>>()

    fun invalidateCache() {
        synchronized(lock) {
            sectionCache.clear()
            dbSectionKeysCache.clear()
            accessCache.clear()
            knownSectionCache.clear()
        }
    }

    private fun <K, V> getCached(
        map: BoundedLruCache<K, V>,
        key: K,
        nowMs: Long,
    ): CachedEntry<V>? {
        if (!isCacheActive()) return null
        return synchronized(lock) {
            if (!isCacheActive()) return null
            val entry = map[key]
            if (entry != null && nowMs - entry.cachedAtMs < cacheTtlMs) {
                entry
            } else {
                if (entry != null) map.remove(key)
                null
            }
        }
    }

    private fun <K, V> putCached(
        map: BoundedLruCache<K, V>,
        key: K,
        value: V,
        nowMs: Long,
    ) {
        if (!isCacheActive()) return
        synchronized(lock) {
            if (!isCacheActive()) return
            map[key] = CachedEntry(value = value, cachedAtMs = nowMs)
        }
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
                libraryRepository ?: raise(forbiddenError(ratingKey))
            if (principal.linkedMediaUserIds.isEmpty()) {
                raise(forbiddenError(ratingKey))
            }
            val nowMs = clock()
            val accessKey = principal.linkedMediaUserIds.toSet()
            val access =
                getCached(accessCache, accessKey, nowMs)?.value
                    ?: resolveEffectiveAccess(repo, accessKey).bind().also {
                        putCached(accessCache, accessKey, it, nowMs)
                    }
            ensure(access.allLibrariesServerIds.isNotEmpty() || access.allowedSections.isNotEmpty()) {
                forbiddenError(ratingKey)
            }
            access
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
            val access = preloadedAccess ?: requireAnyLibraryAccess(principal, ratingKey).bind() ?: return@either
            recordKnownSection(serverId = serverId, ratingKey = ratingKey, sectionKey = sectionKey)
            val allowed = isSectionAccessible(access = access, sectionKey = sectionKey, serverId = serverId).bind()
            ensure(allowed) { forbiddenError(ratingKey) }
        }

    /**
     * Lightweight DB/cache-only section access check (zero upstream media-server HTTP calls).
     *
     * `ADMIN` principals always return `true`; `USER` principals fail closed when unlinked,
     * when no [LibraryRepository] is available, or when their resolved library access does not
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
            val repo = libraryRepository ?: return@either false
            if (principal.linkedMediaUserIds.isEmpty()) {
                return@either false
            }
            val nowMs = clock()
            val accessKey = principal.linkedMediaUserIds.toSet()
            val access =
                getCached(accessCache, accessKey, nowMs)?.value
                    ?: resolveEffectiveAccess(repo, accessKey).bind().also {
                        putCached(accessCache, accessKey, it, nowMs)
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
            val access = requireAnyLibraryAccess(principal, ratingKey).bind() ?: return@either
            val repo = libraryRepository ?: raise(forbiddenError(ratingKey))
            val normalizedServerId = serverId?.trim()?.takeIf { it.isNotEmpty() }
            if (normalizedServerId != null && !access.hasAnyAccessToServer(normalizedServerId)) {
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

            val nowMs = clock()
            val dbPairs =
                getCached(dbSectionKeysCache, ratingKey, nowMs)?.value
                    ?: repo.findSectionKeysByRatingKey(ratingKey).bind().also { pairs ->
                        if (pairs.isNotEmpty()) {
                            putCached(dbSectionKeysCache, ratingKey, pairs, nowMs)
                        }
                    }
            val matchingPairs =
                if (normalizedServerId != null) {
                    dbPairs.filter { it.first == normalizedServerId }
                } else {
                    dbPairs
                }
            if (matchingPairs.isNotEmpty()) {
                val allowed = matchingPairs.any { (pairServerId, sectionKey) -> access.canAccess(pairServerId, sectionKey) }
                ensure(allowed) { forbiddenError(ratingKey) }
                return@either
            }

            if (normalizedServerId != null) {
                val resolvedSectionKey =
                    resolveSectionKeyCached(ratingKey = ratingKey, serverId = normalizedServerId).fold(
                        ifLeft = { error ->
                            if (error is MiruError.NotFound) {
                                raise(forbiddenError(ratingKey))
                            }
                            raise(error)
                        },
                        ifRight = { it },
                    )
                val allowed =
                    isSectionAccessible(
                        access = access,
                        sectionKey = resolvedSectionKey,
                        serverId = normalizedServerId,
                    ).bind()
                ensure(allowed) { forbiddenError(ratingKey) }
                return@either
            }

            // Unscoped lookup across multiple servers: check each server with its own serverId so a user's
            // access to section "1" on Server A can never authorize an item in section "1" on forbidden Server B.
            val allowedAcrossServers =
                hasAccessibleSectionAcrossActiveServers(ratingKey = ratingKey, access = access).bind()
            ensure(allowedAcrossServers) { forbiddenError(ratingKey) }
        }

    private fun recordKnownSection(
        serverId: String?,
        ratingKey: String,
        sectionKey: String?,
    ) {
        val now = clock()
        val normalized = sectionKey?.trim()?.takeIf { it.isNotEmpty() }
        val cacheKey = sectionCacheKey(serverId, ratingKey)
        putCached(sectionCache, cacheKey, normalized, now)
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
    ): Either<MiruError, Boolean> =
        either {
            val candidates = adapterResolver.activeServerAdapters()
            if (candidates.isEmpty()) return@either false
            var nonNotFoundError: MiruError? = null
            for ((candidateServerId, candidateAdapter) in candidates) {
                val normalizedCandidateId = candidateServerId?.trim()?.takeIf { it.isNotEmpty() }
                if (normalizedCandidateId != null && !access.hasAnyAccessToServer(normalizedCandidateId)) {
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
                        val sectionKey = fetched.value
                        val accessible =
                            isSectionAccessible(
                                access = access,
                                sectionKey = sectionKey,
                                serverId = normalizedCandidateId,
                            ).bind()
                        if (accessible) {
                            return@either true
                        }
                    }

                    is Either.Left -> {
                        if (fetched.value !is MiruError.NotFound && nonNotFoundError == null) {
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
            val cached = getCached(sectionCache, cacheKey, clock())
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
                val result =
                    adapter.fetchMediaSectionKey(ratingKey).map { raw ->
                        val normalized = raw?.trim()?.takeIf { it.isNotEmpty() }
                        putCached(sectionCache, cacheKey, normalized, clock())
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
            val repo = libraryRepository ?: return@either false
            val metaKey = normalizedServerId to normalized
            val nowMs = clock()
            val knownSections =
                getCached(knownSectionCache, metaKey, nowMs)?.value
                    ?: (
                        if (normalizedServerId != null) {
                            listOfNotNull(repo.findSection(normalizedServerId, normalized).bind())
                        } else {
                            repo.findSectionsByKey(normalized).bind()
                        }
                    ).also { sections ->
                        putCached(knownSectionCache, metaKey, sections, nowMs)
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
            val repo = libraryRepository ?: return@either ResolvedLibraryAccess(emptySet(), emptySet())
            if (mediaUserIds.isEmpty()) {
                return@either ResolvedLibraryAccess(emptySet(), emptySet())
            }
            val nowMs = clock()
            getCached(accessCache, mediaUserIds, nowMs)?.value
                ?: resolveEffectiveAccess(repo, mediaUserIds).bind().also { resolved ->
                    putCached(accessCache, mediaUserIds, resolved, nowMs)
                }
        }

    private suspend fun resolveEffectiveAccess(
        repo: LibraryRepository,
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
        private const val LRU_LOAD_FACTOR = 0.75f
    }
}
