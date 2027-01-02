package app.hononeko.miru.auth.service

import app.hononeko.miru.auth.BoundedRateLimitWindowStore
import app.hononeko.miru.auth.normalizeRateLimitIpKey
import app.hononeko.miru.auth.stripRateLimitIpBracketsAndPort
import app.hononeko.miru.config.AuthRateLimitConfig
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Bounded-memory fixed-window rate limiter protecting auth endpoints (local setup/login,
 * password change, and OIDC authorization/callback) from credential stuffing, state-store
 * flooding, and Argon2id / IdP amplification DoS.
 *
 * Each endpoint category uses its own isolated access-ordered LRU store so flooding one
 * dimension (for example bogus usernames) cannot evict active lockouts in another category
 * or evict active locked buckets ahead of unlocked entries.
 */
class AuthRateLimiter(
    private val config: AuthRateLimitConfig = AuthRateLimitConfig(),
    private val clock: () -> Long = System::currentTimeMillis,
    private val maxTrackedKeys: Int = DEFAULT_MAX_TRACKED_KEYS,
) {
    init {
        require(maxTrackedKeys >= 1) { "maxTrackedKeys must be >= 1" }
    }

    private val mutex = Mutex()
    private val windowMs: Long = config.windowSeconds.toLong() * MILLIS_PER_SECOND

    private fun newStore(): BoundedRateLimitWindowStore =
        BoundedRateLimitWindowStore(
            windowMs = windowMs,
            maxTrackedKeys = maxTrackedKeys,
            errorFactory = { retryAfterSec ->
                MiruError.TooManyRequests(
                    message = "Too many authentication attempts; retry in ${retryAfterSec}s",
                    retryAfterSeconds = retryAfterSec,
                )
            },
        )

    private val setupBuckets = newStore()
    private val loginIpBuckets = newStore()
    private val loginAccountBuckets = newStore()
    private val passwordChangeIpBuckets = newStore()
    private val passwordChangeAccountBuckets = newStore()
    private val oidcLoginIpBuckets = newStore()
    private val oidcCallbackIpBuckets = newStore()
    private val selfLinkStartIpBuckets = newSelfLinkStore()
    private val selfLinkStartAccountBuckets = newSelfLinkStore()

    private fun newSelfLinkStore(): BoundedRateLimitWindowStore =
        BoundedRateLimitWindowStore(
            windowMs = windowMs,
            maxTrackedKeys = maxTrackedKeys,
            errorFactory = { retryAfterSec ->
                MiruError.TooManyRequests(
                    message = "Too many account linking attempts; retry in ${retryAfterSec}s",
                    retryAfterSeconds = retryAfterSec,
                )
            },
        )

    suspend fun checkAndConsumeSetupAttempt(clientIp: String): Either<MiruError.TooManyRequests, Unit> =
        checkAndConsume(
            store = setupBuckets,
            key = normalizeRateLimitIpKey(clientIp),
            maxAttempts = config.setupMaxPerIp,
        )

    suspend fun checkAndConsumeLoginIpAttempt(clientIp: String): Either<MiruError.TooManyRequests, Unit> =
        checkAndConsume(
            store = loginIpBuckets,
            key = normalizeRateLimitIpKey(clientIp),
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
            key = normalizeRateLimitIpKey(clientIp),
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
            key = normalizeRateLimitIpKey(clientIp),
            maxAttempts = config.loginMaxPerIp,
        )

    suspend fun checkAndConsumeOidcCallbackAttempt(clientIp: String): Either<MiruError.TooManyRequests, Unit> =
        checkAndConsume(
            store = oidcCallbackIpBuckets,
            key = normalizeRateLimitIpKey(clientIp),
            maxAttempts = config.loginMaxPerIp,
        )

    suspend fun checkAndConsumeSelfLinkStartIpAttempt(clientIp: String): Either<MiruError.TooManyRequests, Unit> =
        checkAndConsume(
            store = selfLinkStartIpBuckets,
            key = normalizeRateLimitIpKey(clientIp),
            maxAttempts = config.loginMaxPerIp,
        )

    suspend fun checkAndConsumeSelfLinkStartAccountAttempt(accountId: String): Either<MiruError.TooManyRequests, Unit> {
        val normalizedKey = accountId.trim().lowercase()
        if (normalizedKey.isEmpty()) return Either.Right(Unit)
        return checkAndConsume(
            store = selfLinkStartAccountBuckets,
            key = normalizedKey,
            maxAttempts = config.loginMaxFailuresPerAccount,
        )
    }

    private suspend fun checkAndConsume(
        store: BoundedRateLimitWindowStore,
        key: String,
        maxAttempts: Int,
    ): Either<MiruError.TooManyRequests, Unit> {
        if (!config.enabled) return Either.Right(Unit)
        return mutex.withLock {
            store.checkAndConsume(key = key, maxAttempts = maxAttempts, nowMs = clock())
        }
    }

    private suspend fun checkAccountAllowed(
        store: BoundedRateLimitWindowStore,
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
        store: BoundedRateLimitWindowStore,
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
        store: BoundedRateLimitWindowStore,
        rawKey: String,
    ) {
        if (!config.enabled) return
        val key = rawKey.trim().lowercase()
        if (key.isEmpty()) return
        mutex.withLock {
            store.clear(key)
        }
    }

    internal fun stripIpBracketsAndPort(value: String): String = stripRateLimitIpBracketsAndPort(value)

    companion object {
        const val DEFAULT_MAX_TRACKED_KEYS = 10_000
        private const val MILLIS_PER_SECOND = 1_000L
    }
}
