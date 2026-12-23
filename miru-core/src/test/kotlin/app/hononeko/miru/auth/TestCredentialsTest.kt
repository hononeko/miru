package app.hononeko.miru.auth

import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.ints.shouldBeGreaterThanOrEqual
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldHaveLength
import io.kotest.matchers.string.shouldMatch
import io.kotest.matchers.string.shouldNotStartWith
import io.kotest.matchers.string.shouldStartWith
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.util.Base64

class TestCredentialsTest :
    FunSpec({
        val base64UrlDecoder = Base64.getUrlDecoder()

        test("password always satisfies PasswordPolicy across repeated generations and supports custom length and seeding") {
            val passwords = (1..25).map { TestCredentials.password() }
            passwords.toSet() shouldHaveSize 25

            for (pwd in passwords) {
                pwd shouldHaveLength 16
                PasswordPolicy.validationError(pwd).shouldBeNull()
                pwd.any { it.isUpperCase() }.shouldBeTrue()
                pwd.any { it.isLowerCase() }.shouldBeTrue()
                pwd.any { it.isDigit() }.shouldBeTrue()
                pwd.any { it in "!@#%_-+=" }.shouldBeTrue()
            }

            val minLengthPwd = TestCredentials.password(length = PasswordPolicy.MIN_LENGTH)
            minLengthPwd shouldHaveLength PasswordPolicy.MIN_LENGTH
            PasswordPolicy.validationError(minLengthPwd).shouldBeNull()

            val longPwd = TestCredentials.password(length = 300, seed = "long-pwd")
            longPwd shouldHaveLength 300
            PasswordPolicy.validationError(longPwd).shouldBeNull()

            TestCredentials.password(seed = "stable-1") shouldBe TestCredentials.password(seed = "stable-1")
            TestCredentials.password(seed = "stable-1") shouldNotBe TestCredentials.password(seed = "stable-2")

            shouldThrow<IllegalArgumentException> {
                TestCredentials.password(length = PasswordPolicy.MIN_LENGTH - 1)
            }
        }

        test("weakPassword intentionally fails PasswordPolicy") {
            val weak1 = TestCredentials.weakPassword()
            val weak2 = TestCredentials.weakPassword()
            weak1 shouldNotBe weak2
            PasswordPolicy.validationError(weak1).shouldNotBeNull()
            TestCredentials.weakPassword(seed = "weak-seed") shouldBe TestCredentials.weakPassword(seed = "weak-seed")
        }

        test("encryptionKey and sessionSecret satisfy minimum length and CredentialCrypto.validateKey") {
            val enc1 = TestCredentials.encryptionKey()
            val enc2 = TestCredentials.encryptionKey()
            enc1 shouldNotBe enc2
            enc1.length shouldBeGreaterThanOrEqual CredentialCrypto.MIN_KEY_LENGTH
            CredentialCrypto.isValidKey(enc1).shouldBeTrue()
            CredentialCrypto.validateKey(enc1).shouldBeRight() shouldBe enc1

            val exactMinKey = TestCredentials.encryptionKey(length = CredentialCrypto.MIN_KEY_LENGTH)
            exactMinKey shouldHaveLength CredentialCrypto.MIN_KEY_LENGTH
            CredentialCrypto.validateKey(exactMinKey).shouldBeRight()

            val sess1 = TestCredentials.sessionSecret()
            val sess2 = TestCredentials.sessionSecret()
            sess1 shouldNotBe sess2
            sess1.length shouldBeGreaterThanOrEqual 32
            TestCredentials.encryptionKey(seed = "same") shouldNotBe TestCredentials.sessionSecret(seed = "same")
            TestCredentials.sessionSecret(seed = "sess-a") shouldBe TestCredentials.sessionSecret(seed = "sess-a")

            shouldThrow<IllegalArgumentException> {
                TestCredentials.encryptionKey(length = CredentialCrypto.MIN_KEY_LENGTH - 1)
            }
            shouldThrow<IllegalArgumentException> {
                TestCredentials.sessionSecret(length = 31)
            }
        }

        test("tokens, API keys, provider keys, webhook secrets, and S3 keys follow expected formats and uniqueness") {
            val tok1 = TestCredentials.token()
            val tok2 = TestCredentials.token()
            tok1 shouldStartWith "tok_"
            tok1 shouldNotBe tok2
            TestCredentials.token(prefix = "custom", seed = "s1") shouldStartWith "custom_"
            TestCredentials.token(prefix = "custom", seed = "s1") shouldBe TestCredentials.token(prefix = " custom ", seed = "s1")
            TestCredentials.token(prefix = "") shouldMatch Regex("^[A-Za-z0-9_-]{24}$")
            TestCredentials.token(prefix = "   ") shouldMatch Regex("^[A-Za-z0-9_-]{24}$")

            val apiKey = TestCredentials.apiKey()
            apiKey shouldStartWith "miru_"
            apiKey shouldNotBe TestCredentials.apiKey()
            TestCredentials.apiKey(prefix = "") shouldMatch Regex("^[A-Za-z0-9_-]{32}$")
            TestCredentials.apiKey(prefix = "miru", seed = "a1") shouldBe TestCredentials.apiKey(prefix = " miru ", seed = "a1")

            val plex = TestCredentials.plexToken()
            plex shouldStartWith "plex_"
            plex shouldNotBe TestCredentials.plexToken()

            val jellyfin = TestCredentials.jellyfinApiKey()
            jellyfin shouldMatch Regex("^[0-9a-f]{32}$")
            jellyfin shouldNotBe TestCredentials.jellyfinApiKey()

            val silo = TestCredentials.siloApiKey()
            silo shouldStartWith "sa_"
            silo shouldMatch Regex("""^sa_[A-Za-z0-9_\-.]+$""")
            silo shouldNotBe TestCredentials.siloApiKey()

            val webhook = TestCredentials.webhookSecret()
            webhook shouldStartWith "whsec_"
            webhook.length shouldBeGreaterThanOrEqual 32
            webhook shouldNotBe TestCredentials.webhookSecret()

            val accessKeyId = TestCredentials.s3AccessKeyId()
            accessKeyId shouldHaveLength 20
            accessKeyId shouldStartWith "TESTKEY"
            accessKeyId shouldNotStartWith "AKIA"
            accessKeyId shouldNotStartWith "ASIA"
            accessKeyId shouldMatch Regex("^[A-Z0-9]{20}$")

            val secretKey = TestCredentials.s3SecretKey()
            secretKey shouldHaveLength 40
            secretKey shouldNotBe TestCredentials.s3SecretKey()

            shouldThrow<IllegalArgumentException> { TestCredentials.token(byteLength = 0) }
            shouldThrow<IllegalArgumentException> { TestCredentials.apiKey(byteLength = 0) }
        }

        test("username produces normalized unique usernames") {
            val u1 = TestCredentials.username()
            val u2 = TestCredentials.username()
            u1 shouldNotBe u2
            u1 shouldMatch Regex("^[a-z0-9_]{3,64}$")
            TestCredentials.username(prefix = "Admin User!", seed = "u1") shouldStartWith "admin_user_"
            TestCredentials.username(prefix = "   ", seed = "u1") shouldStartWith "user_"
        }

        test("jwt produces a structurally valid 3-segment base64url synthetic token") {
            val jwt1 = TestCredentials.jwt(subject = "alice", issuer = "https://idp.example.test")
            val jwt2 = TestCredentials.jwt(subject = "alice", issuer = "https://idp.example.test")
            jwt1 shouldNotBe jwt2

            val segments = jwt1.split('.')
            segments shouldHaveSize 3
            val header = String(base64UrlDecoder.decode(segments[0]), Charsets.UTF_8)
            val payload = String(base64UrlDecoder.decode(segments[1]), Charsets.UTF_8)
            val sigBytes = base64UrlDecoder.decode(segments[2])

            header shouldBe """{"alg":"HS256","typ":"JWT"}"""
            payload shouldContain """"sub":"alice""""
            payload shouldContain """"iss":"https://idp.example.test""""
            payload shouldContain """"jti":""""
            sigBytes.size shouldBe 32

            val specialSubject = listOf("alice", '\b', '\u000C', '\u0001', '\n', '"', '\\').joinToString(separator = "")
            val escapedJwt = TestCredentials.jwt(subject = specialSubject, issuer = "https://idp.example.test", seed = "esc")
            val escapedPayload =
                Json.parseToJsonElement(String(base64UrlDecoder.decode(escapedJwt.split('.')[1]), Charsets.UTF_8)).jsonObject
            escapedPayload["sub"]?.jsonPrimitive?.content shouldBe specialSubject

            TestCredentials.jwt(subject = "bob", seed = "jwt-1") shouldBe TestCredentials.jwt(subject = "bob", seed = "jwt-1")
        }
    })
