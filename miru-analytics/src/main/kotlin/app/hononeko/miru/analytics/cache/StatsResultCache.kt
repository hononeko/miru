package app.hononeko.miru.analytics.cache

import app.hononeko.miru.analytics.service.AnalyticsMetric
import app.hononeko.miru.analytics.service.ClientStats
import app.hononeko.miru.analytics.service.DailyMediaResult
import app.hononeko.miru.analytics.service.HeatmapStats
import app.hononeko.miru.analytics.service.OverviewStats
import app.hononeko.miru.analytics.service.PersonalRequestFunnelResult
import app.hononeko.miru.analytics.service.RequestFunnelRequestersResult
import app.hononeko.miru.analytics.service.RequestFunnelResult
import app.hononeko.miru.analytics.service.TopStatsResult
import app.hononeko.miru.analytics.service.TranscodeCausesStats
import app.hononeko.miru.analytics.service.UserStats
import app.hononeko.miru.analytics.service.WrappedStats
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.library.BundleStorageRoi as BundleStorageRoiResult
import app.hononeko.miru.library.LibraryStorageRoi as LibraryStorageRoiResult
import app.hononeko.miru.library.SectionStorageRoi as SectionStorageRoiResult
import arrow.core.Either
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.json.decodeFromStream
import kotlinx.serialization.json.encodeToStream
import org.slf4j.LoggerFactory
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

private const val BYTES_PER_MEGABYTE = 1024L * 1024L
private const val DEFAULT_MAX_BYTES = 16L * BYTES_PER_MEGABYTE
private const val DEFAULT_TTL_MS = 5L * 60L * 1000L
private const val DEFAULT_STALE_WHILE_REVALIDATE_MS = 0L
private const val DEFAULT_MAX_ENTRIES = 512
private const val MAX_ENTRY_SHARE_DIVISOR = 4L
private const val INITIAL_CAPACITY = 16
private const val LOAD_FACTOR = 0.75f
private const val MAX_SCOPED_INVALIDATION_LOG = 512
private const val MAX_FOLLOWER_CANCELLATION_RETRIES = 3

/** Payloads at or above this threshold are pre-gzipped in the cache (matches Ktor's Compression minimumSize). */
internal const val PRECOMPRESS_MIN_BYTES = 1024
private const val GZIP_STREAM_BUFFER_BYTES = 4096
private const val GUNZIP_COPY_BUFFER_BYTES = 8192
private const val INITIAL_COMPRESSED_BUFFER_BYTES = 512

/**
 * Calibrated fixed JVM heap overhead per cached entry (64-bit compressed OOPs):
 * LinkedHashMap node + table slot (~48 B) + Entry + optional deadline box (~56 B) +
 * EncodedStatsPayload + byte[] header (~48 B) + StatsCacheKey + boxed utcDay + typical key strings/scope (~232 B).
 */
internal const val ENTRY_FIXED_OVERHEAD_BYTES = 384L

private val statsCacheLogger = LoggerFactory.getLogger(StatsResultCache::class.java)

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

/** A stats endpoint whose payloads [StatsResultCache] holds: its metrics label, category, and response type. */
sealed class StatsCacheEndpoint<T : Any>(
    val label: String,
    private val type: Class<T>,
    private val serializer: KSerializer<T>,
    val isLibraryBacked: Boolean = false,
    val isPlaybackBacked: Boolean = !isLibraryBacked,
    val isRequestBacked: Boolean = false,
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

    object Overview : StatsCacheEndpoint<OverviewStats>(
        "overview",
        OverviewStats::class.java,
        OverviewStats.serializer(),
    )

    object OverviewDailyMedia : StatsCacheEndpoint<DailyMediaResult>(
        "overview_daily_media",
        DailyMediaResult::class.java,
        DailyMediaResult.serializer(),
    )

    object User : StatsCacheEndpoint<UserStats>("user", UserStats::class.java, UserStats.serializer())

    object UserDailyMedia : StatsCacheEndpoint<DailyMediaResult>(
        "user_daily_media",
        DailyMediaResult::class.java,
        DailyMediaResult.serializer(),
    )

    object Heatmap : StatsCacheEndpoint<HeatmapStats>(
        "heatmap",
        HeatmapStats::class.java,
        HeatmapStats.serializer(),
    )

    object Clients : StatsCacheEndpoint<ClientStats>(
        "clients",
        ClientStats::class.java,
        ClientStats.serializer(),
    )

    object TranscodeCauses : StatsCacheEndpoint<TranscodeCausesStats>(
        "transcode_causes",
        TranscodeCausesStats::class.java,
        TranscodeCausesStats.serializer(),
    )

    object Top : StatsCacheEndpoint<TopStatsResult>(
        "top",
        TopStatsResult::class.java,
        TopStatsResult.serializer(),
    )

    object Wrapped : StatsCacheEndpoint<WrappedStats>(
        "wrapped",
        WrappedStats::class.java,
        WrappedStats.serializer(),
    )

    object LibraryStorageRoi : StatsCacheEndpoint<LibraryStorageRoiResult>(
        "library_storage_roi",
        LibraryStorageRoiResult::class.java,
        LibraryStorageRoiResult.serializer(),
        isLibraryBacked = true,
        isPlaybackBacked = true,
    )

    object SectionStorageRoi : StatsCacheEndpoint<SectionStorageRoiResult>(
        "section_storage_roi",
        SectionStorageRoiResult::class.java,
        SectionStorageRoiResult.serializer(),
        isLibraryBacked = true,
        isPlaybackBacked = true,
    )

    object BundleStorageRoi : StatsCacheEndpoint<BundleStorageRoiResult>(
        "bundle_storage_roi",
        BundleStorageRoiResult::class.java,
        BundleStorageRoiResult.serializer(),
        isLibraryBacked = true,
        isPlaybackBacked = true,
    )

    object RequestFunnel : StatsCacheEndpoint<RequestFunnelResult>(
        "request_funnel",
        RequestFunnelResult::class.java,
        RequestFunnelResult.serializer(),
        isLibraryBacked = true,
        isPlaybackBacked = true,
        isRequestBacked = true,
    )

    object RequestFunnelRequesters : StatsCacheEndpoint<RequestFunnelRequestersResult>(
        "request_funnel_requesters",
        RequestFunnelRequestersResult::class.java,
        RequestFunnelRequestersResult.serializer(),
        isLibraryBacked = true,
        isPlaybackBacked = true,
        isRequestBacked = true,
    )

    object PersonalRequestFunnel : StatsCacheEndpoint<PersonalRequestFunnelResult>(
        "personal_request_funnel",
        PersonalRequestFunnelResult::class.java,
        PersonalRequestFunnelResult.serializer(),
        isLibraryBacked = true,
        isPlaybackBacked = true,
        isRequestBacked = true,
    )
}

/**
 * Everything a cached stats payload depends on besides the database, which [generation] snapshots at read start.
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
) {
    internal fun canonical(): StatsCacheKey<T> {
        val canonicalTz = canonicalizeTimeZoneId(timeZoneId)
        return if (generation == 0L && canonicalTz == timeZoneId) {
            this
        } else {
            copy(generation = 0L, timeZoneId = canonicalTz)
        }
    }

    /**
     * Coarse, expensive analytics queries (`365d`, `all`, `wrapped`, `storage-roi`) are eligible for bounded
     * stale-while-revalidate serving; short rolling ranges (`7d`, `30d`, `90d`, `heatmap`) always hard-evict.
     */
    fun isStaleWhileRevalidateEligible(): Boolean =
        when (endpoint) {
            StatsCacheEndpoint.Wrapped,
            StatsCacheEndpoint.LibraryStorageRoi,
            StatsCacheEndpoint.SectionStorageRoi,
            StatsCacheEndpoint.BundleStorageRoi,
            -> true
            StatsCacheEndpoint.Overview,
            StatsCacheEndpoint.User,
            StatsCacheEndpoint.Clients,
            StatsCacheEndpoint.TranscodeCauses,
            StatsCacheEndpoint.Top,
            StatsCacheEndpoint.RequestFunnel,
            StatsCacheEndpoint.RequestFunnelRequesters,
            StatsCacheEndpoint.PersonalRequestFunnel,
            -> period == "365d" || period == "all" || period == "0d"
            StatsCacheEndpoint.Heatmap,
            StatsCacheEndpoint.OverviewDailyMedia,
            StatsCacheEndpoint.UserDailyMedia,
            -> false
        }
}

enum class StatsCacheEvictionReason(
    val label: String,
) {
    CAPACITY("capacity"),
    EXPIRED("expired"),
}

enum class StatsCacheInvalidationScope(
    val label: String,
) {
    ALL("all"),
    PLAYBACK("playback"),
    LIBRARY("library"),
    USER("user"),
    REQUESTS("requests"),
}

fun interface StatsCacheListener {
    /** [hit] is true when the payload came without a scan of its own, including by joining one already running. */
    fun onLookup(
        endpoint: StatsCacheEndpoint<*>,
        hit: Boolean,
    )

    /** Called when an SWR-eligible entry is served stale while triggering a background refresh. */
    fun onStaleHit(endpoint: StatsCacheEndpoint<*>) {}

    /** Called when an entry is removed due to capacity pressure or expiry. */
    fun onEviction(reason: StatsCacheEvictionReason) {}

    /** Called when a cache invalidation runs with a bounded [scope]. */
    fun onInvalidation(scope: StatsCacheInvalidationScope) {}
}

/**
 * Thread-safe in-memory LRU cache of pre-serialized, pre-gzipped stats payloads, bounded by entry count and
 * exact retained byte size, with scoped invalidation and optional stale-while-revalidate (SWR) background refresh.
 *
 * - Scoped invalidation ([invalidatePlayback], [invalidateLibrary], [invalidateLibraries], [invalidateUser])
 *   targets only matching server/viewer/endpoint entries, keeping unrelated entries warm while preventing
 *   concurrent pre-write reads from overwriting newer database state.
 * - Security/RBAC/account/server/bulk-import/leadership transitions call [invalidateAll] for immediate hard
 *   eviction and cancellation of any in-flight background refreshes.
 * - When [staleWhileRevalidateMs] > 0, coarse queries ([StatsCacheKey.isStaleWhileRevalidateEligible]) can serve
 *   briefly stale pre-gzipped payloads within the bounded grace window while coalescing a single background
 *   refresh through `inFlight` (guarded by [readBulkhead]).
 */
@Suppress("TooManyFunctions")
class StatsResultCache(
    private val maxBytes: Long = DEFAULT_MAX_BYTES,
    private val ttlMs: Long = DEFAULT_TTL_MS,
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
    private val maxEntryBytes: Long = maxBytes / MAX_ENTRY_SHARE_DIVISOR,
    private val weigher: ((StatsCacheEndpoint<*>, Any) -> Long)? = null,
    private val isCacheActive: () -> Boolean = { true },
    val readBulkhead: AnalyticsReadBulkhead? = null,
    private val staleWhileRevalidateMs: Long = DEFAULT_STALE_WHILE_REVALIDATE_MS,
    refreshScope: CoroutineScope? = null,
    private val clock: (() -> Long)? = null,
    val analyticsTelemetry: AnalyticsQueryTelemetry? = null,
    @Volatile var listener: StatsCacheListener? = null,
) : AutoCloseable {
    init {
        require(maxBytes >= 0) { "maxBytes must be >= 0" }
        require(ttlMs > 0) { "ttlMs must be > 0" }
        require(maxEntries >= 0) { "maxEntries must be >= 0" }
        require(maxEntryBytes >= 0) { "maxEntryBytes must be >= 0" }
        require(staleWhileRevalidateMs >= 0) { "staleWhileRevalidateMs must be >= 0" }
    }

    private class Entry(
        val payload: EncodedStatsPayload,
        val weight: Long,
        val expiresAtMs: Long,
        var mutatedStaleUntilMs: Long? = null,
    ) {
        fun hardExpiryMs(
            swrEligible: Boolean,
            swrGraceMs: Long,
        ): Long {
            if (!swrEligible) return expiresAtMs
            val ttlHardExpiry = expiresAtMs + swrGraceMs
            val mutatedDeadline = mutatedStaleUntilMs
            return if (mutatedDeadline != null) minOf(mutatedDeadline, ttlHardExpiry) else ttlHardExpiry
        }
    }

    private sealed interface LookupResult {
        data object Miss : LookupResult

        data class Fresh(
            val payload: EncodedStatsPayload,
        ) : LookupResult

        data class Stale(
            val payload: EncodedStatsPayload,
        ) : LookupResult
    }

    private sealed interface InvalidationScope {
        fun matches(key: StatsCacheKey<*>): Boolean

        data class Playback(
            val serverId: String?,
            val userId: String?,
        ) : InvalidationScope {
            override fun matches(key: StatsCacheKey<*>): Boolean {
                if (!key.endpoint.isPlaybackBacked) return false
                if (serverId != null && key.serverId != null && key.serverId != serverId) return false
                return userId == null || key.scopedUserIds == null || userId in key.scopedUserIds || key.viewerId == userId
            }
        }

        data class Library(
            val serverIds: Set<String>?,
        ) : InvalidationScope {
            override fun matches(key: StatsCacheKey<*>): Boolean {
                if (!key.endpoint.isLibraryBacked) return false
                return serverIds == null || key.serverId == null || key.serverId in serverIds
            }
        }

        data class User(
            val userId: String,
            val serverId: String?,
        ) : InvalidationScope {
            override fun matches(key: StatsCacheKey<*>): Boolean {
                if (!key.endpoint.isPlaybackBacked) return false
                if (serverId != null && key.serverId != null && key.serverId != serverId) return false
                return key.scopedUserIds == null || userId in key.scopedUserIds || key.viewerId == userId
            }
        }

        data object Requests : InvalidationScope {
            override fun matches(key: StatsCacheKey<*>): Boolean = key.endpoint.isRequestBacked
        }
    }

    private class ScopedInvalidation(
        val seq: Long,
        val scope: InvalidationScope,
        val hard: Boolean,
        val atMs: Long,
    )

    internal class InFlightOutcome(
        val payload: EncodedStatsPayload?,
        val value: Any?,
    )

    internal class InFlightEntry(
        val readGeneration: Long,
        val deferred: CompletableDeferred<Either<MiruError, InFlightOutcome>>,
    )

    private val generation = AtomicLong(0L)
    private val lock = Any()
    private val entries = LinkedHashMap<StatsCacheKey<*>, Entry>(INITIAL_CAPACITY, LOAD_FACTOR, true)
    private val scopedInvalidations = ArrayDeque<ScopedInvalidation>()
    private var globalHardGeneration = 0L
    private var minRetainedSeq = 0L
    private var currentBytes = 0L
    private var minHardExpiryMs = Long.MAX_VALUE
    internal val inFlight = ConcurrentHashMap<StatsCacheKey<*>, InFlightEntry>()

    private val ownsRefreshScope = refreshScope == null && staleWhileRevalidateMs > 0L
    private val effectiveRefreshScope: CoroutineScope? =
        refreshScope ?: if (ownsRefreshScope) {
            CoroutineScope(SupervisorJob() + Dispatchers.IO + CoroutineName("stats-cache-swr"))
        } else {
            null
        }
    private val activeRefreshJobs = ConcurrentHashMap.newKeySet<Job>()
    private val closed = AtomicBoolean(false)

    val managedRefreshScope: CoroutineScope?
        get() = if (ownsRefreshScope) effectiveRefreshScope else null

    val enabled: Boolean
        get() = maxBytes > 0 && maxEntries > 0 && isCacheActive()

    fun currentGeneration(): Long = generation.get()

    /** Immediate hard invalidation of every cached entry and cancellation of active SWR refreshes. */
    fun invalidateAll() {
        val seq =
            synchronized(lock) {
                val nextSeq = generation.incrementAndGet()
                globalHardGeneration = nextSeq
                minRetainedSeq = nextSeq
                scopedInvalidations.clear()
                entries.clear()
                currentBytes = 0L
                minHardExpiryMs = Long.MAX_VALUE
                nextSeq
            }
        evictStaleInFlight(scope = null, invalidatedAtSeq = seq)
        cancelBackgroundRefreshes()
        listener?.onInvalidation(StatsCacheInvalidationScope.ALL)
    }

    /** Alias for [invalidateAll]. Call after a write commits, never before. */
    fun invalidate() {
        invalidateAll()
    }

    /**
     * Scoped invalidation for a playback commit affecting [serverId] and [userId].
     *
     * Leaves unrelated servers and unrelated restricted viewers warm while invalidating matching playback-backed
     * stats (including matching `StorageRoi` entries). When SWR is enabled, matching coarse entries (`365d`, `all`,
     * `wrapped`, `storage-roi`) transition to stale within [staleWhileRevalidateMs] rather than hard-evicting;
     * short rolling ranges are evicted immediately.
     */
    fun invalidatePlayback(
        serverId: String?,
        userId: String? = null,
        nowMs: Long = currentTimeMs(),
    ) {
        applyScopedInvalidation(
            scope = InvalidationScope.Playback(serverId = serverId, userId = userId),
            hard = false,
            nowMs = nowMs,
        )
        listener?.onInvalidation(StatsCacheInvalidationScope.PLAYBACK)
    }

    /**
     * Immediate hard scoped invalidation for a library sync affecting [serverId].
     *
     * Hard-evicts matching library-backed (`StorageRoi`) entries for [serverId] (and cross-server
     * `serverId == null` aggregates) so explicit/scheduled library syncs immediately expose updated
     * footprints and quality tiers, while leaving playback-backed stats and other servers' `StorageRoi`
     * entries warm. `StorageRoi` entries still use SWR on TTL expiry.
     */
    fun invalidateLibrary(
        serverId: String?,
        nowMs: Long = currentTimeMs(),
    ) {
        val targets = serverId?.let(::setOf)
        applyScopedInvalidation(
            scope = InvalidationScope.Library(serverIds = targets),
            hard = true,
            nowMs = nowMs,
        )
        listener?.onInvalidation(StatsCacheInvalidationScope.LIBRARY)
    }

    /** Immediate hard scoped invalidation for a library sync batch spanning [serverIds]. */
    fun invalidateLibraries(
        serverIds: Set<String>,
        nowMs: Long = currentTimeMs(),
    ) {
        if (serverIds.isEmpty()) return
        applyScopedInvalidation(
            scope = InvalidationScope.Library(serverIds = serverIds),
            hard = true,
            nowMs = nowMs,
        )
        listener?.onInvalidation(StatsCacheInvalidationScope.LIBRARY)
    }

    /**
     * Immediate hard scoped invalidation for media-user profile/alias mutations affecting [userId].
     *
     * Hard-evicts matching viewer and admin playback stats (never serving stale display names) while leaving
     * unrelated viewers, unrelated servers, and `StorageRoi` entries warm.
     */
    fun invalidateUser(
        userId: String,
        serverId: String? = null,
        nowMs: Long = currentTimeMs(),
    ) {
        applyScopedInvalidation(
            scope = InvalidationScope.User(userId = userId, serverId = serverId),
            hard = true,
            nowMs = nowMs,
        )
        listener?.onInvalidation(StatsCacheInvalidationScope.USER)
    }

    /**
     * Immediate hard scoped invalidation for media-request sync/triage/config mutations.
     *
     * Evicts only request-funnel entries (`RequestFunnel`, `RequestFunnelRequesters`,
     * `PersonalRequestFunnel`) while leaving playback, wrapped, and library storage-ROI caches warm.
     */
    fun invalidateRequests(nowMs: Long = currentTimeMs()) {
        applyScopedInvalidation(
            scope = InvalidationScope.Requests,
            hard = true,
            nowMs = nowMs,
        )
        listener?.onInvalidation(StatsCacheInvalidationScope.REQUESTS)
    }

    /** Cancels any in-flight background SWR refresh coroutines. */
    fun cancelBackgroundRefreshes() {
        for (job in activeRefreshJobs) {
            job.cancel()
        }
    }

    /** Cancels background SWR refreshes and shuts down any internally owned coroutine scope. */
    override fun close() {
        closed.set(true)
        cancelBackgroundRefreshes()
        if (ownsRefreshScope) {
            effectiveRefreshScope?.cancel()
        }
    }

    fun entryCount(): Int = synchronized(lock) { entries.size }

    fun sizeBytes(): Long = synchronized(lock) { currentBytes }

    fun activeBackgroundRefreshCount(): Int = activeRefreshJobs.size

    /**
     * Returns the decoded payload cached for [key] at [nowMs], or runs [compute] once for every caller waiting on
     * [key] and caches the pre-serialized/pre-gzipped bytes when [enabled]. When [!enabled] (disabled cache or
     * standby follower), concurrent identical requests still coalesce through [inFlight] without persisting entries.
     * Errors are shared with waiting callers, never cached.
     */
    suspend fun <T : Any> getOrCompute(
        key: StatsCacheKey<T>,
        nowMs: Long,
        compute: suspend () -> Either<MiruError, T>,
    ): Either<MiruError, T> =
        getOrComputeInternal(
            key = key,
            nowMs = nowMs,
            compute = compute,
            onHit = { payload -> key.endpoint.decode(payload) },
            onOutcome = { outcome, _ -> resolveDecoded(key.endpoint, outcome) },
        )

    /**
     * HTTP fast path: returns pre-serialized/pre-gzipped [EncodedStatsPayload] directly on both hits and misses
     * (encoding and compressing at most once), or [StatsHttpResponse.Direct] when the cache is disabled while
     * still coalescing concurrent identical requests through [inFlight].
     */
    suspend fun <T : Any> getOrComputeEncoded(
        key: StatsCacheKey<T>,
        nowMs: Long,
        compute: suspend () -> Either<MiruError, T>,
    ): Either<MiruError, StatsHttpResponse<T>> =
        getOrComputeInternal(
            key = key,
            nowMs = nowMs,
            compute = compute,
            onHit = { payload -> StatsHttpResponse.PreEncoded(payload) },
            onOutcome = { outcome, cacheEnabled -> resolveHttpResponse(key.endpoint, outcome, preferPreEncoded = cacheEnabled) },
        )

    private suspend fun <T : Any, R : Any> getOrComputeInternal(
        key: StatsCacheKey<T>,
        nowMs: Long,
        compute: suspend () -> Either<MiruError, T>,
        onHit: (EncodedStatsPayload) -> R,
        onOutcome: (InFlightOutcome, Boolean) -> R,
    ): Either<MiruError, R> {
        val logicalKey = key.canonical()
        val readGeneration = key.generation
        var cancellationRetries = 0
        while (true) {
            val cacheEnabled = enabled
            if (cacheEnabled) {
                when (val found = lookup(logicalKey, nowMs)) {
                    is LookupResult.Fresh -> {
                        listener?.onLookup(key.endpoint, true)
                        return Either.Right(onHit(found.payload))
                    }
                    is LookupResult.Stale -> {
                        listener?.onLookup(key.endpoint, true)
                        listener?.onStaleHit(key.endpoint)
                        scheduleBackgroundRefresh(logicalKey, currentGeneration(), nowMs, compute)
                        return Either.Right(onHit(found.payload))
                    }
                    LookupResult.Miss -> Unit
                }
            }
            val candidate = InFlightEntry(readGeneration = readGeneration, deferred = CompletableDeferred())
            val running = inFlight.putIfAbsent(logicalKey, candidate)
            val staleRunning = running != null && isFlightStaleFor(logicalKey, running.readGeneration, readGeneration)
            if (running == null || (staleRunning && inFlight.replace(logicalKey, running, candidate))) {
                return lead(
                    logicalKey = logicalKey,
                    readGeneration = readGeneration,
                    nowMs = nowMs,
                    entry = candidate,
                    compute = compute,
                    recordMiss = cacheEnabled,
                    allowStaleStore = false,
                    encodeAndStore = cacheEnabled,
                ).map { outcome -> onOutcome(outcome, cacheEnabled) }
            }
            if (staleRunning) {
                continue
            }
            val shared =
                try {
                    running.deferred.await()
                } catch (ce: CancellationException) {
                    currentCoroutineContext().ensureActive()
                    if (cancellationRetries++ >= MAX_FOLLOWER_CANCELLATION_RETRIES) throw ce
                    continue
                }
            if (cacheEnabled) {
                listener?.onLookup(key.endpoint, true)
            }
            return shared.map { outcome -> onOutcome(outcome, cacheEnabled) }
        }
    }

    internal suspend fun <T : Any> lead(
        logicalKey: StatsCacheKey<T>,
        readGeneration: Long,
        nowMs: Long,
        entry: InFlightEntry,
        compute: suspend () -> Either<MiruError, T>,
        recordMiss: Boolean,
        allowStaleStore: Boolean,
        encodeAndStore: Boolean,
    ): Either<MiruError, InFlightOutcome> {
        var outcome: Either<MiruError, InFlightOutcome>? = null
        var failure: Throwable? = null
        try {
            val shouldCache = encodeAndStore && enabled
            if (shouldCache) {
                // A previous run may have stored a fresh payload between this caller's lookup and taking the lead
                val stored = lookup(logicalKey, nowMs)
                if (stored is LookupResult.Fresh) {
                    if (recordMiss) listener?.onLookup(logicalKey.endpoint, true)
                    val freshOutcome = Either.Right(InFlightOutcome(payload = stored.payload, value = null))
                    outcome = freshOutcome
                    return freshOutcome
                }
            }
            if (recordMiss) listener?.onLookup(logicalKey.endpoint, false)
            val computed = runGuarded(logicalKey.endpoint.label, compute)
            val storeNowMs = if (allowStaleStore) clock?.invoke() ?: nowMs else nowMs
            val flightOutcome =
                computed.map { value ->
                    val payload =
                        if (shouldCache && enabled) {
                            val encoded = logicalKey.endpoint.encode(value)
                            val weight = weigher?.invoke(logicalKey.endpoint, value) ?: encoded.retainedBytes
                            store(logicalKey, readGeneration, encoded, weight, storeNowMs, allowStaleStore)
                            encoded
                        } else {
                            null
                        }
                    InFlightOutcome(payload = payload, value = value)
                }
            outcome = flightOutcome
            return flightOutcome
        } catch (ce: CancellationException) {
            failure = ce
            throw ce
        } catch (t: Throwable) {
            failure = t
            throw t
        } finally {
            // Remove from inFlight strictly before waking waiters so retries never observe a completed deferred.
            inFlight.remove(logicalKey, entry)
            val finished = outcome
            val thrown = failure
            when {
                finished != null -> entry.deferred.complete(finished)
                thrown is CancellationException -> entry.deferred.cancel(thrown)
                thrown != null -> entry.deferred.completeExceptionally(thrown)
                else -> entry.deferred.cancel()
            }
        }
    }

    private fun <T : Any> resolveDecoded(
        endpoint: StatsCacheEndpoint<T>,
        outcome: InFlightOutcome,
    ): T = outcome.value?.let { endpoint.cast(it) } ?: endpoint.decode(checkNotNull(outcome.payload))

    private fun <T : Any> resolveHttpResponse(
        endpoint: StatsCacheEndpoint<T>,
        outcome: InFlightOutcome,
        preferPreEncoded: Boolean,
    ): StatsHttpResponse<T> {
        val payload = outcome.payload
        return if (preferPreEncoded && payload != null) {
            StatsHttpResponse.PreEncoded(payload)
        } else {
            StatsHttpResponse.Direct(resolveDecoded(endpoint, outcome))
        }
    }

    private fun <T : Any> scheduleBackgroundRefresh(
        logicalKey: StatsCacheKey<T>,
        readGeneration: Long,
        triggerNowMs: Long,
        compute: suspend () -> Either<MiruError, T>,
    ) {
        if (closed.get() || !enabled) return
        val scope = effectiveRefreshScope ?: return
        if (!scope.isActive) return
        val pending = CompletableDeferred<Either<MiruError, InFlightOutcome>>()
        val entry = InFlightEntry(readGeneration = readGeneration, deferred = pending)
        if (inFlight.putIfAbsent(logicalKey, entry) != null) return

        val job =
            try {
                scope.launch {
                    try {
                        lead(
                            logicalKey = logicalKey,
                            readGeneration = readGeneration,
                            nowMs = triggerNowMs,
                            entry = entry,
                            compute = compute,
                            recordMiss = false,
                            allowStaleStore = true,
                            encodeAndStore = true,
                        )
                    } catch (ce: CancellationException) {
                        throw ce
                    } catch (
                        t: Throwable,
                    ) {
                        statsCacheLogger.warn(
                            "Background SWR refresh failed for endpoint '{}': {}",
                            logicalKey.endpoint.label,
                            t.message,
                        )
                    }
                }
            } catch (t: Throwable) {
                inFlight.remove(logicalKey, entry)
                pending.completeExceptionally(t)
                throw t
            }
        activeRefreshJobs.add(job)
        job.invokeOnCompletion { cause ->
            activeRefreshJobs.remove(job)
            inFlight.remove(logicalKey, entry)
            if (!pending.isCompleted) {
                when (cause) {
                    is CancellationException -> pending.cancel(cause)
                    null -> pending.cancel(CancellationException("Background stats refresh completed without result"))
                    else -> pending.completeExceptionally(cause)
                }
            }
        }
        if (closed.get()) {
            job.cancel()
        }
    }

    private fun applyScopedInvalidation(
        scope: InvalidationScope,
        hard: Boolean,
        nowMs: Long,
    ) {
        val seq =
            synchronized(lock) {
                val nextSeq = generation.incrementAndGet()
                scopedInvalidations.addLast(ScopedInvalidation(seq = nextSeq, scope = scope, hard = hard, atMs = nowMs))
                while (scopedInvalidations.size > MAX_SCOPED_INVALIDATION_LOG) {
                    val dropped = scopedInvalidations.removeFirst()
                    if (dropped.seq > minRetainedSeq) {
                        minRetainedSeq = dropped.seq
                    }
                }
                val iterator = entries.entries.iterator()
                while (iterator.hasNext()) {
                    val (entryKey, entry) = iterator.next()
                    if (!scope.matches(entryKey)) continue
                    val allowSoft = !hard && staleWhileRevalidateMs > 0L && entryKey.isStaleWhileRevalidateEligible()
                    if (allowSoft) {
                        val softDeadline = minOf(entry.expiresAtMs + staleWhileRevalidateMs, nowMs + staleWhileRevalidateMs)
                        val existingDeadline = entry.mutatedStaleUntilMs
                        entry.mutatedStaleUntilMs =
                            if (existingDeadline != null) minOf(existingDeadline, softDeadline) else softDeadline
                        val hardExpiry = entry.hardExpiryMs(swrEligible = true, swrGraceMs = staleWhileRevalidateMs)
                        if (nowMs >= hardExpiry) {
                            iterator.remove()
                            currentBytes -= entry.weight
                        } else if (hardExpiry < minHardExpiryMs) {
                            minHardExpiryMs = hardExpiry
                        }
                    } else {
                        iterator.remove()
                        currentBytes -= entry.weight
                    }
                }
                if (entries.isEmpty()) {
                    minHardExpiryMs = Long.MAX_VALUE
                }
                nextSeq
            }
        evictStaleInFlight(scope = scope, invalidatedAtSeq = seq)
    }

    private fun evictStaleInFlight(
        scope: InvalidationScope?,
        invalidatedAtSeq: Long,
    ) {
        inFlight.entries.removeIf { (entryKey, entry) ->
            entry.readGeneration < invalidatedAtSeq && (scope == null || scope.matches(entryKey))
        }
    }

    private fun isFlightStaleFor(
        logicalKey: StatsCacheKey<*>,
        flightReadGeneration: Long,
        callerReadGeneration: Long,
    ): Boolean {
        if (flightReadGeneration >= callerReadGeneration) return false
        return synchronized(lock) {
            if (flightReadGeneration < globalHardGeneration || flightReadGeneration < minRetainedSeq) {
                return@synchronized true
            }
            for (i in scopedInvalidations.lastIndex downTo 0) {
                val event = scopedInvalidations[i]
                if (event.seq <= flightReadGeneration) break
                if (event.scope.matches(logicalKey)) return@synchronized true
            }
            false
        }
    }

    private suspend fun <T : Any> runGuarded(
        operation: String,
        compute: suspend () -> Either<MiruError, T>,
    ): Either<MiruError, T> = readBulkhead?.withPermit(operation, compute) ?: compute()

    private fun currentTimeMs(): Long = clock?.invoke() ?: System.currentTimeMillis()

    private fun lookup(
        logicalKey: StatsCacheKey<*>,
        nowMs: Long,
    ): LookupResult {
        var expiredEvicted = false
        val result =
            synchronized(lock) {
                val entry = entries[logicalKey] ?: return LookupResult.Miss
                val swrEligible = staleWhileRevalidateMs > 0L && logicalKey.isStaleWhileRevalidateEligible()
                if (nowMs >= entry.hardExpiryMs(swrEligible, staleWhileRevalidateMs)) {
                    entries.remove(logicalKey)
                    currentBytes -= entry.weight
                    if (entries.isEmpty()) minHardExpiryMs = Long.MAX_VALUE
                    expiredEvicted = true
                    LookupResult.Miss
                } else if (entry.mutatedStaleUntilMs == null && nowMs < entry.expiresAtMs) {
                    LookupResult.Fresh(entry.payload)
                } else {
                    LookupResult.Stale(entry.payload)
                }
            }
        if (expiredEvicted) {
            listener?.onEviction(StatsCacheEvictionReason.EXPIRED)
        }
        return result
    }

    internal fun store(
        logicalKey: StatsCacheKey<*>,
        readGeneration: Long,
        payload: EncodedStatsPayload,
        weight: Long,
        nowMs: Long,
        allowStaleStore: Boolean,
    ) {
        if (!enabled) return
        if (weight > maxEntryBytes || weight > maxBytes) return
        var expiredEvictions = 0
        var capacityEvictions = 0
        synchronized(lock) {
            if (!enabled || readGeneration < globalHardGeneration || readGeneration < minRetainedSeq) return
            var concurrentSoftAtMs: Long? = null
            for (i in scopedInvalidations.lastIndex downTo 0) {
                val event = scopedInvalidations[i]
                if (event.seq <= readGeneration) break
                if (!event.scope.matches(logicalKey)) continue
                if (event.hard) return
                val existingAt = concurrentSoftAtMs
                concurrentSoftAtMs = if (existingAt == null) event.atMs else minOf(existingAt, event.atMs)
            }
            val swrEligible = staleWhileRevalidateMs > 0L && logicalKey.isStaleWhileRevalidateEligible()
            if (concurrentSoftAtMs != null && (!allowStaleStore || !swrEligible)) return

            val previous = entries.remove(logicalKey)
            if (previous != null) currentBytes -= previous.weight
            expiredEvictions = evictExpiredLocked(nowMs)
            val iterator = entries.values.iterator()
            while (iterator.hasNext() && (entries.size >= maxEntries || currentBytes + weight > maxBytes)) {
                val eldest = iterator.next()
                iterator.remove()
                currentBytes -= eldest.weight
                capacityEvictions++
            }
            val mutatedDeadline =
                concurrentSoftAtMs?.let { softAtMs ->
                    val softDeadline = minOf(nowMs + ttlMs + staleWhileRevalidateMs, softAtMs + staleWhileRevalidateMs)
                    val prevDeadline = previous?.mutatedStaleUntilMs
                    if (prevDeadline != null) minOf(prevDeadline, softDeadline) else softDeadline
                }
            val newEntry =
                Entry(
                    payload = payload,
                    weight = weight,
                    expiresAtMs = nowMs + ttlMs,
                    mutatedStaleUntilMs = mutatedDeadline,
                )
            entries[logicalKey] = newEntry
            currentBytes += weight
            val newHardExpiry = newEntry.hardExpiryMs(swrEligible, staleWhileRevalidateMs)
            if (newHardExpiry < minHardExpiryMs) {
                minHardExpiryMs = newHardExpiry
            }
        }
        repeat(expiredEvictions) { listener?.onEviction(StatsCacheEvictionReason.EXPIRED) }
        repeat(capacityEvictions) { listener?.onEviction(StatsCacheEvictionReason.CAPACITY) }
    }

    private fun evictExpiredLocked(nowMs: Long): Int {
        if (entries.isEmpty() || nowMs < minHardExpiryMs) return 0
        var removed = 0
        var nextMinHardExpiry = Long.MAX_VALUE
        val iterator = entries.entries.iterator()
        while (iterator.hasNext()) {
            val (key, entry) = iterator.next()
            val swrEligible = staleWhileRevalidateMs > 0L && key.isStaleWhileRevalidateEligible()
            val hardExpiry = entry.hardExpiryMs(swrEligible, staleWhileRevalidateMs)
            if (nowMs >= hardExpiry) {
                iterator.remove()
                currentBytes -= entry.weight
                removed++
            } else if (hardExpiry < nextMinHardExpiry) {
                nextMinHardExpiry = hardExpiry
            }
        }
        minHardExpiryMs = nextMinHardExpiry
        return removed
    }

    companion object {
        fun megabytes(value: Int): Long = value.toLong() * BYTES_PER_MEGABYTE
    }
}

/**
 * Canonicalizes [StatsCacheKey.timeZoneId] without collapsing DST/historical IANA region zones:
 * - `null` or blank -> `null`
 * - Fixed zero-offset aliases (`UTC`, `Etc/UTC`, `Etc/GMT`, `GMT`, `Z`, `+00:00`, ...) -> `"UTC"`
 * - Non-zero fixed-offset aliases (`Etc/GMT-5`, `UTC+05:00`, `+05:00`, ...) -> normalized offset ID (`"+05:00"`)
 * - DST/historical IANA region zones (`America/New_York`, `Europe/London`, ...) -> trimmed IANA ID unchanged
 */
internal fun canonicalizeTimeZoneId(raw: String?): String? {
    if (raw == null) return null
    if (raw == "UTC") return "UTC"
    val trimmed = raw.trim().takeIf { it.isNotEmpty() } ?: return null
    val zone = Either.catch { ZoneId.of(trimmed) }.getOrNull() ?: return trimmed
    val normalized = zone.normalized()
    return if (normalized == ZoneOffset.UTC) "UTC" else normalized.id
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
