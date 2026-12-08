package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.runAfterTransactionCommit
import app.hononeko.miru.persistence.model.UserPreferencesRecord
import arrow.core.Either
import java.util.concurrent.atomic.AtomicLong

/**
 * In-memory caching wrapper for `user_preferences` keyed by account ID, avoiding repeated DB reads
 * on warm stats cache hits when `?tz=` is omitted. Bypassed when [isCacheActive] returns `false`
 * (e.g., HA multi-replica deployments where non-leader pods may update preferences).
 */
class CachingUserPreferencesRepository(
    private val delegate: UserPreferencesRepository,
    private val isCacheActive: () -> Boolean = { true },
    maxEntries: Int = DEFAULT_PREFS_CACHE_MAX_ENTRIES,
) : UserPreferencesRepository by delegate {
    private data class CachedPreference(
        val record: UserPreferencesRecord?,
    )

    private val lock = Any()
    private val generation = AtomicLong(0L)
    private val cache =
        object : LinkedHashMap<String, CachedPreference>(PREFS_CACHE_INITIAL_CAPACITY, PREFS_CACHE_LOAD_FACTOR, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedPreference>?): Boolean = size > maxEntries
        }

    fun invalidateAccount(accountId: String) {
        synchronized(lock) {
            generation.incrementAndGet()
            cache.remove(accountId)
        }
    }

    fun invalidateCache() {
        synchronized(lock) {
            generation.incrementAndGet()
            cache.clear()
        }
    }

    override suspend fun findByAccountId(accountId: String): Either<MiruError.PersistenceError, UserPreferencesRecord?> {
        if (!isCacheActive()) return delegate.findByAccountId(accountId)
        val gen = generation.get()
        val cached =
            synchronized(lock) {
                if (!isCacheActive()) null else cache[accountId]
            }
        if (cached != null) return Either.Right(cached.record)
        val fetched = delegate.findByAccountId(accountId)
        fetched.onRight { record ->
            if (isCacheActive()) {
                synchronized(lock) {
                    if (isCacheActive() && generation.get() == gen) {
                        cache[accountId] = CachedPreference(record)
                    }
                }
            }
        }
        return fetched
    }

    override suspend fun upsert(
        preferences: UserPreferencesRecord,
    ): Either<MiruError.PersistenceError, UserPreferencesRecord> =
        try {
            val result = delegate.upsert(preferences)
            runAfterTransactionCommit { invalidateAccount(preferences.accountId) }
            result
        } catch (t: Throwable) {
            invalidateAccount(preferences.accountId)
            throw t
        }

    private companion object {
        const val DEFAULT_PREFS_CACHE_MAX_ENTRIES = 1_024
        const val PREFS_CACHE_INITIAL_CAPACITY = 32
        const val PREFS_CACHE_LOAD_FACTOR = 0.75f
    }
}

/**
 * In-memory snapshot cache for the small `auth_account_media_users` join table so history queries,
 * viewer scoping, and stats cache keys avoid repeated link scans. Bypassed when [isCacheActive] is `false`.
 */
class CachingAuthAccountLinksRepository(
    private val delegate: AuthAccountRepository,
    private val isCacheActive: () -> Boolean = { true },
) : AuthAccountRepository by delegate {
    private data class LinksSnapshot(
        val accountByMediaUserId: Map<String, String>,
        val mediaUsersByAccountId: Map<String, Set<String>>,
    )

    private val lock = Any()
    private val generation = AtomicLong(0L)

    @Volatile
    private var snapshot: LinksSnapshot? = null

    fun invalidateCache() {
        synchronized(lock) {
            generation.incrementAndGet()
            snapshot = null
        }
    }

    private suspend fun loadSnapshot(): Either<MiruError.PersistenceError, LinksSnapshot>? {
        if (!isCacheActive()) return null
        snapshot?.let { return Either.Right(it) }
        val gen = generation.get()
        val fetched = delegate.findAllMediaUserLinks()
        return fetched.map { links ->
            val byAccount = HashMap<String, LinkedHashSet<String>>()
            for ((mediaUserId, accountId) in links) {
                byAccount.getOrPut(accountId) { LinkedHashSet() }.add(mediaUserId)
            }
            val built =
                LinksSnapshot(
                    accountByMediaUserId = links,
                    mediaUsersByAccountId = byAccount,
                )
            if (isCacheActive()) {
                synchronized(lock) {
                    if (isCacheActive() && generation.get() == gen) {
                        snapshot = built
                    }
                }
            }
            built
        }
    }

    override suspend fun findAllMediaUserLinks(): Either<MiruError.PersistenceError, Map<String, String>> =
        loadSnapshot()?.map { it.accountByMediaUserId } ?: delegate.findAllMediaUserLinks()

    override suspend fun findAccountIdByMediaUserId(mediaUserId: String): Either<MiruError.PersistenceError, String?> =
        loadSnapshot()?.map { it.accountByMediaUserId[mediaUserId] } ?: delegate.findAccountIdByMediaUserId(mediaUserId)

    override suspend fun findAccountIdsByMediaUserIds(
        mediaUserIds: Collection<String>,
    ): Either<MiruError.PersistenceError, Map<String, String>> {
        if (mediaUserIds.isEmpty()) return Either.Right(emptyMap())
        val cached = loadSnapshot() ?: return delegate.findAccountIdsByMediaUserIds(mediaUserIds)
        return cached.map { snap ->
            val out = HashMap<String, String>()
            for (id in mediaUserIds) {
                snap.accountByMediaUserId[id]?.let { out[id] = it }
            }
            out
        }
    }

    override suspend fun findLinkedMediaUserIds(accountId: String): Either<MiruError.PersistenceError, Set<String>> =
        loadSnapshot()?.map { it.mediaUsersByAccountId[accountId].orEmpty() } ?: delegate.findLinkedMediaUserIds(accountId)

    override suspend fun replaceLinkedMediaUserIds(
        accountId: String,
        mediaUserIds: Set<String>,
        createdAtMs: Long,
        linkMode: String?,
    ): Either<MiruError.PersistenceError, Unit> =
        try {
            val result = delegate.replaceLinkedMediaUserIds(accountId, mediaUserIds, createdAtMs, linkMode)
            runAfterTransactionCommit(::invalidateCache)
            result
        } catch (t: Throwable) {
            invalidateCache()
            throw t
        }

    override suspend fun replaceLinkedMediaUserIdsIfAuto(
        accountId: String,
        mediaUserIds: Set<String>,
        createdAtMs: Long,
    ): Either<MiruError.PersistenceError, Boolean> =
        try {
            val result = delegate.replaceLinkedMediaUserIdsIfAuto(accountId, mediaUserIds, createdAtMs)
            val changed = result.fold(ifLeft = { true }, ifRight = { it })
            if (changed) {
                runAfterTransactionCommit(::invalidateCache)
            }
            result
        } catch (t: Throwable) {
            invalidateCache()
            throw t
        }

    override suspend fun delete(id: String): Either<MiruError.PersistenceError, Boolean> =
        try {
            val result = delegate.delete(id)
            val deleted = result.fold(ifLeft = { true }, ifRight = { it })
            if (deleted) {
                runAfterTransactionCommit(::invalidateCache)
            }
            result
        } catch (t: Throwable) {
            invalidateCache()
            throw t
        }
}
