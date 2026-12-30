package app.hononeko.miru.auth

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import java.net.InetAddress

private const val INITIAL_BUCKET_CAPACITY = 16
private const val BUCKET_LOAD_FACTOR = 0.75f
private const val MILLIS_PER_SECOND = 1_000L
private const val UNKNOWN_CLIENT_IP = "unknown"
private const val MIN_PORT = 1
private const val MAX_PORT = 65_535
private const val MAX_PORT_DIGITS = 5

/**
 * Access-ordered bounded LRU fixed-window rate-limit store shared by isolated rate limiters
 * (`AuthRateLimiter`, `InboundWebhookRateLimiter`). Callers own synchronization (e.g. a `Mutex`).
 *
 * Evicts expired or below-threshold buckets before actively locked-out entries so key-flooding
 * attacks cannot easily evict active lockouts while keeping memory strictly bounded.
 */
class BoundedRateLimitWindowStore(
    private val windowMs: Long,
    private val maxTrackedKeys: Int,
    private val errorFactory: (retryAfterSeconds: Long) -> MiruError.TooManyRequests,
) {
    init {
        require(windowMs >= 1L) { "windowMs must be >= 1" }
        require(maxTrackedKeys >= 1) { "maxTrackedKeys must be >= 1" }
    }

    private data class WindowBucket(
        var windowStartMs: Long,
        var count: Int,
    )

    private val buckets = LinkedHashMap<String, WindowBucket>(INITIAL_BUCKET_CAPACITY, BUCKET_LOAD_FACTOR, true)

    fun checkAndConsume(
        key: String,
        maxAttempts: Int,
        nowMs: Long,
    ): Either<MiruError.TooManyRequests, Unit> {
        val existing = buckets[key]
        return if (existing == null || nowMs - existing.windowStartMs >= windowMs) {
            ensureCapacity(key, nowMs, lockThreshold = maxAttempts)
            buckets[key] = WindowBucket(windowStartMs = nowMs, count = 1)
            Either.Right(Unit)
        } else if (existing.count >= maxAttempts) {
            Either.Left(rateLimitError(existing.windowStartMs, nowMs))
        } else {
            existing.count += 1
            Either.Right(Unit)
        }
    }

    fun checkAllowed(
        key: String,
        maxFailures: Int,
        nowMs: Long,
    ): Either<MiruError.TooManyRequests, Unit> {
        val existing = buckets[key] ?: return Either.Right(Unit)
        if (nowMs - existing.windowStartMs >= windowMs) {
            buckets.remove(key)
            return Either.Right(Unit)
        }
        return if (existing.count >= maxFailures) {
            Either.Left(rateLimitError(existing.windowStartMs, nowMs))
        } else {
            Either.Right(Unit)
        }
    }

    fun recordFailure(
        key: String,
        maxFailures: Int,
        nowMs: Long,
    ) {
        val existing = buckets[key]
        if (existing == null || nowMs - existing.windowStartMs >= windowMs) {
            ensureCapacity(key, nowMs, lockThreshold = maxFailures)
            buckets[key] = WindowBucket(windowStartMs = nowMs, count = 1)
        } else {
            existing.count += 1
        }
    }

    fun clear(key: String) {
        buckets.remove(key)
    }

    private fun ensureCapacity(
        incomingKey: String,
        nowMs: Long,
        lockThreshold: Int,
    ) {
        if (incomingKey in buckets || buckets.size < maxTrackedKeys) return
        val iterator = buckets.entries.iterator()
        while (iterator.hasNext() && buckets.size >= maxTrackedKeys) {
            val bucket = iterator.next().value
            val expired = nowMs - bucket.windowStartMs >= windowMs
            if (expired || bucket.count < lockThreshold) {
                iterator.remove()
            }
        }
        if (buckets.size >= maxTrackedKeys) {
            buckets.keys.firstOrNull()?.let(buckets::remove)
        }
    }

    private fun rateLimitError(
        windowStartMs: Long,
        nowMs: Long,
    ): MiruError.TooManyRequests {
        val remainingMs = (windowStartMs + windowMs - nowMs).coerceAtLeast(1L)
        val retryAfterSec = ((remainingMs + MILLIS_PER_SECOND - 1L) / MILLIS_PER_SECOND).coerceAtLeast(1L)
        return errorFactory(retryAfterSec)
    }
}

/** Canonicalizes a client IP string (stripping IPv4 `:port` and bracketed `[IPv6]:port`) for rate-limit keys. */
fun normalizeRateLimitIpKey(raw: String): String {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return UNKNOWN_CLIENT_IP
    val candidate = stripRateLimitIpBracketsAndPort(trimmed)
    val canonical = Either.catch { InetAddress.ofLiteral(candidate).hostAddress }.getOrNull()
    return (canonical ?: trimmed).lowercase()
}

/** Strips an optional valid port suffix from IPv4 `host:port` or brackets/port from `[IPv6]:port`. */
fun stripRateLimitIpBracketsAndPort(value: String): String {
    if (value.startsWith("[")) {
        val closing = value.indexOf(']')
        if (closing <= 1) return value
        val remainder = value.substring(closing + 1)
        val validSuffix =
            remainder.isEmpty() ||
                (remainder.startsWith(':') && isValidRateLimitPort(remainder.substring(1)))
        return if (validSuffix) value.substring(1, closing) else value
    }
    val firstColon = value.indexOf(':')
    if (firstColon > 0 && firstColon == value.lastIndexOf(':')) {
        val portPart = value.substring(firstColon + 1)
        if (isValidRateLimitPort(portPart)) {
            return value.substring(0, firstColon)
        }
    }
    return value
}

private fun isValidRateLimitPort(raw: String): Boolean {
    if (raw.isEmpty() || raw.length > MAX_PORT_DIGITS || !raw.all(Char::isDigit)) return false
    val port = raw.toIntOrNull() ?: return false
    return port in MIN_PORT..MAX_PORT
}
