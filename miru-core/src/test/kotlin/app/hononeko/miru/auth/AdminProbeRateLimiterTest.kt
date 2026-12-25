package app.hononeko.miru.auth

import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.longs.shouldBeGreaterThanOrEqual

class AdminProbeRateLimiterTest :
    FunSpec({
        test("enforces default limit, clamps tighter maxRequestsOverride, and isolates scopes and accounts") {
            var nowMs = 1_000_000L
            val limiter =
                AdminProbeRateLimiter(
                    maxRequestsPerWindow = 5,
                    windowMs = 60_000L,
                    maxBuckets = 16,
                    clock = { nowMs },
                )

            // Tighter override caps scope at 2 while leaving default cap intact for other scopes
            limiter.checkAndRecord("backup-s3-test", "admin-1", maxRequestsOverride = 2).shouldBeRight()
            limiter.checkAndRecord("backup-s3-test", "admin-1", maxRequestsOverride = 2).shouldBeRight()
            val limited = limiter.checkAndRecord("backup-s3-test", "admin-1", maxRequestsOverride = 2).shouldBeLeft()
            limited.retryAfterSeconds shouldBeGreaterThanOrEqual 1L

            // Different scope on same admin is independent; higher override cannot exceed limiter global cap (5)
            repeat(5) {
                limiter.checkAndRecord("seerr-test", "admin-1", maxRequestsOverride = 50).shouldBeRight()
            }
            limiter.checkAndRecord("seerr-test", "admin-1", maxRequestsOverride = 50).shouldBeLeft()

            // Different admin account has its own bucket
            limiter.checkAndRecord("backup-s3-test", "admin-2", maxRequestsOverride = 2).shouldBeRight()

            // Non-positive override fails fast
            shouldThrow<IllegalArgumentException> {
                limiter.checkAndRecord("backup-s3-test", "admin-1", maxRequestsOverride = 0)
            }

            // Advancing clock past window resets bucket
            nowMs += 60_000L
            limiter.checkAndRecord("backup-s3-test", "admin-1", maxRequestsOverride = 2).shouldBeRight()
        }
    })
