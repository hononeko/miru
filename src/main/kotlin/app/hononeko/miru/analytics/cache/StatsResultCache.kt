package app.hononeko.miru.analytics.cache

import app.hononeko.miru.analytics.http.ClientStatsResponse
import app.hononeko.miru.analytics.http.HeatmapStatsResponse
import app.hononeko.miru.analytics.http.OverviewStatsResponse
import app.hononeko.miru.analytics.http.TranscodeCausesStatsResponse
import app.hononeko.miru.analytics.http.UserStatsResponse
import app.hononeko.miru.analytics.http.WrappedStatsResponse
import app.hononeko.miru.analytics.service.AnalyticsMetric
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.http.LibraryStorageRoiResponse
import app.hononeko.miru.http.SectionStorageRoiResponse
import arrow.core.Either
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.encoding.AbstractEncoder
import kotlinx.serialization.modules.EmptySerializersModule
import kotlinx.serialization.modules.SerializersModule
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

private const val BYTES_PER_MEGABYTE = 1024L * 1024L
private const val DEFAULT_MAX_BYTES = 16L * BYTES_PER_MEGABYTE
private const val DEFAULT_TTL_MS = 5L * 60L * 1000L
private const val DEFAULT_MAX_ENTRIES = 512
private const val MAX_ENTRY_SHARE_DIVISOR = 4L
private const val INITIAL_CAPACITY = 16
private const val LOAD_FACTOR = 0.75f

// Strings dominate the payloads; object headers and references roughly double their JSON length on the heap
private const val HEAP_BYTES_PER_JSON_CHAR = 2L

/** A stats endpoint whose payloads [StatsResultCache] holds: its metrics label and its response type. */
sealed class StatsCacheEndpoint<T : Any>(
    val label: String,
    private val type: Class<T>,
    private val serializer: KSerializer<T>,
) {
    internal fun cast(value: Any): T = type.cast(value)

    internal fun encodedLength(value: Any): Long {
        val typed = cast(value)
        val counter = JsonLengthCountingEncoder()
        serializer.serialize(counter, typed)
        return counter.length
    }

    override fun toString(): String = label

    object Overview : StatsCacheEndpoint<OverviewStatsResponse>(
        "overview",
        OverviewStatsResponse::class.java,
        OverviewStatsResponse.serializer(),
    )

    object User : StatsCacheEndpoint<UserStatsResponse>("user", UserStatsResponse::class.java, UserStatsResponse.serializer())

    object Heatmap : StatsCacheEndpoint<HeatmapStatsResponse>(
        "heatmap",
        HeatmapStatsResponse::class.java,
        HeatmapStatsResponse.serializer(),
    )

    object Clients : StatsCacheEndpoint<ClientStatsResponse>(
        "clients",
        ClientStatsResponse::class.java,
        ClientStatsResponse.serializer(),
    )

    object TranscodeCauses : StatsCacheEndpoint<TranscodeCausesStatsResponse>(
        "transcode_causes",
        TranscodeCausesStatsResponse::class.java,
        TranscodeCausesStatsResponse.serializer(),
    )

    object Wrapped : StatsCacheEndpoint<WrappedStatsResponse>(
        "wrapped",
        WrappedStatsResponse::class.java,
        WrappedStatsResponse.serializer(),
    )

    object LibraryStorageRoi : StatsCacheEndpoint<LibraryStorageRoiResponse>(
        "library_storage_roi",
        LibraryStorageRoiResponse::class.java,
        LibraryStorageRoiResponse.serializer(),
    )

    object SectionStorageRoi : StatsCacheEndpoint<SectionStorageRoiResponse>(
        "section_storage_roi",
        SectionStorageRoiResponse::class.java,
        SectionStorageRoiResponse.serializer(),
    )
}

/**
 * Everything a cached stats payload depends on besides the database, which [generation] stands for.
 *
 * [scopedUserIds] is the scope the caller's access resolved to, never the raw request, so a restricted caller
 * cannot reach a payload computed for an admin (null: every user) or for other viewers.
 */
data class StatsCacheKey<T : Any>(
    val generation: Long,
    val endpoint: StatsCacheEndpoint<T>,
    val serverId: String?,
    val scopedUserIds: Set<String>?,
    /** The viewer the payload names (user and wrapped stats); null when it names nobody. */
    val viewerId: String?,
    /** The normalized range, or the year of wrapped stats. */
    val period: String,
    val metric: AnalyticsMetric,
    /** The UTC day a rolling window ends on, so it moves on at midnight without a write; null for fixed periods. */
    val utcDay: Long?,
    /** Optional IANA time zone ID (e.g. Wrapped `?tz=`), keeping timezone-dependent payloads isolated. */
    val timeZoneId: String? = null,
    /** Optional endpoint-specific variant discriminator (e.g. transcode-causes `scope`). */
    val variant: String? = null,
)

fun interface StatsCacheListener {
    /** [hit] is true when the payload came without a scan of its own, including by joining one already running. */
    fun onLookup(
        endpoint: StatsCacheEndpoint<*>,
        hit: Boolean,
    )
}

/**
 * Thread-safe in-memory LRU cache of stats payloads, bounded by entry count and estimated bytes.
 *
 * Entries are keyed by a generation that [invalidate] bumps after every write that changes what stats render, so
 * a payload computed before a write is never served after it. Concurrent misses for one key share a single
 * computation. [ttlMs] bounds how far a rolling window drifts within its day and how long writes from outside
 * this process (the `import` command, a manual database edit) take to show.
 */
class StatsResultCache(
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val maxEntryBytes: Long = maxBytes / MAX_ENTRY_SHARE_DIVISOR,
    private val weigher: (StatsCacheEndpoint<*>, Any) -> Long = ::estimatedRetainedBytes,
    private val isCacheActive: () -> Boolean = { true },
) {
    init {
        require(maxBytes >= 0) { "maxBytes must be >= 0" }
        require(ttlMs > 0) { "ttlMs must be > 0" }
        require(maxEntries >= 0) { "maxEntries must be >= 0" }
        require(maxEntryBytes >= 0) { "maxEntryBytes must be >= 0" }
    }

    private class Entry(
        val value: Any,
        val weight: Long,
        val expiresAtMs: Long,
    )

    private val generation = AtomicLong(0L)
    private val lock = Any()
    private val entries = LinkedHashMap<StatsCacheKey<*>, Entry>(INITIAL_CAPACITY, LOAD_FACTOR, true)
    private var currentBytes = 0L
    private val inFlight = ConcurrentHashMap<StatsCacheKey<*>, CompletableDeferred<Either<MiruError, Any>>>()

    @Volatile
    var listener: StatsCacheListener? = null

    val enabled: Boolean
        get() = maxBytes > 0 && maxEntries > 0 && isCacheActive()

    fun currentGeneration(): Long = generation.get()

    /** Drops every payload. Call it after a write commits, never before, or a read in between caches the old rows. */
    fun invalidate() {
        synchronized(lock) {
            generation.incrementAndGet()
            entries.clear()
            currentBytes = 0L
        }
    }

    fun entryCount(): Int = synchronized(lock) { entries.size }

    fun sizeBytes(): Long = synchronized(lock) { currentBytes }

    /**
     * Returns the payload cached for [key] at [nowMs], or runs [compute] once for every caller waiting on [key]
     * and caches a successful result. Errors are shared with the callers waiting at the time, never cached.
     */
    suspend fun <T : Any> getOrCompute(
        key: StatsCacheKey<T>,
        nowMs: Long,
        compute: suspend () -> Either<MiruError, T>,
    ): Either<MiruError, T> {
        if (!enabled) return compute()
        while (true) {
            lookup(key, nowMs)?.let { cached ->
                listener?.onLookup(key.endpoint, true)
                return Either.Right(cached)
            }
            val pending = CompletableDeferred<Either<MiruError, Any>>()
            val running = inFlight.putIfAbsent(key, pending)
            if (running == null) {
                return lead(key, nowMs, pending, compute)
            }
            val shared =
                try {
                    running.await()
                } catch (e: CancellationException) {
                    // The caller running it went away; take over unless this caller is going away too
                    currentCoroutineContext().ensureActive()
                    continue
                }
            listener?.onLookup(key.endpoint, true)
            return shared.map { key.endpoint.cast(it) }
        }
    }

    private suspend fun <T : Any> lead(
        key: StatsCacheKey<T>,
        nowMs: Long,
        pending: CompletableDeferred<Either<MiruError, Any>>,
        compute: suspend () -> Either<MiruError, T>,
    ): Either<MiruError, T> {
        var outcome: Either<MiruError, T>? = null
        try {
            // A previous run may have stored it between this caller's lookup and taking the lead
            val stored = lookup(key, nowMs)
            if (stored != null) {
                listener?.onLookup(key.endpoint, true)
                return Either.Right(stored).also { outcome = it }
            }
            listener?.onLookup(key.endpoint, false)
            val result = compute()
            result.onRight { value -> store(key, value, nowMs) }
            outcome = result
            return result
        } finally {
            // Stored before the slot is released, so a caller arriving now either waits here or finds the entry.
            // When the run threw or was cancelled, the waiting callers run it themselves instead of sharing that.
            val finished = outcome
            if (finished != null) pending.complete(finished) else pending.cancel()
            inFlight.remove(key, pending)
        }
    }

    private fun <T : Any> lookup(
        key: StatsCacheKey<T>,
        nowMs: Long,
    ): T? =
        synchronized(lock) {
            val entry = entries[key] ?: return null
            if (nowMs >= entry.expiresAtMs) {
                entries.remove(key)
                currentBytes -= entry.weight
                return null
            }
            key.endpoint.cast(entry.value)
        }

    private fun store(
        key: StatsCacheKey<*>,
        value: Any,
        nowMs: Long,
    ) {
        if (!enabled) return
        val weight = weigher(key.endpoint, value)
        if (weight > maxEntryBytes || weight > maxBytes) return
        synchronized(lock) {
            // A write landed or leadership changed while this was computed, so the payload may be stale
            if (!enabled || key.generation != generation.get()) return
            entries.remove(key)?.let { previous -> currentBytes -= previous.weight }
            evictExpiredLocked(nowMs)
            val iterator = entries.values.iterator()
            while (iterator.hasNext() && (entries.size >= maxEntries || currentBytes + weight > maxBytes)) {
                val eldest = iterator.next()
                iterator.remove()
                currentBytes -= eldest.weight
            }
            entries[key] = Entry(value = value, weight = weight, expiresAtMs = nowMs + ttlMs)
            currentBytes += weight
        }
    }

    private fun evictExpiredLocked(nowMs: Long) {
        val iterator = entries.values.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (nowMs >= entry.expiresAtMs) {
                iterator.remove()
                currentBytes -= entry.weight
            }
        }
    }

    companion object {
        fun megabytes(value: Int): Long = value.toLong() * BYTES_PER_MEGABYTE
    }
}

/** Approximate heap a payload holds, estimated without allocating an intermediate JSON string. */
internal fun estimatedRetainedBytes(
    endpoint: StatsCacheEndpoint<*>,
    value: Any,
): Long = endpoint.encodedLength(value) * HEAP_BYTES_PER_JSON_CHAR

/**
 * Zero-allocation [AbstractEncoder] that approximates JSON character length during `StatsResultCache.store`
 * without materializing a JSON string twice.
 */
@OptIn(ExperimentalSerializationApi::class)
private class JsonLengthCountingEncoder : AbstractEncoder() {
    override val serializersModule: SerializersModule = EmptySerializersModule()
    var length: Long = 0L
        private set

    override fun encodeElement(
        descriptor: SerialDescriptor,
        index: Int,
    ): Boolean {
        length += descriptor.getElementName(index).length + ELEMENT_OVERHEAD_CHARS
        return true
    }

    override fun encodeNull() {
        length += NULL_LITERAL_CHARS
    }

    override fun encodeBoolean(value: Boolean) {
        length += if (value) TRUE_LITERAL_CHARS else FALSE_LITERAL_CHARS
    }

    override fun encodeByte(value: Byte) {
        length += SHORT_NUMBER_CHARS
    }

    override fun encodeShort(value: Short) {
        length += SHORT_NUMBER_CHARS
    }

    override fun encodeInt(value: Int) {
        length += INT_NUMBER_CHARS
    }

    override fun encodeLong(value: Long) {
        length += LONG_NUMBER_CHARS
    }

    override fun encodeFloat(value: Float) {
        length += LONG_NUMBER_CHARS
    }

    override fun encodeDouble(value: Double) {
        length += LONG_NUMBER_CHARS
    }

    override fun encodeChar(value: Char) {
        length += CHAR_LITERAL_CHARS
    }

    override fun encodeString(value: String) {
        length += value.length + STRING_QUOTES_CHARS
    }

    override fun encodeEnum(
        enumDescriptor: SerialDescriptor,
        index: Int,
    ) {
        length += enumDescriptor.getElementName(index).length + STRING_QUOTES_CHARS
    }

    companion object {
        private const val ELEMENT_OVERHEAD_CHARS = 4L
        private const val NULL_LITERAL_CHARS = 4L
        private const val TRUE_LITERAL_CHARS = 4L
        private const val FALSE_LITERAL_CHARS = 5L
        private const val SHORT_NUMBER_CHARS = 4L
        private const val INT_NUMBER_CHARS = 8L
        private const val LONG_NUMBER_CHARS = 12L
        private const val CHAR_LITERAL_CHARS = 3L
        private const val STRING_QUOTES_CHARS = 2L
    }
}
