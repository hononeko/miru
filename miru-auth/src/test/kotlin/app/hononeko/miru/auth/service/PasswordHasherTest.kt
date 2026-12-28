package app.hononeko.miru.auth.service

import app.hononeko.miru.auth.TestCredentials
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldStartWith
import org.bouncycastle.crypto.digests.Blake2bDigest
import org.bouncycastle.crypto.generators.Argon2BytesGenerator
import org.bouncycastle.crypto.params.Argon2Parameters
import org.bouncycastle.util.Strings
import java.util.Base64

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

        test("matches official RFC 9106 Section 5.3 Argon2id test vector") {
            val password = ByteArray(32) { 0x01 }
            val salt = ByteArray(16) { 0x02 }
            val secret = ByteArray(8) { 0x03 }
            val associatedData = ByteArray(12) { 0x04 }

            val actual =
                Argon2id.hash(
                    password = password,
                    salt = salt,
                    memoryKb = 32,
                    iterations = 3,
                    parallelism = 4,
                    outputLength = 32,
                    secret = secret,
                    associatedData = associatedData,
                )

            actual.toLowerHex() shouldBe "0d640df58d78766c08c037a34a8b53c9d01ef0452d75b65eb52520e96b01e659"
        }

        test("matches BouncyCastle BLAKE2b across block boundaries and output lengths") {
            val inputLengths = listOf(0, 1, 3, 64, 127, 128, 129, 255, 256, 257)
            val outputLengths = listOf(1, 16, 32, 48, 64)
            for (inputLen in inputLengths) {
                val data = ByteArray(inputLen) { ((it * 31) + 7).toByte() }
                for (outLen in outputLengths) {
                    val blake = Blake2b(outLen)
                    blake.update(data)
                    val actual = blake.digest()
                    blake.clear()

                    val bc = Blake2bDigest(outLen * 8)
                    bc.update(data, 0, data.size)
                    val expected = ByteArray(outLen)
                    bc.doFinal(expected, 0)

                    actual shouldBe expected
                }
            }

            // Variable-length hash H' for lengths <= 64 and > 64 (including 1024-byte block size)
            val sampleInput = ByteArray(72) { it.toByte() }
            val shortOut = ByteArray(32)
            Argon2id.hashVariableLength(sampleInput, shortOut)
            shortOut.size shouldBe 32
            val blockOut = ByteArray(Argon2id.BLOCK_BYTES)
            Argon2id.hashVariableLength(sampleInput, blockOut)
            blockOut.size shouldBe Argon2id.BLOCK_BYTES
        }

        test("matches BouncyCastle Argon2id bit-for-bit across parameter sets and UTF-8 inputs") {
            val encoder = Base64.getEncoder().withoutPadding()
            val configs =
                listOf(
                    Argon2Params(memoryKb = 8, iterations = 1, parallelism = 1, saltBytes = 8, hashBytes = 16),
                    Argon2Params(memoryKb = 32, iterations = 3, parallelism = 4, saltBytes = 16, hashBytes = 32),
                    Argon2Params(memoryKb = 65, iterations = 2, parallelism = 3, saltBytes = 12, hashBytes = 48),
                    Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1, saltBytes = 16, hashBytes = 32),
                    Argon2Params(memoryKb = 19_456, iterations = 2, parallelism = 1, saltBytes = 16, hashBytes = 32),
                )
            val passwords =
                listOf(
                    "",
                    TestCredentials.password(),
                    "日本語パスワード🔐🔑",
                    "x".repeat(200),
                )

            for (config in configs) {
                val salt = ByteArray(config.saltBytes) { (it + 17).toByte() }
                val hasher = Argon2idPasswordHasher(config)
                for (password in passwords) {
                    val actual =
                        Argon2id.hash(
                            password = password.toCharArray(),
                            salt = salt,
                            memoryKb = config.memoryKb,
                            iterations = config.iterations,
                            parallelism = config.parallelism,
                            outputLength = config.hashBytes,
                        )
                    val bcHash =
                        computeBouncyCastleArgon2id(
                            password = password,
                            salt = salt,
                            memoryKb = config.memoryKb,
                            iterations = config.iterations,
                            parallelism = config.parallelism,
                            outputLength = config.hashBytes,
                        )
                    actual shouldBe bcHash

                    val bcPhc =
                        "\$argon2id\$v=19\$m=${config.memoryKb},t=${config.iterations},p=${config.parallelism}" +
                            "\$${encoder.encodeToString(salt)}\$${encoder.encodeToString(bcHash)}"
                    hasher.verify(password, bcPhc) shouldBe true
                    hasher.verify(password + "!", bcPhc) shouldBe false
                }
            }
        }

        test("rejects malformed, unsupported, short-salt, m<8p, or tampered PHC hashes safely") {
            val hasher = Argon2idPasswordHasher(Argon2Params(memoryKb = 1024, iterations = 1, parallelism = 1))
            val password = TestCredentials.password()
            val valid = hasher.hash(password)
            val parts = valid.split('$')
            val tamperedHash = parts.dropLast(1).joinToString("$") + "\$AAAA"
            val encoder = Base64.getEncoder().withoutPadding()
            val validSalt = encoder.encodeToString(ByteArray(16) { 0x05 })
            val shortSalt = encoder.encodeToString(ByteArray(4) { 0x05 })
            val validDigest = encoder.encodeToString(ByteArray(32) { 0x09 })

            hasher.verify(password, "") shouldBe false
            hasher.verify(password, "not-a-phc-hash") shouldBe false
            hasher.verify(password, "\$bcrypt\$v=19\$m=1024,t=1,p=1\$$validSalt\$$validDigest") shouldBe false
            hasher.verify(password, "\$argon2id\$v=16\$m=1024,t=1,p=1\$$validSalt\$$validDigest") shouldBe false
            hasher.verify(password, "\$argon2id\$v=19\$m=0,t=1,p=1\$$validSalt\$$validDigest") shouldBe false
            hasher.verify(password, "\$argon2id\$v=19\$m=7,t=1,p=1\$$validSalt\$$validDigest") shouldBe false
            hasher.verify(password, "\$argon2id\$v=19\$m=15,t=1,p=2\$$validSalt\$$validDigest") shouldBe false
            hasher.verify(password, "\$argon2id\$v=19\$m=1024,t=0,p=1\$$validSalt\$$validDigest") shouldBe false
            hasher.verify(password, "\$argon2id\$v=19\$m=1024,t=1,p=0\$$validSalt\$$validDigest") shouldBe false
            hasher.verify(password, "\$argon2id\$v=19\$m=1024,t=1,p=1\$$shortSalt\$$validDigest") shouldBe false
            hasher.verify(password, "\$argon2id\$v=19\$m=1024,t=1,p=1\$c2FsdA\$aGFzaA") shouldBe false
            hasher.verify(password, "\$argon2id\$v=19\$m=1024,t=1,p=1\$!!!badbase64!!!\$$validDigest") shouldBe false
            hasher.verify(password, "\$argon2id\$v=19\$m=1024,t=1\$$validSalt\$$validDigest") shouldBe false
            hasher.verify(password, "\$argon2id\$v=19\$m=1024,t=1,x=1\$$validSalt\$$validDigest") shouldBe false
            hasher.verify(password, "\$argon2id\$v=19\$m=+1024,t=1,p=1\$$validSalt\$$validDigest") shouldBe false
            val overMem = Argon2Params.MAX_MEMORY_KB + 1
            val overIter = Argon2Params.MAX_ITERATIONS + 1
            val overPar = Argon2Params.MAX_PARALLELISM + 1
            hasher.verify(password, "\$argon2id\$v=19\$m=$overMem,t=1,p=1\$$validSalt\$$validDigest") shouldBe false
            hasher.verify(password, "\$argon2id\$v=19\$m=1024,t=$overIter,p=1\$$validSalt\$$validDigest") shouldBe false
            hasher.verify(password, "\$argon2id\$v=19\$m=1024,t=1,p=$overPar\$$validSalt\$$validDigest") shouldBe false
            val oversizedSalt = encoder.encodeToString(ByteArray(Argon2Params.MAX_SALT_BYTES + 1) { 0x05 })
            val oversizedHash = encoder.encodeToString(ByteArray(Argon2Params.MAX_HASH_BYTES + 1) { 0x09 })
            hasher.verify(password, "\$argon2id\$v=19\$m=1024,t=1,p=1\$$oversizedSalt\$$validDigest") shouldBe false
            hasher.verify(password, "\$argon2id\$v=19\$m=1024,t=1,p=1\$$validSalt\$$oversizedHash") shouldBe false
            val paddedSalt = Base64.getEncoder().encodeToString(ByteArray(16) { 0x05 })
            val paddedHash = Base64.getEncoder().encodeToString(ByteArray(16) { 0x09 })
            hasher.verify(password, "\$argon2id\$v=19\$m=1024,t=1,p=1\$$paddedSalt\$$validDigest") shouldBe false
            hasher.verify(password, "\$argon2id\$v=19\$m=1024,t=1,p=1\$$validSalt\$$paddedHash") shouldBe false
            hasher.verify(password, tamperedHash) shouldBe false
        }

        test("encodeCharsToUtf8 matches BouncyCastle Strings.toUTF8ByteArray on valid UTF-16 and emits U+FFFD on unpaired surrogates") {
            val validSamples =
                listOf(
                    "plain-ascii".toCharArray(),
                    "日本語パスワード🔐🔑".toCharArray(),
                )
            for (chars in validSamples) {
                encodeCharsToUtf8(chars) shouldBe Strings.toUTF8ByteArray(chars)
            }

            // BouncyCastle Strings.toUTF8ByteArray rejects unpaired UTF-16 surrogates with IllegalStateException
            // rather than replacing them. Our encoder emits standard UTF-8 U+FFFD (EF BF BD), not '?' (3F).
            val replacement = byteArrayOf(0xEF.toByte(), 0xBF.toByte(), 0xBD.toByte())
            val invalidSamples =
                listOf(
                    charArrayOf('a', '\uD83D', 'b') to (byteArrayOf('a'.code.toByte()) + replacement + byteArrayOf('b'.code.toByte())),
                    charArrayOf('a', '\uD83D') to (byteArrayOf('a'.code.toByte()) + replacement),
                    charArrayOf('a', '\uDC00', 'b') to (byteArrayOf('a'.code.toByte()) + replacement + byteArrayOf('b'.code.toByte())),
                    charArrayOf('\uDC00', '\uD83D') to (replacement + replacement),
                )
            for ((chars, expectedUtf8) in invalidSamples) {
                shouldThrow<IllegalStateException> { Strings.toUTF8ByteArray(chars) }
                encodeCharsToUtf8(chars) shouldBe expectedUtf8
            }
        }

        test("validates Argon2Params and low-level Argon2id preconditions") {
            shouldThrow<IllegalArgumentException> { Argon2Params(memoryKb = 7, iterations = 1, parallelism = 1) }
            shouldThrow<IllegalArgumentException> {
                Argon2Params(memoryKb = Argon2Params.MAX_MEMORY_KB + 1, iterations = 1, parallelism = 1)
            }
            shouldThrow<IllegalArgumentException> { Argon2Params(memoryKb = 15, iterations = 1, parallelism = 2) }
            shouldThrow<IllegalArgumentException> { Argon2Params(memoryKb = 64, iterations = 0, parallelism = 1) }
            shouldThrow<IllegalArgumentException> {
                Argon2Params(memoryKb = 64, iterations = Argon2Params.MAX_ITERATIONS + 1, parallelism = 1)
            }
            shouldThrow<IllegalArgumentException> { Argon2Params(memoryKb = 64, iterations = 1, parallelism = 0) }
            shouldThrow<IllegalArgumentException> {
                Argon2Params(memoryKb = 256, iterations = 1, parallelism = Argon2Params.MAX_PARALLELISM + 1)
            }
            shouldThrow<IllegalArgumentException> { Argon2Params(memoryKb = 64, iterations = 1, parallelism = 1, saltBytes = 7) }
            shouldThrow<IllegalArgumentException> {
                Argon2Params(memoryKb = 64, iterations = 1, parallelism = 1, saltBytes = Argon2Params.MAX_SALT_BYTES + 1)
            }
            shouldThrow<IllegalArgumentException> { Argon2Params(memoryKb = 64, iterations = 1, parallelism = 1, hashBytes = 15) }
            shouldThrow<IllegalArgumentException> {
                Argon2Params(memoryKb = 64, iterations = 1, parallelism = 1, hashBytes = Argon2Params.MAX_HASH_BYTES + 1)
            }

            shouldThrow<IllegalArgumentException> { Blake2b(0) }
            shouldThrow<IllegalArgumentException> { Blake2b(65) }
            shouldThrow<IllegalArgumentException> {
                Argon2id.hash(ByteArray(4), ByteArray(4), memoryKb = 8, iterations = 1, parallelism = 1, outputLength = 16)
            }
            shouldThrow<IllegalArgumentException> {
                Argon2id.hash(ByteArray(4), ByteArray(8), memoryKb = 8, iterations = 1, parallelism = 1, outputLength = 3)
            }
        }
    })

private fun computeBouncyCastleArgon2id(
    password: String,
    salt: ByteArray,
    memoryKb: Int,
    iterations: Int,
    parallelism: Int,
    outputLength: Int,
): ByteArray {
    val parameters =
        Argon2Parameters
            .Builder(Argon2Parameters.ARGON2_id)
            .withVersion(Argon2Parameters.ARGON2_VERSION_13)
            .withMemoryAsKB(memoryKb)
            .withIterations(iterations)
            .withParallelism(parallelism)
            .withSalt(salt)
            .build()
    val generator = Argon2BytesGenerator()
    generator.init(parameters)
    val output = ByteArray(outputLength)
    generator.generateBytes(password.toCharArray(), output)
    return output
}

private fun ByteArray.toLowerHex(): String = joinToString("") { "%02x".format(it) }
