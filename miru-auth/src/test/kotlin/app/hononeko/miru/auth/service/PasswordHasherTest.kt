package app.hononeko.miru.auth.service

import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldStartWith
import app.hononeko.miru.auth.TestCredentials

class PasswordHasherTest :
    FunSpec({
        test("uses OWASP Argon2id defaults and produces PHC formatted hashes") {
            val defaults = Argon2Params()
            defaults.memoryKb shouldBe 19_456
            defaults.iterations shouldBe 2
            defaults.parallelism shouldBe 1
            defaults.saltBytes shouldBe 16
            defaults.hashBytes shouldBe 32

            val hasher = Argon2idPasswordHasher()
            val validPassword = TestCredentials.password()
            val wrongPassword = TestCredentials.password()
            val encoded = hasher.hash(validPassword)
            encoded shouldStartWith "\$argon2id\$v=19\$m=19456,t=2,p=1\$"
            encoded.split('$').size shouldBe 6

            hasher.verify(validPassword, encoded) shouldBe true
            hasher.verify(wrongPassword, encoded) shouldBe false
        }

        test("generates unique salts per hash") {
            val hasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1))
            val password = TestCredentials.password()
            val h1 = hasher.hash(password)
            val h2 = hasher.hash(password)

            h1 shouldNotBe h2
            hasher.verify(password, h1) shouldBe true
            hasher.verify(password, h2) shouldBe true
        }

        test("rejects malformed, unsupported, or tampered PHC hashes safely") {
            val hasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1))
            val password = TestCredentials.password()
            val valid = hasher.hash(password)
            val parts = valid.split('$')
            val tamperedHash = parts.dropLast(1).joinToString("$") + "\$AAAA"

            hasher.verify(password, "") shouldBe false
            hasher.verify(password, "not-a-phc-hash") shouldBe false
            hasher.verify(password, "\$bcrypt\$v=19\$m=1024,t=1,p=1\$c2FsdA\$aGFzaA") shouldBe false
            hasher.verify(password, "\$argon2id\$v=16\$m=1024,t=1,p=1\$c2FsdA\$aGFzaA") shouldBe false
            hasher.verify(password, "\$argon2id\$v=19\$m=0,t=1,p=1\$c2FsdA\$aGFzaA") shouldBe false
            hasher.verify(password, "\$argon2id\$v=19\$m=1024,t=1,p=1\$c2FsdA\$aGFzaA") shouldBe false
            hasher.verify(password, "\$argon2id\$v=19\$m=1024,t=1,p=1\$!!!badbase64!!!\$aGFzaA") shouldBe false
            hasher.verify(password, tamperedHash) shouldBe false
        }
    })
