package app.hononeko.miru.service

import app.hononeko.miru.auth.BoundedRateLimitWindowStore
import app.hononeko.miru.auth.normalizeRateLimitIpKey
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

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

    private val mutex = Mutex()
    private val windowMs: Long = windowSeconds.toLong() * MILLIS_PER_SECOND

    private fun newStore(): BoundedRateLimitWindowStore =
        BoundedRateLimitWindowStore(
            windowMs = windowMs,
            maxTrackedKeys = maxTrackedKeys,
            errorFactory = { retryAfterSec ->
                MiruError.TooManyRequests(
                    message = "Too many inbound webhook requests; retry in ${retryAfterSec}s",
                    retryAfterSeconds = retryAfterSec,
                )
            },
        )

    private val preAuthIpRequests = newStore()
    private val preAuthIpFailures = newStore()
    private val postAuthEndpointRequests = newStore()

    /** Checks failed-auth lockout and overall pre-auth request cap for [clientIp] before reading body bytes. */
    suspend fun checkPreAuthIp(clientIp: String): Either<MiruError.TooManyRequests, Unit> {
        val key = normalizeRateLimitIpKey(clientIp)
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
        val key = normalizeRateLimitIpKey(clientIp)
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

    companion object {
        const val DEFAULT_WINDOW_SECONDS: Int = 60
        const val DEFAULT_PRE_AUTH_MAX_REQUESTS_PER_IP: Int = 600
        const val DEFAULT_PRE_AUTH_MAX_FAILURES_PER_IP: Int = 30
        const val DEFAULT_POST_AUTH_MAX_REQUESTS_PER_ENDPOINT: Int = 120
        const val DEFAULT_MAX_TRACKED_KEYS: Int = 10_000
        private const val MILLIS_PER_SECOND: Long = 1_000L
    }
}
