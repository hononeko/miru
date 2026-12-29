package app.hononeko.miru

import app.hononeko.miru.backup.engine.BackupArchiveCrypto
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files

class BackupCliTest :
    FunSpec({
        val masterKey = "cli-test-encryption-key-0123456789abcdef0123456789"

        test("decrypts MIRUENC1 archive offline using env var or --key-file") {
            val dir = Files.createTempDirectory("miru-backup-cli-")
            try {
                val plain = dir.resolve("snap.db.gz")
                val enc = dir.resolve("snap.db.gz.enc")
                val out1 = dir.resolve("out1.db.gz")
                val out2 = dir.resolve("out2.db.gz")
                val keyFile = dir.resolve("backup.key")

                val payload = "hello-miru-offline-backup-restore".toByteArray(StandardCharsets.UTF_8)
                Files.write(plain, payload)
                Files.writeString(keyFile, "$masterKey\n", StandardCharsets.UTF_8)
                BackupArchiveCrypto.encryptFile(plain, enc, masterKey).shouldBeRight()

                val stdout1 = ByteArrayOutputStream()
                val stderr1 = ByteArrayOutputStream()
                val exit1 =
                    BackupCli.run(
                        args = listOf("decrypt", enc.toString(), out1.toString()),
                        env = mapOf("MIRU_ENCRYPTION_KEY" to masterKey),
                        stdout = PrintStream(stdout1),
                        stderr = PrintStream(stderr1),
                    )
                exit1 shouldBe 0
                Files.readAllBytes(out1) shouldBe payload
                stdout1.toString(StandardCharsets.UTF_8) shouldContain "Decrypted"

                val stdout2 = ByteArrayOutputStream()
                val stderr2 = ByteArrayOutputStream()
                val exit2 =
                    BackupCli.run(
                        args = listOf("decrypt", enc.toString(), out2.toString(), "--key-file", keyFile.toString()),
                        env = emptyMap(),
                        stdout = PrintStream(stdout2),
                        stderr = PrintStream(stderr2),
                    )
                exit2 shouldBe 0
                Files.readAllBytes(out2) shouldBe payload
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("returns non-zero exit codes for missing key, missing input, or unknown subcommand") {
            val stderr = ByteArrayOutputStream()
            BackupCli.run(listOf("unknown"), emptyMap(), PrintStream(ByteArrayOutputStream()), PrintStream(stderr)) shouldBe 2
            BackupCli.run(
                args = listOf("decrypt", "/nonexistent/file.enc", "/tmp/out.gz"),
                env = emptyMap(),
                stdout = PrintStream(ByteArrayOutputStream()),
                stderr = PrintStream(stderr),
            ) shouldBe 1
            BackupCli.run(listOf("--help"), emptyMap(), PrintStream(ByteArrayOutputStream()), PrintStream(stderr)) shouldBe 0
        }
    })
