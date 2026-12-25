package app.hononeko.miru.domain

import java.util.concurrent.atomic.AtomicLong

/**
 * Thread-safe, bounded LRU cache with optional per-cache or per-entry TTL expiration and
 * generation tracking for ABA-safe invalidation.
 *
 * Distinguishes cached `null` values from misses via [getEntry] / [removeEntry] while offering
 * concise [get] / [put] / [remove] / [computeIfAbsent] helpers for non-nullable value caches.
 */
class BoundedTtlCache<K : Any, V>(
    private val maxEntries: Int,
    private val defaultTtlMs: Long? = null,
    private val clock: () -> Long = System::currentTimeMillis,
    initialCapacity: Int = DEFAULT_INITIAL_CAPACITY,
) {
    init {
        require(maxEntries >= 1) { "maxEntries must be >= 1" }
        require(defaultTtlMs == null || defaultTtlMs >= 0L) { "defaultTtlMs must be non-negative when set" }
        require(initialCapacity >= 1) { "initialCapacity must be >= 1" }
    }

    /** Cached value wrapper exposing write and expiration timestamps. */
    data class Entry<out V>(
        val value: V,
        val cachedAtMs: Long,
        val expiresAtMs: Long?,
    ) {
        fun isExpired(nowMs: Long): Boolean = expiresAtMs != null && nowMs >= expiresAtMs
    }

    private val lock = Any()
    private val generation = AtomicLong(0L)
    private val boundedInitialCapacity = initialCapacity.coerceAtMost(maxEntries)
    private val entries =
        object : LinkedHashMap<K, Entry<V>>(boundedInitialCapacity, LRU_LOAD_FACTOR, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<K, Entry<V>>?): Boolean =
                size > maxEntries
        }

    fun currentGeneration(): Long = generation.get()

    /** Returns the cached [Entry] if present and unexpired, evicting it on expiration. */
    fun getEntry(key: K): Entry<V>? {
        val nowMs = clock()
        return synchronized(lock) {
            val entry = entries[key] ?: return null
            if (entry.isExpired(nowMs)) {
                entries.remove(key)
                null
            } else {
                entry
            }
        }
    }

    /** Returns the cached value if present and unexpired, or `null` on miss or expiration. */
    fun get(key: K): V? = getEntry(key)?.value

    /** Batch-reads all present and unexpired entries under a single lock acquisition. */
    fun getAll(keys: Collection<K>): Map<K, V> {
        if (keys.isEmpty()) return emptyMap()
        val nowMs = clock()
        return synchronized(lock) {
            val found = HashMap<K, V>(keys.size)
            for (key in keys) {
                val entry = entries[key] ?: continue
                if (entry.isExpired(nowMs)) {
                    entries.remove(key)
                } else {
                    found[key] = entry.value
                }
            }
            found
        }
    }

    /** Inserts or updates [key] with [value], optionally overriding [defaultTtlMs] for this entry. */
    fun put(
        key: K,
        value: V,
        ttlMs: Long? = defaultTtlMs,
    ) {
        require(ttlMs == null || ttlMs >= 0L) { "ttlMs must be non-negative when set" }
        val nowMs = clock()
        val expiresAtMs = ttlMs?.let { nowMs + it }
        synchronized(lock) {
            entries[key] = Entry(value = value, cachedAtMs = nowMs, expiresAtMs = expiresAtMs)
        }
    }

    /**
     * Inserts or updates [key] only if [currentGeneration] still matches [expectedGeneration],
     * preventing stale in-flight reads from repopulating an invalidated cache.
     */
    fun putIfGeneration(
        expectedGeneration: Long,
        key: K,
        value: V,
        ttlMs: Long? = defaultTtlMs,
    ): Boolean {
        require(ttlMs == null || ttlMs >= 0L) { "ttlMs must be non-negative when set" }
        val nowMs = clock()
        val expiresAtMs = ttlMs?.let { nowMs + it }
        return synchronized(lock) {
            if (generation.get() != expectedGeneration) {
                false
            } else {
                entries[key] = Entry(value = value, cachedAtMs = nowMs, expiresAtMs = expiresAtMs)
                true
            }
        }
    }

    /**
     * Batch-inserts [values] only if [currentGeneration] still matches [expectedGeneration].
     */
    fun putAllIfGeneration(
        expectedGeneration: Long,
        values: Map<K, V>,
        ttlMs: Long? = defaultTtlMs,
    ): Boolean {
        if (values.isEmpty()) return generation.get() == expectedGeneration
        require(ttlMs == null || ttlMs >= 0L) { "ttlMs must be non-negative when set" }
        val nowMs = clock()
        val expiresAtMs = ttlMs?.let { nowMs + it }
        return synchronized(lock) {
            if (generation.get() != expectedGeneration) {
                false
            } else {
                for ((key, value) in values) {
                    entries[key] = Entry(value = value, cachedAtMs = nowMs, expiresAtMs = expiresAtMs)
                }
                true
            }
        }
    }

    /**
     * Atomically returns the existing unexpired value for [key], or computes and caches a new
     * value under the cache lock. Keep [compute] fast and non-blocking (no I/O).
     */
    fun computeIfAbsent(
        key: K,
        ttlMs: Long? = defaultTtlMs,
        compute: () -> V,
    ): V {
        require(ttlMs == null || ttlMs >= 0L) { "ttlMs must be non-negative when set" }
        val nowMs = clock()
        return synchronized(lock) {
            val existing = entries[key]
            if (existing != null && !existing.isExpired(nowMs)) {
                existing.value
            } else {
                val created = compute()
                entries[key] = Entry(value = created, cachedAtMs = nowMs, expiresAtMs = ttlMs?.let { nowMs + it })
                created
            }
        }
    }

    /** Removes [key] and returns its entry if it was present and unexpired. */
    fun removeEntry(key: K): Entry<V>? {
        val nowMs = clock()
        return synchronized(lock) {
            val removed = entries.remove(key) ?: return null
            if (removed.isExpired(nowMs)) null else removed
        }
    }

    /** Removes [key] and returns its value if it was present and unexpired. */
    fun remove(key: K): V? = removeEntry(key)?.value

    /** Removes [key] and advances the invalidation generation so concurrent stale reads do not repopulate it. */
    fun invalidateKey(key: K) {
        synchronized(lock) {
            generation.incrementAndGet()
            entries.remove(key)
        }
    }

    /** Clears all entries and advances the invalidation generation. */
    fun clear() {
        synchronized(lock) {
            generation.incrementAndGet()
            entries.clear()
        }
    }

    /** Removes all currently expired entries and returns the number evicted. */
    fun evictExpired(): Int {
        val nowMs = clock()
        return synchronized(lock) {
            var evicted = 0
            val iterator = entries.entries.iterator()
            while (iterator.hasNext()) {
                if (iterator.next().value.isExpired(nowMs)) {
                    iterator.remove()
                    evicted++
                }
            }
            evicted
        }
    }

    /** Current number of stored entries (including any not-yet-evicted expired entries). */
    fun size(): Int = synchronized(lock) { entries.size }

    private companion object {
        const val DEFAULT_INITIAL_CAPACITY = 32
        const val LRU_LOAD_FACTOR = 0.75f
    }
}
