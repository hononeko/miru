package app.hononeko.miru.service

import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.InetAddress

/**
 * Two-tier bounded-memory LRU fixed-window rate limiter dedicated to inbound webhook ingress
 * (`POST /api/v1/webhooks/inbound/{endpointId}`), completely isolated from `AuthRateLimiter` and
 * `AdminProbeRateLimiter`.
 *
 * - **Pre-auth per-IP tier:** generous total cap ([preAuthMaxRequestsPerIp]) paired with a tight
 *   failed-auth cap ([preAuthMaxFailuresPerIp]) so shared NAT/reverse-proxy IPs never false-positive
 *   while brute-force scanners are throttled before hitting DB or valid endpoint quotas.
 * - **Post-auth per-endpoint tier:** runs strictly after constant-time credential verification
 *   succeeds ([postAuthMaxRequestsPerEndpoint]) so external attackers cannot exhaust a valid
 *   endpoint's quota using bogus secrets.
 */
@Suppress("LongParameterList")
class InboundWebhookRateLimiter(
    private val windowSeconds: Int = DEFAULT_WINDOW_SECONDS,
    private val preAuthMaxRequestsPerIp: Int = DEFAULT_PRE_AUTH_MAX_REQUESTS_PER_IP,
    private val preAuthMaxFailuresPerIp: Int = DEFAULT_PRE_AUTH_MAX_FAILURES_PER_IP,
    private val postAuthMaxRequestsPerEndpoint: Int = DEFAULT_POST_AUTH_MAX_REQUESTS_PER_ENDPOINT,
    private val maxTrackedKeys: Int = DEFAULT_MAX_TRACKED_KEYS,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    init {
        require(windowSeconds >= 1) { "windowSeconds must be >= 1" }
        require(preAuthMaxRequestsPerIp >= 1) { "preAuthMaxRequestsPerIp must be >= 1" }
        require(preAuthMaxFailuresPerIp >= 1) { "preAuthMaxFailuresPerIp must be >= 1" }
        require(postAuthMaxRequestsPerEndpoint >= 1) { "postAuthMaxRequestsPerEndpoint must be >= 1" }
        require(maxTrackedKeys >= 1) { "maxTrackedKeys must be >= 1" }
    }

    private data class WindowBucket(
        var windowStartMs: Long,
        var count: Int,
    )

    private inner class BoundedWindowStore {
        private val buckets = LinkedHashMap<String, WindowBucket>(INITIAL_CAPACITY, LOAD_FACTOR, true)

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
    }

    private val mutex = Mutex()
    private val windowMs: Long = windowSeconds.toLong() * MILLIS_PER_SECOND

    private val preAuthIpRequests = BoundedWindowStore()
    private val preAuthIpFailures = BoundedWindowStore()
    private val postAuthEndpointRequests = BoundedWindowStore()

    /** Checks failed-auth lockout and overall pre-auth request cap for [clientIp] before reading body bytes. */
    suspend fun checkPreAuthIp(clientIp: String): Either<MiruError.TooManyRequests, Unit> {
        val key = normalizeIpKey(clientIp)
        return mutex.withLock {
            val nowMs = clock()
            val failureCheck = preAuthIpFailures.checkAllowed(key, preAuthMaxFailuresPerIp, nowMs)
            if (failureCheck.isLeft()) {
                failureCheck
            } else {
                preAuthIpRequests.checkAndConsume(key, preAuthMaxRequestsPerIp, nowMs)
            }
        }
    }

    /** Records an authentication failure for [clientIp] (drives the tighter failed-auth lockout bucket). */
    suspend fun recordPreAuthFailure(clientIp: String) {
        val key = normalizeIpKey(clientIp)
        mutex.withLock {
            preAuthIpFailures.recordFailure(key, preAuthMaxFailuresPerIp, clock())
        }
    }

    /** Consumes from the per-endpoint post-auth quota strictly after constant-time verification succeeds. */
    suspend fun checkPostAuthEndpoint(endpointId: String): Either<MiruError.TooManyRequests, Unit> {
        val key = endpointId.trim().lowercase()
        return mutex.withLock {
            postAuthEndpointRequests.checkAndConsume(key, postAuthMaxRequestsPerEndpoint, clock())
        }
    }

    private fun rateLimitError(
        windowStartMs: Long,
        nowMs: Long,
    ): MiruError.TooManyRequests {
        val remainingMs = (windowStartMs + windowMs - nowMs).coerceAtLeast(1L)
        val retryAfterSec = ((remainingMs + MILLIS_PER_SECOND - 1L) / MILLIS_PER_SECOND).coerceAtLeast(1L)
        return MiruError.TooManyRequests(
            message = "Too many inbound webhook requests; retry in ${retryAfterSec}s",
            retryAfterSeconds = retryAfterSec,
        )
    }

    private fun normalizeIpKey(raw: String): String {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return UNKNOWN_CLIENT_IP
        val candidate = stripIpBracketsAndPort(trimmed)
        val canonical = Either.catch { InetAddress.ofLiteral(candidate).hostAddress }.getOrNull()
        return (canonical ?: trimmed).lowercase()
    }

    private fun stripIpBracketsAndPort(value: String): String {
        if (value.startsWith("[")) {
            val closing = value.indexOf(']')
            if (closing <= 1) return value
            val remainder = value.substring(closing + 1)
            val validSuffix =
                remainder.isEmpty() ||
                    (remainder.startsWith(':') && isValidPort(remainder.substring(1)))
            return if (validSuffix) value.substring(1, closing) else value
        }
        val firstColon = value.indexOf(':')
        if (firstColon > 0 && firstColon == value.lastIndexOf(':')) {
            val portPart = value.substring(firstColon + 1)
            if (isValidPort(portPart)) {
                return value.substring(0, firstColon)
            }
        }
        return value
    }

    private fun isValidPort(raw: String): Boolean {
        if (raw.isEmpty() || raw.length > MAX_PORT_DIGITS || !raw.all(Char::isDigit)) return false
        val port = raw.toIntOrNull() ?: return false
        return port in MIN_PORT..MAX_PORT
    }

    companion object {
        const val DEFAULT_WINDOW_SECONDS: Int = 60
        const val DEFAULT_PRE_AUTH_MAX_REQUESTS_PER_IP: Int = 600
        const val DEFAULT_PRE_AUTH_MAX_FAILURES_PER_IP: Int = 30
        const val DEFAULT_POST_AUTH_MAX_REQUESTS_PER_ENDPOINT: Int = 120
        const val DEFAULT_MAX_TRACKED_KEYS: Int = 10_000
        private const val INITIAL_CAPACITY: Int = 16
        private const val LOAD_FACTOR: Float = 0.75f
        private const val MILLIS_PER_SECOND: Long = 1_000L
        private const val UNKNOWN_CLIENT_IP: String = "unknown"
        private const val MIN_PORT: Int = 1
        private const val MAX_PORT: Int = 65_535
        private const val MAX_PORT_DIGITS: Int = 5
    }
}
