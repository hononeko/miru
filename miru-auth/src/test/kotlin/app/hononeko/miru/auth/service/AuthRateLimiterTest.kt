package app.hononeko.miru.auth.service

import app.hononeko.miru.config.AuthRateLimitConfig
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import java.util.concurrent.atomic.AtomicLong

class AuthRateLimiterTest :
    FunSpec({
        test("enforces setup and per-IP login windows, calculates Retry-After, and resets after window expires") {
            val nowMs = AtomicLong(10_000L)
            val limiter =
                AuthRateLimiter(
                    config =
                        AuthRateLimitConfig(
                            enabled = true,
                            windowSeconds = 30,
                            loginMaxPerIp = 2,
                            loginMaxFailuresPerAccount = 2,
                            setupMaxPerIp = 1,
                        ),
                    clock = { nowMs.get() },
                )

            // Setup limit
            limiter.checkAndConsumeSetupAttempt("203.0.113.10").shouldBeRight()
            val setupBlocked = limiter.checkAndConsumeSetupAttempt("203.0.113.10").shouldBeLeft()
            setupBlocked.retryAfterSeconds shouldBe 30L

            nowMs.set(25_200L)
            limiter.checkAndConsumeSetupAttempt("203.0.113.10").shouldBeLeft().retryAfterSeconds shouldBe 15L

            nowMs.set(40_000L)
            limiter.checkAndConsumeSetupAttempt("203.0.113.10").shouldBeRight()

            // Login IP limit is isolated from setup limit and across IPs
            limiter.checkAndConsumeLoginIpAttempt("198.51.100.5").shouldBeRight()
            limiter.checkAndConsumeLoginIpAttempt("198.51.100.5").shouldBeRight()
            limiter.checkAndConsumeLoginIpAttempt("198.51.100.5").shouldBeLeft().retryAfterSeconds shouldBe 30L
            limiter.checkAndConsumeLoginIpAttempt("198.51.100.6").shouldBeRight()
        }

        test("tracks failed login attempts per normalized account, clears on success, and bounds tracked keys") {
            val nowMs = AtomicLong(1_000L)
            val limiter =
                AuthRateLimiter(
                    config =
                        AuthRateLimitConfig(
                            enabled = true,
                            windowSeconds = 60,
                            loginMaxPerIp = 100,
                            loginMaxFailuresPerAccount = 2,
                            setupMaxPerIp = 10,
                        ),
                    clock = { nowMs.get() },
                    maxTrackedKeys = 3,
                )

            limiter.checkLoginAccountAllowed("Alice").shouldBeRight()
            limiter.recordLoginFailure(" Alice ")
            limiter.checkLoginAccountAllowed("alice").shouldBeRight()
            limiter.recordLoginFailure("ALICE")
            limiter.checkLoginAccountAllowed("alice").shouldBeLeft().retryAfterSeconds shouldBe 60L

            // Successful login clears account failure counter
            limiter.recordLoginSuccess("alice")
            limiter.checkLoginAccountAllowed("alice").shouldBeRight()

            // Bounded key eviction: inserting 4 distinct keys when maxTrackedKeys=3 evicts the oldest
            nowMs.set(2_000L)
            limiter.checkAndConsumeLoginIpAttempt("10.0.0.1").shouldBeRight()
            nowMs.set(3_000L)
            limiter.checkAndConsumeLoginIpAttempt("10.0.0.2").shouldBeRight()
            nowMs.set(4_000L)
            limiter.checkAndConsumeLoginIpAttempt("10.0.0.3").shouldBeRight()
            nowMs.set(5_000L)
            // Consuming 10.0.0.1 is now evicted by 10.0.0.4 below
            limiter.checkAndConsumeLoginIpAttempt("10.0.0.4").shouldBeRight()
            limiter.checkAndConsumeLoginIpAttempt("10.0.0.2").shouldBeRight()
        }

        test("isolates endpoint category buckets and preserves locked accounts under bogus-key flooding") {
            val nowMs = AtomicLong(10_000L)
            val limiter =
                AuthRateLimiter(
                    config =
                        AuthRateLimitConfig(
                            enabled = true,
                            windowSeconds = 60,
                            loginMaxPerIp = 2,
                            loginMaxFailuresPerAccount = 2,
                            setupMaxPerIp = 1,
                        ),
                    clock = { nowMs.get() },
                    maxTrackedKeys = 4,
                )

            // Lock setup IP, login IP, and admin login account
            limiter.checkAndConsumeSetupAttempt("198.51.100.1").shouldBeRight()
            limiter.checkAndConsumeSetupAttempt("198.51.100.1").shouldBeLeft()

            limiter.checkAndConsumeLoginIpAttempt("198.51.100.2").shouldBeRight()
            limiter.checkAndConsumeLoginIpAttempt("198.51.100.2").shouldBeRight()
            limiter.checkAndConsumeLoginIpAttempt("198.51.100.2").shouldBeLeft()

            limiter.recordLoginFailure("admin")
            limiter.recordLoginFailure("admin")
            limiter.checkLoginAccountAllowed("admin").shouldBeLeft()

            // Flood 20 distinct bogus usernames (5x maxTrackedKeys) with 1 failure each
            for (i in 1..20) {
                nowMs.addAndGet(10L)
                limiter.recordLoginFailure("bogus-user-$i")
            }

            // Active admin lockout AND isolated IP/setup lockouts survive the username flood
            limiter.checkLoginAccountAllowed("admin").shouldBeLeft()
            limiter.checkAndConsumeLoginIpAttempt("198.51.100.2").shouldBeLeft()
            limiter.checkAndConsumeSetupAttempt("198.51.100.1").shouldBeLeft()

            // When all entries in a bucket are actively locked, fallback LRU eviction still bounds capacity
            for (i in 1..6) {
                nowMs.addAndGet(10L)
                limiter.recordLoginFailure("locked-$i")
                limiter.recordLoginFailure("locked-$i")
            }
            // Most recently locked entries stay locked
            limiter.checkLoginAccountAllowed("locked-6").shouldBeLeft()
            limiter.checkLoginAccountAllowed("locked-5").shouldBeLeft()
        }

        test("enforces isolated IP and account limits for password change and OIDC login/callback") {
            val nowMs = AtomicLong(50_000L)
            val limiter =
                AuthRateLimiter(
                    config =
                        AuthRateLimitConfig(
                            enabled = true,
                            windowSeconds = 60,
                            loginMaxPerIp = 2,
                            loginMaxFailuresPerAccount = 2,
                            setupMaxPerIp = 1,
                        ),
                    clock = { nowMs.get() },
                )

            // Password change IP limit is independent from login IP limit
            limiter.checkAndConsumePasswordChangeIpAttempt("203.0.113.5").shouldBeRight()
            limiter.checkAndConsumePasswordChangeIpAttempt("203.0.113.5").shouldBeRight()
            limiter.checkAndConsumePasswordChangeIpAttempt("203.0.113.5").shouldBeLeft().retryAfterSeconds shouldBe 60L
            limiter.checkAndConsumeLoginIpAttempt("203.0.113.5").shouldBeRight()

            // Password change per-account failure lockout resets on success
            limiter.checkPasswordChangeAccountAllowed("acc-1").shouldBeRight()
            limiter.recordPasswordChangeFailure("acc-1")
            limiter.checkPasswordChangeAccountAllowed("acc-1").shouldBeRight()
            limiter.recordPasswordChangeFailure("acc-1")
            limiter.checkPasswordChangeAccountAllowed("acc-1").shouldBeLeft().retryAfterSeconds shouldBe 60L

            // Self-link start IP and account buckets are isolated from login/passwordChange/OIDC
            limiter.checkAndConsumeSelfLinkStartIpAttempt("203.0.113.5").shouldBeRight()
            limiter.checkAndConsumeSelfLinkStartIpAttempt("203.0.113.5").shouldBeRight()
            limiter.checkAndConsumeSelfLinkStartIpAttempt("203.0.113.5").shouldBeLeft().retryAfterSeconds shouldBe 60L

            limiter.checkAndConsumeSelfLinkStartAccountAttempt("acc-1").shouldBeRight()
            limiter.checkAndConsumeSelfLinkStartAccountAttempt("ACC-1").shouldBeRight()
            limiter.checkAndConsumeSelfLinkStartAccountAttempt("acc-1").shouldBeLeft().retryAfterSeconds shouldBe 60L
            limiter.checkAndConsumeSelfLinkStartAccountAttempt("   ").shouldBeRight()
            limiter.recordPasswordChangeSuccess("acc-1")
            limiter.checkPasswordChangeAccountAllowed("acc-1").shouldBeRight()

            // OIDC login and callback have isolated per-IP limits
            limiter.checkAndConsumeOidcLoginAttempt("203.0.113.5").shouldBeRight()
            limiter.checkAndConsumeOidcLoginAttempt("203.0.113.5").shouldBeRight()
            limiter.checkAndConsumeOidcLoginAttempt("203.0.113.5").shouldBeLeft().retryAfterSeconds shouldBe 60L

            limiter.checkAndConsumeOidcCallbackAttempt("203.0.113.5").shouldBeRight()
            limiter.checkAndConsumeOidcCallbackAttempt("203.0.113.5").shouldBeRight()
            limiter.checkAndConsumeOidcCallbackAttempt("203.0.113.5").shouldBeLeft().retryAfterSeconds shouldBe 60L
        }

        test("canonicalizes equivalent IPv6 representations into the same bucket") {
            val nowMs = AtomicLong(100_000L)
            val limiter =
                AuthRateLimiter(
                    config =
                        AuthRateLimitConfig(
                            enabled = true,
                            windowSeconds = 60,
                            loginMaxPerIp = 2,
                            loginMaxFailuresPerAccount = 2,
                            setupMaxPerIp = 1,
                        ),
                    clock = { nowMs.get() },
                )

            // Equivalent compressed, expanded, uppercase, and bracketed IPv6 literals share one bucket
            limiter.checkAndConsumeLoginIpAttempt("2001:DB8::1").shouldBeRight()
            limiter.checkAndConsumeLoginIpAttempt("2001:0db8:0000:0000:0000:0000:0000:0001").shouldBeRight()
            limiter.checkAndConsumeLoginIpAttempt("[2001:db8::1]").shouldBeLeft().retryAfterSeconds shouldBe 60L
            limiter.checkAndConsumeLoginIpAttempt("[2001:DB8::1]:54321").shouldBeLeft().retryAfterSeconds shouldBe 60L

            // Distinct IPv6 address stays isolated
            limiter.checkAndConsumeLoginIpAttempt("2001:db8::2").shouldBeRight()

            // IPv4-mapped IPv6 shares bucket with the equivalent IPv4 client
            limiter.checkAndConsumeSetupAttempt("::ffff:203.0.113.10").shouldBeRight()
            limiter.checkAndConsumeSetupAttempt("203.0.113.10").shouldBeLeft().retryAfterSeconds shouldBe 60L
        }

        test("stripIpBracketsAndPort normalizes IPv4 host:port and bracketed/bare IPv6 and shares IPv4 buckets") {
            val nowMs = AtomicLong(200_000L)
            val limiter =
                AuthRateLimiter(
                    config =
                        AuthRateLimitConfig(
                            enabled = true,
                            windowSeconds = 60,
                            loginMaxPerIp = 2,
                            loginMaxFailuresPerAccount = 2,
                            setupMaxPerIp = 1,
                        ),
                    clock = { nowMs.get() },
                )

            limiter.stripIpBracketsAndPort("192.0.2.1:54321") shouldBe "192.0.2.1"
            limiter.stripIpBracketsAndPort("192.0.2.1:1") shouldBe "192.0.2.1"
            limiter.stripIpBracketsAndPort("192.0.2.1:65535") shouldBe "192.0.2.1"
            limiter.stripIpBracketsAndPort("192.0.2.1") shouldBe "192.0.2.1"
            // Out-of-range or non-numeric ports are left untouched so malformed strings do not falsely collapse
            limiter.stripIpBracketsAndPort("192.0.2.1:0") shouldBe "192.0.2.1:0"
            limiter.stripIpBracketsAndPort("192.0.2.1:65536") shouldBe "192.0.2.1:65536"
            limiter.stripIpBracketsAndPort("192.0.2.1:abc") shouldBe "192.0.2.1:abc"
            limiter.stripIpBracketsAndPort("[2001:db8::1]:54321") shouldBe "2001:db8::1"
            limiter.stripIpBracketsAndPort("[2001:db8::1]") shouldBe "2001:db8::1"
            limiter.stripIpBracketsAndPort("2001:db8::1") shouldBe "2001:db8::1"

            // Rotating ephemeral source ports on the same IPv4 client share one rate-limit bucket
            limiter.checkAndConsumeLoginIpAttempt("192.0.2.1:50001").shouldBeRight()
            limiter.checkAndConsumeLoginIpAttempt("192.0.2.1:50002").shouldBeRight()
            limiter.checkAndConsumeLoginIpAttempt("192.0.2.1:50003").shouldBeLeft().retryAfterSeconds shouldBe 60L
            limiter.checkAndConsumeLoginIpAttempt("192.0.2.1").shouldBeLeft().retryAfterSeconds shouldBe 60L
            limiter.checkAndConsumeLoginIpAttempt("192.0.2.2:50001").shouldBeRight()
        }
    })
