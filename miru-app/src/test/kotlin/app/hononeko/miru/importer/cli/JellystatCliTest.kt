package app.hononeko.miru.importer.cli

import app.hononeko.miru.ImportCli
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files

class JellystatCliTest :
    FunSpec({
        fun capture(block: (PrintStream, PrintStream) -> Int): Triple<Int, String, String> {
            val outBos = ByteArrayOutputStream()
            val errBos = ByteArrayOutputStream()
            val code = block(PrintStream(outBos), PrintStream(errBos))
            return Triple(code, outBos.toString(Charsets.UTF_8), errBos.toString(Charsets.UTF_8))
        }

        test("handles help, missing --file, and unknown flags") {
            val (helpCode, helpOut, _) = capture { out, err -> ImportCli.run(listOf("jellystat", "--help"), out, err) }
            helpCode shouldBe 0
            helpOut shouldContain "import jellystat"

            val (missCode, _, missErr) = capture { out, err -> ImportCli.run(listOf("jellystat"), out, err) }
            missCode shouldBe 1
            missErr shouldContain "Missing required --file"

            val (unkCode, _, unkErr) = capture { out, err -> ImportCli.run(listOf("jellystat", "--bogus"), out, err) }
            unkCode shouldBe 1
            unkErr shouldContain "Unknown option '--bogus'"
        }

        test("imports a Jellystat JSONL backup in dry-run and commit mode via CLI") {
            val tempDir = Files.createTempDirectory("miru-jellystat-cli-test-")
            try {
                val dbPath = tempDir.resolve("miru.db").toString()
                val backup =
                    Files.writeString(
                        tempDir.resolve("backup.jsonl"),
                        buildString {
                            appendLine("""{"type":"row","table":"jf_users","data":{"Id":"u1","Name":"Alice"}}""")
                            append(
                                """{"type":"row","table":"jf_playback_activity","data":{"Id":"1","UserId":"u1",""" +
                                    """"UserName":"Alice","ServerId":"s1","NowPlayingItemId":"m1",""" +
                                    """"NowPlayingItemName":"Dune","NowPlayingItemType":"Movie",""" +
                                    """"PlaybackDuration":3600,"ActivityDateInserted":"2025-05-01T20:00:00Z"}}""",
                            )
                        },
                    )
                val env = mapOf("DB_ENGINE" to "sqlite", "DB_SQLITE_PATH" to dbPath)

                val dryCodeAndOut =
                    capture { out, err ->
                        ImportCli.run(
                            args =
                                listOf(
                                    "jellystat",
                                    "--file",
                                    backup.toString(),
                                    "--dry-run",
                                    "--no-upgrade-sparse",
                                    "--no-semantic-dedup",
                                ),
                            out = out,
                            err = err,
                            env = env,
                            hocon = null,
                        )
                    }
                val (dryCode, dryOut, _) = dryCodeAndOut
                dryCode shouldBe 0
                dryOut shouldContain "Jellystat DRY-RUN complete:"
                dryOut shouldContain "historyImported:"
                dryOut shouldContain "historySkippedShort:"
                dryOut shouldContain "historySkippedUnsupported:"
                dryOut shouldContain "1"

                val (commitCode, commitOut, _) =
                    capture { out, err ->
                        ImportCli.run(
                            args = listOf("jellystat", "--file", backup.toString()),
                            out = out,
                            err = err,
                            env = env,
                            hocon = null,
                        )
                    }
                commitCode shouldBe 0
                commitOut shouldContain "Jellystat IMPORT complete:"
            } finally {
                tempDir.toFile().deleteRecursively()
            }
        }
    })
