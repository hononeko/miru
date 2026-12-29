package app.hononeko.miru.backup.engine

import app.hononeko.miru.auth.TestCredentials
import app.hononeko.miru.domain.error.MiruError
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import java.nio.ByteBuffer
import java.nio.file.Files
import java.security.SecureRandom
import app.hononeko.miru.backup.S3SigV4Signer

class BackupArchiveCryptoTest :
    FunSpec({
        val masterKey = TestCredentials.encryptionKey()
        val wrongKey = TestCredentials.encryptionKey()

        test("round-trips multi-chunk binary payload and verifies exact SHA-256") {
            val dir = Files.createTempDirectory("miru-enc-test-")
            try {
                val plain = dir.resolve("input.db.gz")
                val encrypted = dir.resolve("input.db.gz.enc")
                val restored = dir.resolve("restored.db.gz")

                val data = ByteArray(19_500).also { SecureRandom().nextBytes(it) }
                Files.write(plain, data)

                val stats =
                    BackupArchiveCrypto
                        .encryptFile(plain, encrypted, masterKey, chunkSize = 4_096)
                        .shouldBeRight()
                stats.encryptedSizeBytes shouldBeGreaterThan data.size.toLong()
                stats.encryptedSha256 shouldBe S3SigV4Signer.sha256Hex(Files.readAllBytes(encrypted))

                val written = BackupArchiveCrypto.decryptFile(encrypted, restored, masterKey).shouldBeRight()
                written shouldBe data.size.toLong()
                Files.readAllBytes(restored) shouldBe data
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("round-trips 0-byte empty file cleanly") {
            val dir = Files.createTempDirectory("miru-enc-empty-")
            try {
                val plain = dir.resolve("empty.db.gz")
                val encrypted = dir.resolve("empty.db.gz.enc")
                val restored = dir.resolve("restored.db.gz")
                Files.write(plain, ByteArray(0))

                BackupArchiveCrypto.encryptFile(plain, encrypted, masterKey).shouldBeRight()
                BackupArchiveCrypto.decryptFile(encrypted, restored, masterKey).shouldBeRight() shouldBe 0L
                Files.readAllBytes(restored).size shouldBe 0
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("rejects wrong key, tampered ciphertext, reordered chunks, truncation, and trailing bytes") {
            val dir = Files.createTempDirectory("miru-enc-tamper-")
            try {
                val plain = dir.resolve("sample.db.gz")
                val encrypted = dir.resolve("sample.db.gz.enc")
                val out = dir.resolve("out.db.gz")
                val data = ByteArray(10_000) { idx -> (idx % 251).toByte() }
                Files.write(plain, data)
                BackupArchiveCrypto.encryptFile(plain, encrypted, masterKey, chunkSize = 4_096).shouldBeRight()
                val rawEnc = Files.readAllBytes(encrypted)

                // 1. Wrong key
                BackupArchiveCrypto
                    .decryptFile(encrypted, out, wrongKey)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
                    .message shouldContain "wrong encryption key"

                // 2. Single flipped bit in ciphertext
                val tampered = dir.resolve("tampered.enc")
                val flipped = rawEnc.copyOf()
                flipped[flipped.size - 10] = (flipped[flipped.size - 10].toInt() xor 0x01).toByte()
                Files.write(tampered, flipped)
                BackupArchiveCrypto.decryptFile(tampered, out, masterKey).shouldBeLeft()

                // 3. Reordered chunks (swap chunk 0 and chunk 1)
                val headerSize = 8 + 1 + 4 + 32 + 12
                val chunk0Size = 4 + 1 + 4_096 + 16
                val chunk1Size = 4 + 1 + 4_096 + 16
                val reorderedBytes = ByteArray(rawEnc.size)
                System.arraycopy(rawEnc, 0, reorderedBytes, 0, headerSize)
                System.arraycopy(rawEnc, headerSize + chunk0Size, reorderedBytes, headerSize, chunk1Size)
                System.arraycopy(rawEnc, headerSize, reorderedBytes, headerSize + chunk1Size, chunk0Size)
                System.arraycopy(
                    rawEnc,
                    headerSize + chunk0Size + chunk1Size,
                    reorderedBytes,
                    headerSize + chunk0Size + chunk1Size,
                    rawEnc.size - (headerSize + chunk0Size + chunk1Size),
                )
                val reordered = dir.resolve("reordered.enc")
                Files.write(reordered, reorderedBytes)
                BackupArchiveCrypto.decryptFile(reordered, out, masterKey).shouldBeLeft()

                // 4. Truncated archive (missing final chunk)
                val truncated = dir.resolve("truncated.enc")
                Files.write(truncated, rawEnc.copyOf(headerSize + chunk0Size))
                BackupArchiveCrypto
                    .decryptFile(truncated, out, masterKey)
                    .shouldBeLeft()
                    .message shouldContain "truncated"

                // 5. Trailing bytes appended after final chunk
                val trailing = dir.resolve("trailing.enc")
                val withExtra = ByteBuffer.allocate(rawEnc.size + 4).put(rawEnc).putInt(0x12345678).array()
                Files.write(trailing, withExtra)
                BackupArchiveCrypto
                    .decryptFile(trailing, out, masterKey)
                    .shouldBeLeft()
                    .message shouldContain "trailing"
            } finally {
                dir.toFile().deleteRecursively()
            }
        }
    })
