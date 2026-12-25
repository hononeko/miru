package app.hononeko.miru.adapter.http

import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.left
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.client.request.get
import io.ktor.http.HttpStatusCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.util.concurrent.atomic.AtomicInteger

class JwtAuthSessionTest :
    FunSpec({
        test("coalesces concurrent initial logins and proactive expiry refreshes under mutex") {
            var nowMs = 1_000L
            val loginCalls = AtomicInteger(0)
            val refreshCalls = AtomicInteger(0)
            val gate = CompletableDeferred<Unit>()
            val firstJwt = TestCredentials.jwt(subject = "alice", seed = "jwt-session-1")
            val firstRefresh = TestCredentials.token(prefix = "ref", seed = "jwt-ref-1")
            val refreshedJwt = TestCredentials.jwt(subject = "alice", seed = "jwt-session-2")

            val session =
                JwtAuthSession(
                    authenticate = {
                        val n = loginCalls.incrementAndGet()
                        if (n == 1) gate.await()
                        JwtCredentials(
                            accessToken = firstJwt,
                            refreshToken = firstRefresh,
                            metadata = "meta-$n",
                            expiresAtMs = 60_000L,
                        ).right()
                    },
                    refresh = { lease ->
                        refreshCalls.incrementAndGet()
                        JwtCredentials(
                            accessToken = refreshedJwt,
                            refreshToken = lease.refreshToken,
                            metadata = lease.metadata,
                            expiresAtMs = 120_000L,
                        )
                    },
                    clock = { nowMs },
                    expiryLeewayMs = 10_000L,
                )

            val leases =
                coroutineScope {
                    val d1 = async { session.currentLease().shouldBeRight() }
                    val d2 = async { session.currentLease().shouldBeRight() }
                    gate.complete(Unit)
                    awaitAll(d1, d2)
                }

            loginCalls.get() shouldBe 1
            leases.map { it.accessToken } shouldContainExactly listOf(firstJwt, firstJwt)
            leases.map { it.generation } shouldContainExactly listOf(1L, 1L)
            session.peekMetadata() shouldBe "meta-1"
            session.currentTokensForRedaction() shouldContainExactly listOf(firstJwt, firstRefresh)

            // Advancing within expiryLeewayMs (50_000 >= 60_000 - 10_000) triggers proactive refresh
            nowMs = 50_000L
            val next = session.currentLease().shouldBeRight()
            refreshCalls.get() shouldBe 1
            loginCalls.get() shouldBe 1
            next.accessToken shouldBe refreshedJwt
            next.generation shouldBe 2L
        }

        test("deduplicates concurrent 401 refreshes, falls back to re-login when refresh fails, and guards rotation") {
            val loginCalls = AtomicInteger(0)
            val refreshCalls = AtomicInteger(0)
            val jwt1 = TestCredentials.jwt(subject = "bob", seed = "jwt-rot-1")
            val jwtRotated = TestCredentials.jwt(subject = "bob", seed = "jwt-rot-2")
            val jwtRelogin = TestCredentials.jwt(subject = "bob", seed = "jwt-rot-3")
            val staleRotated = TestCredentials.jwt(subject = "bob", seed = "jwt-rot-stale")

            val session =
                JwtAuthSession(
                    authenticate = {
                        val n = loginCalls.incrementAndGet()
                        JwtCredentials(
                            accessToken = if (n == 1) jwt1 else jwtRelogin,
                            refreshToken = "ref-$n",
                            metadata = n,
                        ).right()
                    },
                    refresh = {
                        refreshCalls.incrementAndGet()
                        null // simulate expired refresh token -> fall back to authenticate
                    },
                )

            val initial = session.currentLease().shouldBeRight()
            initial.accessToken shouldBe jwt1
            initial.generation shouldBe 1L

            // Valid rotation updates active token and bumps generation (1 -> 2) so concurrent 401s coalesce onto it
            session.rotateAccessToken(usedAccessToken = jwt1, newAccessToken = jwtRotated, usedGeneration = initial.generation)
            val rotated = session.currentLease().shouldBeRight()
            rotated.accessToken shouldBe jwtRotated
            rotated.generation shouldBe 2L

            // Out-of-order rotation with stale token/generation is ignored
            session.rotateAccessToken(usedAccessToken = jwt1, newAccessToken = staleRotated, usedGeneration = initial.generation)
            session.currentLease().shouldBeRight().let { current ->
                current.accessToken shouldBe jwtRotated
                current.generation shouldBe 2L
            }

            // Concurrent 401 caller holding the pre-rotation lease (gen=1) coalesces onto rotated lease (gen=2) with zero login/refresh
            val coalescedOntoRotated = session.refreshAfterUnauthorized(initial).shouldBeRight()
            coalescedOntoRotated.accessToken shouldBe jwtRotated
            coalescedOntoRotated.generation shouldBe 2L
            refreshCalls.get() shouldBe 0
            loginCalls.get() shouldBe 1

            // 401 on the rotated lease (gen=2) attempts refresh -> fails -> falls back to full re-login, bumping generation to 3
            val refreshed = session.refreshAfterUnauthorized(rotated).shouldBeRight()
            refreshed.accessToken shouldBe jwtRelogin
            refreshed.generation shouldBe 3L
            refreshCalls.get() shouldBe 1
            loginCalls.get() shouldBe 2

            // A second caller reporting the older generation=2 gets generation=3 immediately without another login
            val coalesced = session.refreshAfterUnauthorized(rotated).shouldBeRight()
            coalesced.accessToken shouldBe jwtRelogin
            coalesced.generation shouldBe 3L
            loginCalls.get() shouldBe 2
            refreshCalls.get() shouldBe 1

            // Conditional invalidate ignores mismatched token and clears matching token
            session.invalidate(jwt1)
            session.peekMetadata() shouldBe 2
            session.invalidate(jwtRelogin)
            session.peekMetadata().shouldBeNull()
        }

        test("executeWithRetry and executeStreamingWithRetry retry once on 401 and invalidate on persistent 401") {
            val jwt1 = TestCredentials.jwt(subject = "carol", seed = "jwt-exec-1")
            val jwt2 = TestCredentials.jwt(subject = "carol", seed = "jwt-exec-2")
            val loginCalls = AtomicInteger(0)

            val session =
                JwtAuthSession(
                    authenticate = {
                        val n = loginCalls.incrementAndGet()
                        JwtCredentials(accessToken = if (n % 2 == 1) jwt1 else jwt2, metadata = Unit).right()
                    },
                )

            val mockEngine =
                MockEngine { req ->
                    when (req.url.encodedPath) {
                        "/ok-after-retry" ->
                            if (req.headers["X-Used-Token"] == jwt2) {
                                respond("ok", HttpStatusCode.OK)
                            } else {
                                respond("expired", HttpStatusCode.Unauthorized)
                            }

                        else -> respond("still unauthorized", HttpStatusCode.Unauthorized)
                    }
                }

            HttpClient(mockEngine).use { http ->
                val (resp, used) =
                    session
                        .executeWithRetry { lease ->
                            Either.catch {
                                http.get("http://example.test/ok-after-retry") {
                                    headers.append("X-Used-Token", lease.accessToken)
                                }
                            }.mapLeft { MiruError.UpstreamUnavailable("test", it.message.orEmpty()) }
                        }.shouldBeRight()
                resp.status shouldBe HttpStatusCode.OK
                used.accessToken shouldBe jwt2
                loginCalls.get() shouldBe 2

                // Persistent 401 invalidates cached lease
                val (denied, _) =
                    session
                        .executeWithRetry { lease ->
                            Either.catch {
                                http.get("http://example.test/always-401") {
                                    headers.append("X-Used-Token", lease.accessToken)
                                }
                            }.mapLeft { MiruError.UpstreamUnavailable("test", it.message.orEmpty()) }
                        }.shouldBeRight()
                denied.status shouldBe HttpStatusCode.Unauthorized
                session.peekMetadata().shouldBeNull()

                // Streaming retry succeeds on second attempt, and fails + invalidates on persistent 401
                val streamResult =
                    session
                        .executeStreamingWithRetry { lease, allowRetry ->
                            if (lease.accessToken == jwt1 && allowRetry) {
                                StreamingJwtAttempt.Unauthorized.right()
                            } else {
                                StreamingJwtAttempt.Completed(result = "stream-ok".right()).right()
                            }
                        }.shouldBeRight()
                streamResult shouldBe "stream-ok"

                session
                    .executeStreamingWithRetry<String> { _, allowRetry ->
                        if (allowRetry) {
                            StreamingJwtAttempt.Unauthorized.right()
                        } else {
                            StreamingJwtAttempt
                                .Completed(
                                    result = MiruError.UpstreamAuthError("test", "denied").left(),
                                    unauthorized = true,
                                ).right()
                        }
                    }.shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.UpstreamAuthError>()
                session.peekMetadata().shouldBeNull()
            }
        }

        test("redacts tokens in toString and redactSecrets") {
            val access = TestCredentials.jwt(subject = "dave", seed = "jwt-redact-acc")
            val refresh = TestCredentials.token(prefix = "ref", seed = "jwt-redact-ref")
            val apiKey = TestCredentials.apiKey(prefix = "disp", seed = "jwt-redact-key")
            val lease = JwtLease(accessToken = access, refreshToken = refresh, generation = 1L, metadata = Unit)
            val creds = JwtCredentials(accessToken = access, refreshToken = refresh, metadata = Unit)

            lease.toString() shouldNotContain access
            lease.toString() shouldNotContain refresh
            creds.toString() shouldNotContain access
            creds.toString() shouldNotContain refresh

            val raw = """Authorization: Bearer $access, X-API-Key: $apiKey, {"refresh":"$refresh"}"""
            val redacted = JwtAuthSession.redactSecrets(raw, listOf(access, refresh, apiKey))
            redacted shouldNotContain access
            redacted shouldNotContain refresh
            redacted shouldNotContain apiKey
        }
    })
