package app.hononeko.miru.service

import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual
import io.kotest.matchers.shouldBe
import java.util.concurrent.atomic.AtomicLong

class InboundWebhookRateLimiterTest :
    FunSpec({
        test("validates constructor bounds") {
            shouldThrow<IllegalArgumentException> { InboundWebhookRateLimiter(windowSeconds = 0) }
            shouldThrow<IllegalArgumentException> { InboundWebhookRateLimiter(preAuthMaxRequestsPerIp = 0) }
            shouldThrow<IllegalArgumentException> { InboundWebhookRateLimiter(preAuthMaxFailuresPerIp = 0) }
            shouldThrow<IllegalArgumentException> { InboundWebhookRateLimiter(postAuthMaxRequestsPerEndpoint = 0) }
            shouldThrow<IllegalArgumentException> { InboundWebhookRateLimiter(maxTrackedKeys = 0) }
        }

        test("separates pre-auth IP failure lockout from post-auth endpoint quota and normalizes IP formats") {
            val nowMs = AtomicLong(10_000L)
            val limiter =
                InboundWebhookRateLimiter(
                    windowSeconds = 60,
                    preAuthMaxRequestsPerIp = 10,
                    preAuthMaxFailuresPerIp = 2,
                    postAuthMaxRequestsPerEndpoint = 2,
                    maxTrackedKeys = 2,
                    clock = { nowMs.get() },
                )

            // Pre-auth IP normalization treats IPv4:port and bracketed IPv6:port canonically
            limiter.checkPreAuthIp("192.0.2.10:54321").shouldBeRight()
            limiter.recordPreAuthFailure("192.0.2.10")
            limiter.recordPreAuthFailure("192.0.2.10:9999")
            val lockedErr = limiter.checkPreAuthIp("192.0.2.10").shouldBeLeft()
            lockedErr.retryAfterSeconds shouldBeGreaterThanOrEqual 1L

            // Attacker IP locked out does NOT touch legitimate endpoint quota or other IPs
            limiter.checkPreAuthIp("[2001:db8::1]:443").shouldBeRight()
            limiter.checkPostAuthEndpoint("ep-1").shouldBeRight()
            limiter.checkPostAuthEndpoint("ep-1").shouldBeRight()
            limiter.checkPostAuthEndpoint("ep-1").shouldBeLeft().retryAfterSeconds shouldBe 60L
            // Sibling endpoint retains its full quota
            limiter.checkPostAuthEndpoint("ep-2").shouldBeRight()

            // LRU eviction under key pressure preserves locked-out IP ahead of unlocked entries
            limiter.checkPreAuthIp("198.51.100.1").shouldBeRight()
            limiter.checkPreAuthIp("198.51.100.2").shouldBeRight()
            limiter.checkPreAuthIp("192.0.2.10").shouldBeLeft()

            // Advance past window -> all buckets expire cleanly
            nowMs.addAndGet(60_000L)
            limiter.checkPreAuthIp("192.0.2.10").shouldBeRight()
            limiter.checkPostAuthEndpoint("ep-1").shouldBeRight()
        }

        test("enforces pre-auth total per-IP request cap even without auth failures") {
            val nowMs = AtomicLong(1_000L)
            val limiter =
                InboundWebhookRateLimiter(
                    windowSeconds = 60,
                    preAuthMaxRequestsPerIp = 2,
                    preAuthMaxFailuresPerIp = 10,
                    postAuthMaxRequestsPerEndpoint = 10,
                    clock = { nowMs.get() },
                )

            limiter.checkPreAuthIp("203.0.113.5").shouldBeRight()
            limiter.checkPreAuthIp("203.0.113.5").shouldBeRight()
            limiter.checkPreAuthIp("203.0.113.5").shouldBeLeft()

            nowMs.addAndGet(60_000L)
            limiter.checkPreAuthIp("203.0.113.5").shouldBeRight()
        }
    })
