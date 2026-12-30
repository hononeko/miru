package app.hononeko.miru.importer.cli

import app.hononeko.miru.ImportCli
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Files
import java.util.zip.GZIPOutputStream

private const val CLI_SAMPLE_JSON =
    """{
  "exportInfo": {"version": "2.11.0"},
  "counts": {"sessions": 2},
  "server": {"id": "ss-1", "name": "JF", "jellyfinSystemId": "SYS-CLI"},
  "userMerges": {"retiredUsers": [{"sourceUserId":"old","targetUserId":"u1"}], "accounts": []},
  "sessions": [
    {
      "id": "c1",
      "serverId": "ss-1",
      "userId": "u1",
      "userName": "alice",
      "itemId": "i1",
      "itemName": "Interstellar",
      "playDuration": 3600,
      "startTime": "2025-05-01T10:00:00Z",
      "endTime": "2025-05-01T11:00:00Z",
      "completed": true,
      "isInferred": false,
      "rawData": {"Type": "Movie"}
    },
    {
      "id": "c2",
      "serverId": "ss-1",
      "userId": "u1",
      "userName": "alice",
      "itemId": "i2",
      "itemName": "Inferred Film",
      "lastActivityDate": "2025-05-02T10:00:00Z",
      "completed": true,
      "isInferred": true,
      "rawData": {"Type": "Movie"}
    }
  ]
}"""

class StreamystatsCliTest :
    FunSpec({
        test("handles --help, missing --file, dry-run, and gzipped --include-inferred imports") {
            val dir = Files.createTempDirectory("miru-streamystats-cli-")
            try {
                val outBuf = ByteArrayOutputStream()
                val errBuf = ByteArrayOutputStream()
                val out = PrintStream(outBuf)
                val err = PrintStream(errBuf)

                ImportCli.run(listOf("streamystats", "--help"), out = out, err = err) shouldBe 0
                outBuf.toString() shouldContain "import streamystats --file"

                errBuf.reset()
                ImportCli.run(listOf("streamystats"), out = out, err = err) shouldBe 1
                errBuf.toString() shouldContain "--file"

                val dbPath = dir.resolve("miru.db").toString()
                val gzFile = dir.resolve("backup.json.gz")
                Files.newOutputStream(gzFile).use { raw ->
                    GZIPOutputStream(raw).use { it.write(CLI_SAMPLE_JSON.toByteArray(Charsets.UTF_8)) }
                }
                val env = mapOf("DB_ENGINE" to "sqlite", "DB_SQLITE_PATH" to dbPath)

                outBuf.reset()
                val dryExit =
                    ImportCli.run(
                        args = listOf("streamystats", "--file", gzFile.toString(), "--dry-run"),
                        out = out,
                        err = err,
                        env = env,
                        hocon = null,
                    )
                dryExit shouldBe 0
                outBuf.toString() shouldContain "DRY-RUN complete"
                outBuf.toString() shouldContain "inferredPlaysSkipped:"

                outBuf.reset()
                val realExit =
                    ImportCli.run(
                        args = listOf("streamystats", "--file", gzFile.toString(), "--include-inferred"),
                        out = out,
                        err = err,
                        env = env,
                        hocon = null,
                    )
                realExit shouldBe 0
                val summary = outBuf.toString()
                summary shouldContain "IMPORT complete"
                summary shouldContain "inferredPlaysEmitted:"
                summary shouldContain "retiredMergedUsersCount:"
            } finally {
                dir.toFile().deleteRecursively()
            }
        }
    })
