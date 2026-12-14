package app.hononeko.miru

import app.hononeko.miru.backup.BackupArchiveCrypto
import arrow.core.Either
import kotlinx.coroutines.runBlocking
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path

/**
 * Offline backup utility subcommand (`miru backup decrypt <input.db.gz.enc> <output.db.gz> [--key-file <path>]`).
 *
 * Allows operators to decrypt client-side encrypted (`MIRUENC1`) off-site backup archives without
 * starting the HTTP server or opening a database.
 */
object BackupCli {
    @Suppress("ReturnCount")
    fun run(
        args: List<String>,
        env: Map<String, String> = System.getenv(),
        stdout: PrintStream = System.out,
        stderr: PrintStream = System.err,
    ): Int {
        if (args.isEmpty() || args.first() in setOf("-h", "--help", "help")) {
            printUsage(stdout)
            return 0
        }

        val subcommand = args.first()
        if (subcommand != "decrypt") {
            stderr.println("Unknown backup subcommand: '$subcommand'")
            printUsage(stderr)
            return 2
        }

        return runDecrypt(args.drop(1), env, stdout, stderr)
    }

    @Suppress("ReturnCount")
    private fun runDecrypt(
        args: List<String>,
        env: Map<String, String>,
        stdout: PrintStream,
        stderr: PrintStream,
    ): Int {
        val positional = mutableListOf<String>()
        var keyFilePath: String? = null
        var idx = 0
        while (idx < args.size) {
            when (val arg = args[idx]) {
                "-h", "--help" -> {
                    printUsage(stdout)
                    return 0
                }

                "--key-file" -> {
                    val value = args.getOrNull(idx + 1)
                    if (value.isNullOrBlank()) {
                        stderr.println("Missing path after --key-file")
                        return 2
                    }
                    keyFilePath = value
                    idx += 2
                }

                else -> {
                    if (arg.startsWith("-")) {
                        stderr.println("Unknown option: $arg")
                        printUsage(stderr)
                        return 2
                    }
                    positional += arg
                    idx++
                }
            }
        }

        if (positional.size != 2) {
            stderr.println("Expected <input.db.gz.enc> and <output.db.gz>")
            printUsage(stderr)
            return 2
        }

        val inputPath = Path.of(positional[0])
        val outputPath = Path.of(positional[1])
        if (!Files.isRegularFile(inputPath)) {
            stderr.println("Input file does not exist: $inputPath")
            return 1
        }

        val masterKey =
            resolveKey(keyFilePath, env).fold(
                ifLeft = { msg ->
                    stderr.println(msg)
                    return 1
                },
                ifRight = { it },
            )

        val decrypted =
            runBlocking {
                BackupArchiveCrypto.decryptFile(
                    inputPath = inputPath,
                    outputPath = outputPath,
                    masterKey = masterKey,
                )
            }

        return decrypted.fold(
            ifLeft = { err ->
                stderr.println("Error: ${err.message}")
                1
            },
            ifRight = { bytesWritten ->
                stdout.println("Decrypted $inputPath -> $outputPath ($bytesWritten bytes)")
                0
            },
        )
    }

    private fun resolveKey(
        keyFilePath: String?,
        env: Map<String, String>,
    ): Either<String, String> {
        if (keyFilePath != null) {
            return Either
                .catch {
                    Files.readString(Path.of(keyFilePath), StandardCharsets.UTF_8).trim()
                }.mapLeft { ex ->
                    "Failed to read encryption key file '$keyFilePath': ${ex.message ?: ex.javaClass.simpleName}"
                }.let { result ->
                    result.fold(
                        ifLeft = { Either.Left(it) },
                        ifRight = { key ->
                            if (key.isBlank()) Either.Left("Encryption key file '$keyFilePath' is empty") else Either.Right(key)
                        },
                    )
                }
        }
        val fromEnv =
            env["BACKUP_S3_ENCRYPTION_KEY"]?.trim()?.takeIf { it.isNotEmpty() }
                ?: env["MIRU_ENCRYPTION_KEY"]?.trim()?.takeIf { it.isNotEmpty() }
        return if (fromEnv != null) {
            Either.Right(fromEnv)
        } else {
            Either.Left(
                "No encryption key provided. Pass --key-file <path> or set BACKUP_S3_ENCRYPTION_KEY / MIRU_ENCRYPTION_KEY.",
            )
        }
    }

    private fun printUsage(out: PrintStream) {
        out.println(
            """
            Usage:
              miru backup decrypt <input.db.gz.enc> <output.db.gz> [--key-file <path>]

            Reads the encryption key from --key-file, BACKUP_S3_ENCRYPTION_KEY, or MIRU_ENCRYPTION_KEY.
            """.trimIndent(),
        )
    }
}
