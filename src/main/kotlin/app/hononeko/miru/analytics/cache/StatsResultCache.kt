package app.hononeko.miru.analytics.cache

import app.hononeko.miru.MiruJson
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
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

private const val BYTES_PER_MEGABYTE = 1024L * 1024L
private const val DEFAULT_MAX_BYTES = 16L * BYTES_PER_MEGABYTE
private const val DEFAULT_TTL_MS = 5L * 60L * 1000L
private const val DEFAULT_MAX_ENTRIES = 512
private const val MAX_ENTRY_SHARE_DIVISOR = 4L
private const val INITIAL_CAPACITY = 16
private const val LOAD_FACTOR = 0.75f

/** Payloads at or above this threshold are pre-gzipped in the cache (matches Ktor's Compression minimumSize). */
internal const val PRECOMPRESS_MIN_BYTES = 1024
private const val GZIP_STREAM_BUFFER_BYTES = 4096
private const val GUNZIP_COPY_BUFFER_BYTES = 8192
private const val INITIAL_COMPRESSED_BUFFER_BYTES = 512
private const val ENTRY_FIXED_OVERHEAD_BYTES = 128L

/**
 * Pre-serialized (and pre-gzipped when >= [PRECOMPRESS_MIN_BYTES]) JSON payload held in [StatsResultCache].
 *
 * Storing compressed bytes rather than Kotlin DTO object graphs cuts retained heap by ~10–25× and avoids
 * re-serializing and re-compressing on every HTTP cache hit.
 */
class EncodedStatsPayload internal constructor(
    val gzipBytes: ByteArray?,
    val rawBytes: ByteArray?,
    val uncompressedSize: Int,
) {
    val isCompressed: Boolean
        get() = gzipBytes != null

    val storedSizeBytes: Int
        get() = gzipBytes?.size ?: rawBytes?.size ?: 0

    val retainedBytes: Long
        get() = storedSizeBytes.toLong() + ENTRY_FIXED_OVERHEAD_BYTES

    /** Streams the uncompressed UTF-8 JSON bytes into [output] without allocating a full uncompressed buffer. */
    fun writeUncompressedTo(output: OutputStream) {
        val raw = rawBytes
        if (raw != null) {
            output.write(raw)
            return
        }
        val gz = gzipBytes ?: return
        GZIPInputStream(ByteArrayInputStream(gz), GUNZIP_COPY_BUFFER_BYTES).use { input ->
            val buf = ByteArray(GUNZIP_COPY_BUFFER_BYTES)
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                output.write(buf, 0, read)
            }
        }
    }

    /** Decodes the cached JSON back into [T] (used only by direct Kotlin callers/tests, never on HTTP hits). */
    @OptIn(ExperimentalSerializationApi::class)
    internal fun <T : Any> decode(serializer: KSerializer<T>): T {
        val raw = rawBytes
        if (raw != null) {
            return MiruJson.decodeFromStream(serializer, ByteArrayInputStream(raw))
        }
        val gz = gzipBytes ?: ByteArray(0)
        return GZIPInputStream(ByteArrayInputStream(gz), GUNZIP_COPY_BUFFER_BYTES).use { input ->
            MiruJson.decodeFromStream(serializer, input)
        }
    }
}

/**
 * HTTP-layer return wrapper for cached stats endpoints: either a pre-serialized/pre-gzipped cache payload
 * ([PreEncoded]) or a direct DTO ([Direct], used when the stats cache is disabled or on standby followers).
 */
sealed interface StatsHttpResponse<out T : Any> {
    data class PreEncoded<T : Any>(
        val payload: EncodedStatsPayload,
    ) : StatsHttpResponse<T>

    data class Direct<T : Any>(
        val value: T,
    ) : StatsHttpResponse<T>
}

/** A stats endpoint whose payloads [StatsResultCache] holds: its metrics label and its response type. */
sealed class StatsCacheEndpoint<T : Any>(
    val label: String,
    private val type: Class<T>,
    private val serializer: KSerializer<T>,
) {
    internal fun cast(value: Any): T = type.cast(value)

    @OptIn(ExperimentalSerializationApi::class)
    internal fun encode(value: Any): EncodedStatsPayload {
        val typed = cast(value)
        val out = ThresholdGzipOutputStream(PRECOMPRESS_MIN_BYTES)
        MiruJson.encodeToStream(serializer, typed, out)
        return out.toEncodedPayload()
    }

    internal fun decode(payload: EncodedStatsPayload): T = payload.decode(serializer)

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
    /** Optional endpoint-specific variant discriminator (e.g. overview/user `granularity`, transcode-causes `scope`). */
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
 * Thread-safe in-memory LRU cache of pre-serialized, pre-gzipped stats payloads, bounded by entry count and
 * exact retained byte size.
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
    private val weigher: ((StatsCacheEndpoint<*>, Any) -> Long)? = null,
    private val isCacheActive: () -> Boolean = { true },
    val readBulkhead: AnalyticsReadBulkhead? = null,
) {
    init {
        require(maxBytes >= 0) { "maxBytes must be >= 0" }
        require(ttlMs > 0) { "ttlMs must be > 0" }
        require(maxEntries >= 0) { "maxEntries must be >= 0" }
        require(maxEntryBytes >= 0) { "maxEntryBytes must be >= 0" }
    }

    private class Entry(
        val payload: EncodedStatsPayload,
        val weight: Long,
        val expiresAtMs: Long,
    )

    private class InFlightOutcome(
        val payload: EncodedStatsPayload,
        val value: Any,
    )

    private val generation = AtomicLong(0L)
    private val lock = Any()
    private val entries = LinkedHashMap<StatsCacheKey<*>, Entry>(INITIAL_CAPACITY, LOAD_FACTOR, true)
    private var currentBytes = 0L
    private val inFlight = ConcurrentHashMap<StatsCacheKey<*>, CompletableDeferred<Either<MiruError, InFlightOutcome>>>()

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
     * Returns the decoded payload cached for [key] at [nowMs], or runs [compute] once for every caller waiting on
     * [key] and caches the pre-serialized/pre-gzipped bytes. Errors are shared with waiting callers, never cached.
     */
    suspend fun <T : Any> getOrCompute(
        key: StatsCacheKey<T>,
        nowMs: Long,
        compute: suspend () -> Either<MiruError, T>,
    ): Either<MiruError, T> {
        if (!enabled) return runGuarded(key.endpoint.label, compute)
        while (true) {
            lookup(key, nowMs)?.let { cached ->
                listener?.onLookup(key.endpoint, true)
                return Either.Right(key.endpoint.decode(cached))
            }
            val pending = CompletableDeferred<Either<MiruError, InFlightOutcome>>()
            val running = inFlight.putIfAbsent(key, pending)
            if (running == null) {
                return lead(key, nowMs, pending, compute).map { outcome ->
                    outcome.value?.let { key.endpoint.cast(it) } ?: key.endpoint.decode(outcome.payload)
                }
            }
            val shared =
                try {
                    running.await()
                } catch (_: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    continue
                }
            listener?.onLookup(key.endpoint, true)
            return shared.map { key.endpoint.cast(it.value) }
        }
    }

    /**
     * HTTP fast path: returns pre-serialized/pre-gzipped [EncodedStatsPayload] directly on both hits and misses
     * (encoding and compressing at most once), or [StatsHttpResponse.Direct] when the cache is disabled.
     */
    suspend fun <T : Any> getOrComputeEncoded(
        key: StatsCacheKey<T>,
        nowMs: Long,
        compute: suspend () -> Either<MiruError, T>,
    ): Either<MiruError, StatsHttpResponse<T>> {
        if (!enabled) return runGuarded(key.endpoint.label, compute).map { StatsHttpResponse.Direct(it) }
        while (true) {
            lookup(key, nowMs)?.let { cached ->
                listener?.onLookup(key.endpoint, true)
                return Either.Right(StatsHttpResponse.PreEncoded(cached))
            }
            val pending = CompletableDeferred<Either<MiruError, InFlightOutcome>>()
            val running = inFlight.putIfAbsent(key, pending)
            if (running == null) {
                return lead(key, nowMs, pending, compute).map { StatsHttpResponse.PreEncoded(it.payload) }
            }
            val shared =
                try {
                    running.await()
                } catch (_: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    continue
                }
            listener?.onLookup(key.endpoint, true)
            return shared.map { StatsHttpResponse.PreEncoded(it.payload) }
        }
    }

    private class LeadResult(
        val payload: EncodedStatsPayload,
        val value: Any?,
    )

    private suspend fun <T : Any> lead(
        key: StatsCacheKey<T>,
        nowMs: Long,
        pending: CompletableDeferred<Either<MiruError, InFlightOutcome>>,
        compute: suspend () -> Either<MiruError, T>,
    ): Either<MiruError, LeadResult> {
        var outcome: Either<MiruError, InFlightOutcome>? = null
        try {
            // A previous run may have stored it between this caller's lookup and taking the lead
            val stored = lookup(key, nowMs)
            if (stored != null) {
                listener?.onLookup(key.endpoint, true)
                // Cancel pending in finally so any waiter that attached re-loops and hits the stored cache entry directly
                return Either.Right(LeadResult(payload = stored, value = null))
            }
            listener?.onLookup(key.endpoint, false)
            val computed = runGuarded(key.endpoint.label, compute)
            val encodedOutcome =
                computed.map { value ->
                    val payload = key.endpoint.encode(value)
                    val weight = weigher?.invoke(key.endpoint, value) ?: payload.retainedBytes
                    store(key, payload, weight, nowMs)
                    InFlightOutcome(payload = payload, value = value)
                }
            outcome = encodedOutcome
            return encodedOutcome.map { LeadResult(payload = it.payload, value = it.value) }
        } finally {
            // Stored before the slot is released, so a caller arriving now either waits here or finds the entry.
            // When the run threw, was cancelled, or hit a concurrent store, waiters re-loop cleanly.
            val finished = outcome
            if (finished != null) pending.complete(finished) else pending.cancel()
            inFlight.remove(key, pending)
        }
    }

    private suspend fun <T : Any> runGuarded(
        operation: String,
        compute: suspend () -> Either<MiruError, T>,
    ): Either<MiruError, T> = readBulkhead?.withPermit(operation, compute) ?: compute()

    private fun lookup(
        key: StatsCacheKey<*>,
        nowMs: Long,
    ): EncodedStatsPayload? =
        synchronized(lock) {
            val entry = entries[key] ?: return null
            if (nowMs >= entry.expiresAtMs) {
                entries.remove(key)
                currentBytes -= entry.weight
                return null
            }
            entry.payload
        }

    private fun store(
        key: StatsCacheKey<*>,
        payload: EncodedStatsPayload,
        weight: Long,
        nowMs: Long,
    ) {
        if (!enabled) return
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
            entries[key] = Entry(payload = payload, weight = weight, expiresAtMs = nowMs + ttlMs)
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

/** Retained cache bytes for [value] after JSON serialization and threshold gzip compression. */
internal fun estimatedRetainedBytes(
    endpoint: StatsCacheEndpoint<*>,
    value: Any,
): Long = endpoint.encode(value).retainedBytes

/**
 * Streaming [OutputStream] that buffers small payloads (< [thresholdBytes]) uncompressed and automatically
 * switches to streaming [GZIPOutputStream] the moment a payload reaches [thresholdBytes], avoiding large
 * intermediate uncompressed buffers in heap.
 */
private class ThresholdGzipOutputStream(
    private val thresholdBytes: Int,
) : OutputStream() {
    private val prefix = ByteArray(thresholdBytes)
    private var prefixLen = 0
    private var totalBytes = 0
    private var compressedOut: ByteArrayOutputStream? = null
    private var gzipOut: GZIPOutputStream? = null

    override fun write(b: Int) {
        val gz = gzipOut
        if (gz != null) {
            gz.write(b)
            totalBytes++
            return
        }
        if (prefixLen + 1 >= thresholdBytes) {
            promoteToGzip()
            val promoted = gzipOut
            promoted?.write(b)
        } else {
            prefix[prefixLen++] = b.toByte()
        }
        totalBytes++
    }

    override fun write(
        b: ByteArray,
        off: Int,
        len: Int,
    ) {
        if (len <= 0) return
        val gz = gzipOut
        if (gz != null) {
            gz.write(b, off, len)
            totalBytes += len
            return
        }
        if (prefixLen + len >= thresholdBytes) {
            promoteToGzip()
            gzipOut?.write(b, off, len)
        } else {
            System.arraycopy(b, off, prefix, prefixLen, len)
            prefixLen += len
        }
        totalBytes += len
    }

    private fun promoteToGzip() {
        val baos = ByteArrayOutputStream(INITIAL_COMPRESSED_BUFFER_BYTES)
        val gz = GZIPOutputStream(baos, GZIP_STREAM_BUFFER_BYTES)
        if (prefixLen > 0) {
            gz.write(prefix, 0, prefixLen)
            prefixLen = 0
        }
        compressedOut = baos
        gzipOut = gz
    }

    fun toEncodedPayload(): EncodedStatsPayload {
        val gz = gzipOut
        val baos = compressedOut
        if (gz != null && baos != null) {
            gz.close()
            return EncodedStatsPayload(
                gzipBytes = baos.toByteArray(),
                rawBytes = null,
                uncompressedSize = totalBytes,
            )
        }
        return EncodedStatsPayload(
            gzipBytes = null,
            rawBytes = prefix.copyOf(prefixLen),
            uncompressedSize = totalBytes,
        )
    }
}
