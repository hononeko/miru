package app.hononeko.miru.auth

import app.hononeko.miru.config.AuthRateLimitConfig
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import io.ktor.http.HttpHeaders
import io.ktor.server.application.ApplicationCall
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.net.InetAddress

/**
 * Bounded-memory fixed-window rate limiter protecting auth endpoints (local setup/login,
 * password change, and OIDC authorization/callback) from credential stuffing, state-store
 * flooding, and Argon2id / IdP amplification DoS.
 *
 * Each endpoint category uses its own isolated access-ordered LRU store so flooding one
 * dimension (for example bogus usernames) cannot evict active lockouts in another category
 * or evict active locked buckets ahead of unlocked entries.
 *
 * When deployed behind a single trusted reverse proxy that sets proxy forwarding headers, set
 * `MIRU_TRUST_PROXY_HEADERS=true`; [resolveClientIp] reads all `X-Forwarded-For` header values
 * and takes the rightmost non-empty entry added by that trusted proxy so clients cannot spoof
 * earlier entries or split headers.
 */
class AuthRateLimiter(
    private val config: AuthRateLimitConfig = AuthRateLimitConfig(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxTrackedKeys: Int = DEFAULT_MAX_TRACKED_KEYS,
) {
    init {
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

        fun clear(key: String) {
            buckets.remove(key)
        }

        private fun ensureCapacity(
            incomingKey: String,
            nowMs: Long,
            lockThreshold: Int,
        ) {
            if (incomingKey in buckets || buckets.size < maxTrackedKeys) return

            // Single-pass LRU scan: evict expired or unlocked entries first so active lockouts
            // are preserved against low-count key-flooding attacks while keeping eviction O(1)
            // in normal and flood traffic.
            val iterator = buckets.entries.iterator()
            while (iterator.hasNext() && buckets.size >= maxTrackedKeys) {
                val bucket = iterator.next().value
                val expired = nowMs - bucket.windowStartMs >= windowMs
                if (expired || bucket.count < lockThreshold) {
                    iterator.remove()
                }
            }

            if (buckets.size >= maxTrackedKeys) {
                val fallback = buckets.entries.iterator()
                if (fallback.hasNext()) {
                    fallback.next()
                    fallback.remove()
                }
            }
        }
    }

    private val mutex = Mutex()
    private val windowMs: Long = config.windowSeconds.toLong() * MILLIS_PER_SECOND

    private val setupBuckets = BoundedWindowStore()
    private val loginIpBuckets = BoundedWindowStore()
    private val loginAccountBuckets = BoundedWindowStore()
    private val passwordChangeIpBuckets = BoundedWindowStore()
    private val passwordChangeAccountBuckets = BoundedWindowStore()
    private val oidcLoginIpBuckets = BoundedWindowStore()
    private val oidcCallbackIpBuckets = BoundedWindowStore()

    suspend fun checkAndConsumeSetupAttempt(clientIp: String): Either<MiruError.TooManyRequests, Unit> =
        checkAndConsume(
            store = setupBuckets,
            key = normalizeIpKey(clientIp),
            maxAttempts = config.setupMaxPerIp,
        )

    suspend fun checkAndConsumeLoginIpAttempt(clientIp: String): Either<MiruError.TooManyRequests, Unit> =
        checkAndConsume(
            store = loginIpBuckets,
            key = normalizeIpKey(clientIp),
            maxAttempts = config.loginMaxPerIp,
        )

    suspend fun checkLoginAccountAllowed(normalizedUsername: String): Either<MiruError.TooManyRequests, Unit> =
        checkAccountAllowed(
            store = loginAccountBuckets,
            rawKey = normalizedUsername,
            maxFailures = config.loginMaxFailuresPerAccount,
        )

    suspend fun recordLoginFailure(normalizedUsername: String) {
        recordAccountFailure(
            store = loginAccountBuckets,
            rawKey = normalizedUsername,
            maxFailures = config.loginMaxFailuresPerAccount,
        )
    }

    suspend fun recordLoginSuccess(normalizedUsername: String) {
        clearAccountFailures(store = loginAccountBuckets, rawKey = normalizedUsername)
    }

    suspend fun checkAndConsumePasswordChangeIpAttempt(clientIp: String): Either<MiruError.TooManyRequests, Unit> =
        checkAndConsume(
            store = passwordChangeIpBuckets,
            key = normalizeIpKey(clientIp),
            maxAttempts = config.loginMaxPerIp,
        )

    suspend fun checkPasswordChangeAccountAllowed(accountId: String): Either<MiruError.TooManyRequests, Unit> =
        checkAccountAllowed(
            store = passwordChangeAccountBuckets,
            rawKey = accountId,
            maxFailures = config.loginMaxFailuresPerAccount,
        )

    suspend fun recordPasswordChangeFailure(accountId: String) {
        recordAccountFailure(
            store = passwordChangeAccountBuckets,
            rawKey = accountId,
            maxFailures = config.loginMaxFailuresPerAccount,
        )
    }

    suspend fun recordPasswordChangeSuccess(accountId: String) {
        clearAccountFailures(store = passwordChangeAccountBuckets, rawKey = accountId)
    }

    suspend fun checkAndConsumeOidcLoginAttempt(clientIp: String): Either<MiruError.TooManyRequests, Unit> =
        checkAndConsume(
            store = oidcLoginIpBuckets,
            key = normalizeIpKey(clientIp),
            maxAttempts = config.loginMaxPerIp,
        )

    suspend fun checkAndConsumeOidcCallbackAttempt(clientIp: String): Either<MiruError.TooManyRequests, Unit> =
        checkAndConsume(
            store = oidcCallbackIpBuckets,
            key = normalizeIpKey(clientIp),
            maxAttempts = config.loginMaxPerIp,
        )

    private suspend fun checkAndConsume(
        store: BoundedWindowStore,
        key: String,
        maxAttempts: Int,
    ): Either<MiruError.TooManyRequests, Unit> {
        if (!config.enabled) return Either.Right(Unit)
        return mutex.withLock {
            store.checkAndConsume(key = key, maxAttempts = maxAttempts, nowMs = clock())
        }
    }

    private suspend fun checkAccountAllowed(
        store: BoundedWindowStore,
        rawKey: String,
        maxFailures: Int,
    ): Either<MiruError.TooManyRequests, Unit> {
        if (!config.enabled) return Either.Right(Unit)
        val key = rawKey.trim().lowercase()
        if (key.isEmpty()) return Either.Right(Unit)
        return mutex.withLock {
            store.checkAllowed(key = key, maxFailures = maxFailures, nowMs = clock())
        }
    }

    private suspend fun recordAccountFailure(
        store: BoundedWindowStore,
        rawKey: String,
        maxFailures: Int,
    ) {
        if (!config.enabled) return
        val key = rawKey.trim().lowercase()
        if (key.isEmpty()) return
        mutex.withLock {
            store.recordFailure(key = key, maxFailures = maxFailures, nowMs = clock())
        }
    }

    private suspend fun clearAccountFailures(
        store: BoundedWindowStore,
        rawKey: String,
    ) {
        if (!config.enabled) return
        val key = rawKey.trim().lowercase()
        if (key.isEmpty()) return
        mutex.withLock {
            store.clear(key)
        }
    }

    private fun rateLimitError(
        windowStartMs: Long,
        nowMs: Long,
    ): MiruError.TooManyRequests {
        val remainingMs = (windowStartMs + windowMs - nowMs).coerceAtLeast(1L)
        val retryAfterSec = ((remainingMs + MILLIS_PER_SECOND - 1L) / MILLIS_PER_SECOND).coerceAtLeast(1L)
        return MiruError.TooManyRequests(
            message = "Too many authentication attempts; retry in ${retryAfterSec}s",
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

    private fun stripIpBracketsAndPort(value: String): String =
        if (value.startsWith("[")) {
            val closing = value.indexOf(']')
            if (closing > 1) value.substring(1, closing) else value
        } else {
            value
        }

    companion object {
        const val DEFAULT_MAX_TRACKED_KEYS = 10_000
        private const val INITIAL_CAPACITY = 16
        private const val LOAD_FACTOR = 0.75f
        private const val MILLIS_PER_SECOND = 1_000L
        private const val UNKNOWN_CLIENT_IP = "unknown"

        fun resolveClientIp(
            call: ApplicationCall,
            trustProxyHeaders: Boolean,
        ): String {
            if (trustProxyHeaders) {
                val rightmostForwarded =
                    call.request.headers
                        .getAll(HttpHeaders.XForwardedFor)
                        .orEmpty()
                        .asSequence()
                        .flatMap { it.split(',').asSequence() }
                        .map { it.trim() }
                        .lastOrNull { it.isNotEmpty() }
                if (!rightmostForwarded.isNullOrEmpty()) {
                    return rightmostForwarded
                }

                val xRealIp =
                    call.request.headers
                        .getAll("X-Real-IP")
                        .orEmpty()
                        .asSequence()
                        .flatMap { it.split(',').asSequence() }
                        .map { it.trim() }
                        .lastOrNull { it.isNotEmpty() }
                if (xRealIp != null) {
                    return xRealIp
                }
            }
            return call.request.local.remoteAddress.trim().ifEmpty { UNKNOWN_CLIENT_IP }
        }
    }
}
