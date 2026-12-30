package app.hononeko.miru.auth

import app.hononeko.miru.domain.error.MiruError
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe

class RateLimitWindowStoreTest :
    FunSpec({
        test("validates constructor bounds and enforces window limits, failures, clear, and locked-out preservation") {
            shouldThrow<IllegalArgumentException> {
                BoundedRateLimitWindowStore(0L, 10) { MiruError.TooManyRequests("slow", it) }
            }
            shouldThrow<IllegalArgumentException> {
                BoundedRateLimitWindowStore(1_000L, 0) { MiruError.TooManyRequests("slow", it) }
            }

            val store =
                BoundedRateLimitWindowStore(windowMs = 60_000L, maxTrackedKeys = 2) { retry ->
                    MiruError.TooManyRequests("retry in ${retry}s", retry)
                }

            // Lock out k1 (2/2), record 1/2 on k2, then insert k3 -> k2 evicted while locked k1 stays preserved
            store.checkAndConsume("k1", maxAttempts = 2, nowMs = 1_000L).shouldBeRight()
            store.checkAndConsume("k1", maxAttempts = 2, nowMs = 1_000L).shouldBeRight()
            store.checkAndConsume("k1", maxAttempts = 2, nowMs = 1_000L).shouldBeLeft().retryAfterSeconds shouldBe 60L

            store.checkAndConsume("k2", maxAttempts = 2, nowMs = 1_000L).shouldBeRight()
            store.checkAndConsume("k3", maxAttempts = 2, nowMs = 1_000L).shouldBeRight()

            store.checkAndConsume("k1", maxAttempts = 2, nowMs = 2_000L).shouldBeLeft().retryAfterSeconds shouldBe 59L

            // Clearing a key resets its bucket immediately
            store.clear("k1")
            store.checkAndConsume("k1", maxAttempts = 2, nowMs = 2_000L).shouldBeRight()

            // Failure tracking respects window expiration
            val failureStore =
                BoundedRateLimitWindowStore(windowMs = 10_000L, maxTrackedKeys = 2) { retry ->
                    MiruError.TooManyRequests("locked", retry)
                }
            failureStore.recordFailure("ip1", maxFailures = 1, nowMs = 100L)
            failureStore.checkAllowed("ip1", maxFailures = 1, nowMs = 5_000L).shouldBeLeft()
            failureStore.checkAllowed("ip1", maxFailures = 1, nowMs = 10_100L).shouldBeRight()
        }

        test("normalizes IPv4, IPv4:port, IPv6, bracketed IPv6:port, and blank inputs") {
            normalizeRateLimitIpKey("   ") shouldBe "unknown"
            normalizeRateLimitIpKey("192.0.2.1:54321") shouldBe "192.0.2.1"
            normalizeRateLimitIpKey("[2001:db8::1]:443") shouldBe "2001:db8:0:0:0:0:0:1"
            normalizeRateLimitIpKey("2001:DB8::1") shouldBe "2001:db8:0:0:0:0:0:1"
            stripRateLimitIpBracketsAndPort("192.0.2.1:65536") shouldBe "192.0.2.1:65536"
            stripRateLimitIpBracketsAndPort("192.0.2.1:abc") shouldBe "192.0.2.1:abc"
        }
    })
