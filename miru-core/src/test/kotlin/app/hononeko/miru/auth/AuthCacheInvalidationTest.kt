package app.hononeko.miru.auth

import app.hononeko.miru.persistence.repository.ReferenceTableSnapshot
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

class AuthCacheInvalidationTest :
    FunSpec({
        test("AuthCacheInvalidationCodec round-trips all message variants and redacts credential hashes in toString") {
            val secretHash = TestCredentials.apiKey("cred-hash")
            val messages =
                listOf(
                    AuthCacheInvalidationMessage.CredentialRevoked("SESSION", secretHash),
                    AuthCacheInvalidationMessage.CredentialRevoked("API_KEY", secretHash),
                    AuthCacheInvalidationMessage.CredentialRevoked("NO_AUTH", secretHash),
                    AuthCacheInvalidationMessage.AccountSessionsRevoked("acc-123"),
                    AuthCacheInvalidationMessage.AccountChanged("acc:with:colon"),
                    AuthCacheInvalidationMessage.AccountLinksChanged("acc-456"),
                    AuthCacheInvalidationMessage.AllInvalidated,
                )

            messages.forEach { message ->
                val encoded = AuthCacheInvalidationCodec.encode(message)
                AuthCacheInvalidationCodec.decode(encoded) shouldBe message
            }

            val revoked = AuthCacheInvalidationMessage.CredentialRevoked("SESSION", secretHash)
            revoked.toString() shouldContain "***"
            revoked.toString() shouldNotContain secretHash
        }

        test("AuthCacheInvalidationCodec fails closed to AllInvalidated on malformed, oversized, or unknown payloads") {
            AuthCacheInvalidationCodec.decode(null) shouldBe AuthCacheInvalidationMessage.AllInvalidated
            AuthCacheInvalidationCodec.decode("") shouldBe AuthCacheInvalidationMessage.AllInvalidated
            AuthCacheInvalidationCodec.decode("UNKNOWN:abc") shouldBe AuthCacheInvalidationMessage.AllInvalidated
            AuthCacheInvalidationCodec.decode("S:   ") shouldBe AuthCacheInvalidationMessage.AllInvalidated
            AuthCacheInvalidationCodec.decode("AC:") shouldBe AuthCacheInvalidationMessage.AllInvalidated
            AuthCacheInvalidationCodec.decode("AS:bad\nline") shouldBe AuthCacheInvalidationMessage.AllInvalidated
            AuthCacheInvalidationCodec.decode("K:" + "a".repeat(AuthCacheInvalidationCodec.MAX_PAYLOAD_BYTES + 1)) shouldBe
                AuthCacheInvalidationMessage.AllInvalidated

            AuthCacheInvalidationCodec.encode(
                AuthCacheInvalidationMessage.CredentialRevoked("UNKNOWN", "abc"),
            ) shouldBe "ALL"
            AuthCacheInvalidationCodec.encode(
                AuthCacheInvalidationMessage.AccountChanged("a".repeat(AuthCacheInvalidationCodec.MAX_PAYLOAD_BYTES + 1)),
            ) shouldBe "ALL"
            AuthCacheInvalidationCodec.encode(
                AuthCacheInvalidationMessage.AccountLinksChanged("bad\naccount"),
            ) shouldBe "ALL"
        }

        test("ReferenceTableSnapshot enforces optional TTL expiration and validates positive ttlMs") {
            shouldThrow<IllegalArgumentException> {
                ReferenceTableSnapshot(ttlMs = 0L) { Either.Right(emptyList<String>()) }
            }
            val nowMs = AtomicLong(1_000L)
            val loadCount = AtomicInteger(0)
            val snapshot =
                ReferenceTableSnapshot<String>(
                    isCacheActive = { true },
                    ttlMs = 5_000L,
                    clock = { nowMs.get() },
                ) {
                    val n = loadCount.incrementAndGet()
                    Either.Right(listOf("v$n"))
                }

            snapshot.rows().shouldBeRight() shouldBe listOf("v1")
            nowMs.set(5_999L)
            snapshot.rows().shouldBeRight() shouldBe listOf("v1")
            loadCount.get() shouldBe 1

            nowMs.set(6_000L)
            snapshot.rows().shouldBeRight() shouldBe listOf("v2")
            loadCount.get() shouldBe 2
        }
    })
