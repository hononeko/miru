package app.hononeko.miru.importer.cli

import app.hononeko.miru.ImportCli
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.model.MediaServerRecord
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.util.zip.GZIPOutputStream

private fun captureCliRun(
    args: List<String>,
    env: Map<String, String> = emptyMap(),
): Triple<Int, String, String> {
    val outBuf = ByteArrayOutputStream()
    val errBuf = ByteArrayOutputStream()
    val code =
        ImportCli.run(
            args = args,
            out = PrintStream(outBuf, true, Charsets.UTF_8),
            err = PrintStream(errBuf, true, Charsets.UTF_8),
            env = env,
            hocon = null,
        )
    return Triple(code, outBuf.toString(Charsets.UTF_8), errBuf.toString(Charsets.UTF_8))
}

class PlaybackReportingCliTest :
    FunSpec({
        test("handles --help, missing --file, unknown options, and imports gzipped TSV end-to-end") {
            val (helpCode, helpOut, _) = captureCliRun(listOf("playback-reporting", "--help"))
            helpCode shouldBe 0
            helpOut shouldContain "import playback-reporting"

            val (missingCode, _, missingErr) = captureCliRun(listOf("playback-reporting"))
            missingCode shouldBe 1
            missingErr shouldContain "--file"

            val (badOptCode, _, badOptErr) = captureCliRun(listOf("playback-reporting", "--bogus"))
            badOptCode shouldBe 1
            badOptErr shouldContain "Unknown option"

            val dir = Files.createTempDirectory("miru-pr-cli-")
            try {
                val dbPath = dir.resolve("miru.db").toString()
                DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight().use { handle ->
                    runBlocking {
                        ExposedMediaServerRepository(handle)
                            .upsert(
                                MediaServerRecord(
                                    id = "jf-cli",
                                    name = "CLI Jellyfin",
                                    serverType = "jellyfin",
                                    machineId = "mach-jf-cli",
                                    baseUrl = "http://jellyfin.local:8096",
                                    encryptedToken = null,
                                    createdAtMs = 1_000L,
                                    updatedAtMs = 1_000L,
                                ),
                            ).shouldBeRight()
                    }
                }
                val gzFile = dir.resolve("backup.tsv.gz")
                val tsv =
                    listOf("2025-03-01 12:00:00", "u1", "i1", "Movie", "Oppenheimer", "DirectPlay", "Web", "Chrome", "10800")
                        .joinToString("\t") + "\n"
                Files.write(
                    gzFile,
                    ByteArrayOutputStream().use { out ->
                        GZIPOutputStream(out).use { it.write(tsv.toByteArray(Charsets.UTF_8)) }
                        out.toByteArray()
                    },
                )
                val env =
                    mapOf(
                        "DB_ENGINE" to "sqlite",
                        "SQLITE_PATH" to dbPath,
                    )

                val (dryCode, dryOut, _) =
                    captureCliRun(
                        listOf("playback-reporting", "--file", gzFile.toString(), "--server", "jf-cli", "--timezone", "UTC", "--dry-run"),
                        env = env,
                    )
                dryCode shouldBe 0
                dryOut shouldContain "DRY-RUN complete"
                dryOut shouldContain "historyImported:"
                dryOut shouldContain "historySkippedShort:"
                dryOut shouldContain "historySkippedUnsupported:"
                dryOut shouldContain "TSV"

                val (runCode, runOut, _) =
                    captureCliRun(
                        listOf("playback-reporting", "--file", gzFile.toString(), "--server", "jf-cli", "--timezone", "America/Chicago"),
                        env = env,
                    )
                runCode shouldBe 0
                runOut shouldContain "IMPORT complete"
                runOut shouldContain "historySkippedShort:"
                runOut shouldContain "historySkippedUnsupported:"
                runOut shouldContain "America/Chicago"
            } finally {
                dir.toFile().deleteRecursively()
            }
        }
    })
