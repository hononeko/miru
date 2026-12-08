package app.hononeko.miru.artwork

import app.hononeko.miru.auth.TokenCrypto

private const val DEFAULT_MAX_BYTES = 16L * 1024 * 1024
private const val DEFAULT_TTL_MS = 24L * 60 * 60 * 1000
private const val DEFAULT_MAX_ENTRY_BYTES = 4L * 1024 * 1024
private const val DEFAULT_NEGATIVE_TTL_MS = 5L * 60 * 1000
private const val DEFAULT_MAX_NEGATIVE_ENTRIES = 2_048
private const val ETAG_HEX_LENGTH = 32
private const val INITIAL_CAPACITY = 16
private const val LOAD_FACTOR = 0.75f

data class CachedArtwork(
    val bytes: ByteArray,
    val contentType: String,
    val etag: String,
    val cachedAtMs: Long,
    val expiresAtMs: Long,
) {
    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is CachedArtwork) return false
        return bytes.contentEquals(other.bytes) &&
            contentType == other.contentType &&
            etag == other.etag &&
            cachedAtMs == other.cachedAtMs &&
            expiresAtMs == other.expiresAtMs
    }

    override fun hashCode(): Int {
        var result = bytes.contentHashCode()
        result = 31 * result + contentType.hashCode()
        result = 31 * result + etag.hashCode()
        result = 31 * result + cachedAtMs.hashCode()
        result = 31 * result + expiresAtMs.hashCode()
        return result
    }

    override fun toString(): String =
        "CachedArtwork(size=${bytes.size}, contentType=$contentType, etag=$etag, cachedAtMs=$cachedAtMs, expiresAtMs=$expiresAtMs)"
}

/**
 * Thread-safe byte-bounded LRU artwork cache with TTL expiration, strong SHA-256 ETags,
 * and bounded short-TTL negative caching for upstream 404 misses.
 */
class BoundedArtworkCache(
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val maxEntryBytes: Long = DEFAULT_MAX_ENTRY_BYTES,
    private val negativeTtlMs: Long = DEFAULT_NEGATIVE_TTL_MS,
    private val maxNegativeEntries: Int = DEFAULT_MAX_NEGATIVE_ENTRIES,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    init {
        require(maxBytes >= 0) { "maxBytes must be >= 0" }
        require(ttlMs > 0) { "ttlMs must be > 0" }
        require(maxEntryBytes >= 0) { "maxEntryBytes must be >= 0" }
        require(negativeTtlMs >= 0) { "negativeTtlMs must be >= 0" }
        require(maxNegativeEntries >= 0) { "maxNegativeEntries must be >= 0" }
    }

    private val lock = Any()
    private val entries = LinkedHashMap<String, CachedArtwork>(INITIAL_CAPACITY, LOAD_FACTOR, true)
    private val negativeEntries = LinkedHashMap<String, Long>(INITIAL_CAPACITY, LOAD_FACTOR, true)
    private var currentBytes: Long = 0L

    fun get(key: String): CachedArtwork? =
        synchronized(lock) {
            val entry = entries[key] ?: return null
            if (clock() >= entry.expiresAtMs) {
                entries.remove(key)
                currentBytes -= entry.bytes.size
                return null
            }
            entry
        }

    fun isNegativeCached(key: String): Boolean {
        if (negativeTtlMs <= 0L || maxNegativeEntries <= 0) return false
        return synchronized(lock) {
            val expiresAt = negativeEntries[key] ?: return false
            if (clock() >= expiresAt) {
                negativeEntries.remove(key)
                return false
            }
            true
        }
    }

    fun putNegative(key: String) {
        if (negativeTtlMs <= 0L || maxNegativeEntries <= 0) return
        val now = clock()
        synchronized(lock) {
            // Do not shadow a live positive entry with a negative marker
            val existing = entries[key]
            if (existing != null && now < existing.expiresAtMs) {
                return
            }
            evictExpiredNegativesLocked(now)
            negativeEntries.remove(key)
            while (negativeEntries.size >= maxNegativeEntries) {
                val eldest = negativeEntries.entries.iterator().next()
                negativeEntries.remove(eldest.key)
            }
            negativeEntries[key] = now + negativeTtlMs
        }
    }

    fun put(
        key: String,
        bytes: ByteArray,
        contentType: String,
    ): CachedArtwork {
        val now = clock()
        val etag = "\"${sha256Hex(bytes).take(ETAG_HEX_LENGTH)}\""
        val cached =
            CachedArtwork(
                bytes = bytes,
                contentType = contentType,
                etag = etag,
                cachedAtMs = now,
                expiresAtMs = now + ttlMs,
            )
        return putCached(key = key, entry = cached)
    }

    /**
     * Stores a pre-constructed [CachedArtwork] (e.g., promoted from L2) while enforcing L1's
     * byte budget and capping its L1 TTL to `min(entry.expiresAtMs, now + ttlMs)`.
     */
    fun putCached(
        key: String,
        entry: CachedArtwork,
    ): CachedArtwork {
        val now = clock()
        val cappedExpiresAt = minOf(entry.expiresAtMs, now + ttlMs)
        val cached =
            if (cappedExpiresAt == entry.expiresAtMs) {
                entry
            } else {
                entry.copy(expiresAtMs = cappedExpiresAt)
            }
        val entrySize = cached.bytes.size.toLong()

        synchronized(lock) {
            negativeEntries.remove(key)
            entries.remove(key)?.let { previous ->
                currentBytes -= previous.bytes.size
            }

            if (now >= cached.expiresAtMs || entrySize > maxEntryBytes || entrySize > maxBytes) {
                return cached
            }

            evictExpiredLocked(now)

            val iterator = entries.entries.iterator()
            while (iterator.hasNext() && currentBytes + entrySize > maxBytes) {
                val eldest = iterator.next()
                iterator.remove()
                currentBytes -= eldest.value.bytes.size
            }

            entries[key] = cached
            currentBytes += entrySize
        }

        return cached
    }

    fun sizeBytes(): Long = synchronized(lock) { currentBytes }

    fun entryCount(): Int = synchronized(lock) { entries.size }

    fun negativeEntryCount(): Int = synchronized(lock) { negativeEntries.size }

    fun clear() {
        synchronized(lock) {
            entries.clear()
            negativeEntries.clear()
            currentBytes = 0L
        }
    }

    private fun evictExpiredLocked(nowMs: Long) {
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (nowMs >= entry.value.expiresAtMs) {
                iterator.remove()
                currentBytes -= entry.value.bytes.size
            }
        }
    }

    private fun evictExpiredNegativesLocked(nowMs: Long) {
        val iterator = negativeEntries.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (nowMs >= entry.value) {
                iterator.remove()
            }
        }
    }

    companion object {
        fun sha256Hex(bytes: ByteArray): String = TokenCrypto.sha256Hex(bytes)

        fun sha256Hex(raw: String): String = TokenCrypto.sha256Hex(raw)

        fun megabytes(mb: Int): Long = mb.toLong() * BYTES_PER_MIB

        private const val BYTES_PER_MIB = 1024L * 1024L
    }
}
