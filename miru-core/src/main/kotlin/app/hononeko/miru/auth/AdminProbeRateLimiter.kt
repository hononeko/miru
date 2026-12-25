package app.hononeko.miru.auth

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private const val DEFAULT_PROBE_WINDOW_MS = 60_000L
private const val DEFAULT_MAX_PROBES_PER_WINDOW = 30
private const val DEFAULT_MAX_BUCKETS = 1_024
private const val MILLIS_PER_SECOND = 1_000L

/**
 * Bounded per-admin fixed-window rate limiter for admin endpoints that initiate outbound network
 * probes (Plex OAuth start, Jellyfin Quick Connect start, and synchronous webhook test deliveries).
 */
class AdminProbeRateLimiter(
    private val maxRequestsPerWindow: Int = DEFAULT_MAX_PROBES_PER_WINDOW,
    private val windowMs: Long = DEFAULT_PROBE_WINDOW_MS,
    private val maxBuckets: Int = DEFAULT_MAX_BUCKETS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private data class Bucket(
        var windowStartMs: Long,
        var count: Int,
    )

    private val mutex = Mutex()
    private val buckets = LinkedHashMap<String, Bucket>(16, 0.75f, true)

    suspend fun checkAndRecord(
        scope: String,
        accountId: String,
        maxRequestsOverride: Int? = null,
    ): Either<MiruError.TooManyRequests, Unit> =
        mutex.withLock {
            val effectiveMax =
                if (maxRequestsOverride != null) {
                    require(maxRequestsOverride > 0) { "maxRequestsOverride must be > 0" }
                    minOf(maxRequestsPerWindow, maxRequestsOverride)
                } else {
                    maxRequestsPerWindow
                }
            val now = clock()
            val key = "$scope:$accountId"
            val existing = buckets[key]
            if (existing == null || now - existing.windowStartMs >= windowMs) {
                evictIfFullLocked(now)
                buckets[key] = Bucket(windowStartMs = now, count = 1)
                return@withLock Unit.right()
            }

            if (existing.count >= effectiveMax) {
                val remainingMs = (existing.windowStartMs + windowMs - now).coerceAtLeast(MILLIS_PER_SECOND)
                val retryAfterSeconds = ((remainingMs + MILLIS_PER_SECOND - 1L) / MILLIS_PER_SECOND).coerceAtLeast(1L)
                return@withLock MiruError
                    .TooManyRequests(
                        message = "Too many outbound probe requests; please retry shortly",
                        retryAfterSeconds = retryAfterSeconds,
                    ).left()
            }

            existing.count += 1
            Unit.right()
        }

    private fun evictIfFullLocked(now: Long) {
        if (buckets.size < maxBuckets) return
        val iterator = buckets.entries.iterator()
        while (iterator.hasNext()) {
            val entry = iterator.next()
            if (now - entry.value.windowStartMs >= windowMs) {
                iterator.remove()
            }
        }
        while (buckets.size >= maxBuckets) {
            val oldest = buckets.entries.iterator().next()
            buckets.remove(oldest.key)
        }
    }
}
