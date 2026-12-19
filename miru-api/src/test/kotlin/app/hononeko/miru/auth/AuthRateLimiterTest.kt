package app.hononeko.miru.auth

import app.hononeko.miru.config.AuthRateLimitConfig
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.testing.testApplication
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

        test("resolveClientIp ignores forwarding headers when untrusted and uses rightmost X-Forwarded-For when trusted") {
            testApplication {
                routing {
                    get("/untrusted") {
                        call.respondText(AuthRateLimiter.resolveClientIp(call, trustProxyHeaders = false))
                    }
                    get("/trusted") {
                        call.respondText(AuthRateLimiter.resolveClientIp(call, trustProxyHeaders = true))
                    }
                }

                // Spoofed X-Forwarded-For ignored when trustProxyHeaders=false
                val untrusted =
                    client.get("/untrusted") {
                        header(HttpHeaders.XForwardedFor, "1.2.3.4, 5.6.7.8")
                        header("X-Real-IP", "9.9.9.9")
                    }
                untrusted.status shouldBe HttpStatusCode.OK
                untrusted.bodyAsText() shouldBe "localhost"

                // Rightmost entry in X-Forwarded-For is returned when trusted (resists client prepended spoof)
                val trustedXff =
                    client.get("/trusted") {
                        header(HttpHeaders.XForwardedFor, "203.0.113.99, 198.51.100.42")
                        header("X-Real-IP", "9.9.9.9")
                    }
                trustedXff.status shouldBe HttpStatusCode.OK
                trustedXff.bodyAsText() shouldBe "198.51.100.42"

                // Falls back to X-Real-IP when X-Forwarded-For is absent or blank
                val trustedRealIp =
                    client.get("/trusted") {
                        header(HttpHeaders.XForwardedFor, " , ")
                        header("X-Real-IP", "192.0.2.77")
                    }
                trustedRealIp.bodyAsText() shouldBe "192.0.2.77"

                // Multiple separate X-Forwarded-For headers: rightmost entry across ALL headers wins
                val multiHeaderXff =
                    client.get("/trusted") {
                        headers.append(HttpHeaders.XForwardedFor, "203.0.113.1, 203.0.113.2")
                        headers.append(HttpHeaders.XForwardedFor, "198.51.100.77")
                    }
                multiHeaderXff.bodyAsText() shouldBe "198.51.100.77"

                // Multiple X-Forwarded-For headers where the last one is blank still picks rightmost non-empty
                val multiHeaderTrailingBlank =
                    client.get("/trusted") {
                        headers.append(HttpHeaders.XForwardedFor, "203.0.113.10")
                        headers.append(HttpHeaders.XForwardedFor, " , ")
                    }
                multiHeaderTrailingBlank.bodyAsText() shouldBe "203.0.113.10"

                // Multiple X-Real-IP headers: rightmost non-empty value wins
                val multiRealIp =
                    client.get("/trusted") {
                        headers.append("X-Real-IP", "203.0.113.99")
                        headers.append("X-Real-IP", "192.0.2.88")
                    }
                multiRealIp.bodyAsText() shouldBe "192.0.2.88"
            }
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

        test("canonicalizes equivalent IPv6 representations into the same bucket and resolves IPv6 proxy headers") {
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

            testApplication {
                routing {
                    get("/trusted") {
                        call.respondText(AuthRateLimiter.resolveClientIp(call, trustProxyHeaders = true))
                    }
                }

                val xffIpv6 =
                    client.get("/trusted") {
                        header(HttpHeaders.XForwardedFor, "203.0.113.99, 2001:0db8:85a3:0000:0000:8a2e:0370:7334")
                    }
                xffIpv6.status shouldBe HttpStatusCode.OK
                xffIpv6.bodyAsText() shouldBe "2001:0db8:85a3:0000:0000:8a2e:0370:7334"

                val realIpIpv6 =
                    client.get("/trusted") {
                        header("X-Real-IP", "2001:db8::cafe")
                    }
                realIpIpv6.bodyAsText() shouldBe "2001:db8::cafe"
            }
        }
    })
