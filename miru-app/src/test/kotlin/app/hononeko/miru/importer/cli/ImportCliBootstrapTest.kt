package app.hononeko.miru.importer.cli

import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.MiruFeature
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.DatabaseFactory
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files

private fun captureStream(): Pair<ByteArrayOutputStream, PrintStream> {
    val baos = ByteArrayOutputStream()
    return baos to PrintStream(baos, true, StandardCharsets.UTF_8)
}

class ImportCliBootstrapTest :
    FunSpec({
        test("withDatabase bootstraps config, MediaFeaturePolicy, SQLite DB, import port, and tears down cleanly") {
            val dir = Files.createTempDirectory("miru-cli-bootstrap-test-")
            val dbPath = dir.resolve("miru.db").toString()
            val (errBuf, err) = captureStream()

            try {
                val exitCode =
                    ImportCliBootstrap.withDatabase(
                        env =
                            mapOf(
                                "DB_ENGINE" to "sqlite",
                                "SQLITE_PATH" to dbPath,
                                "WATCHED_THRESHOLD_PERCENT" to "90",
                                "ENABLE_MUSIC" to "true",
                            ),
                        hocon = null,
                        err = err,
                    ) { ctx ->
                        ctx.config.session.watchedThresholdPercent shouldBe 90
                        ctx.featurePolicy.enabledFeatures shouldBe setOf(MiruFeature.MUSIC)
                        val port = ctx.createImportPort(includeAuthAccounts = true)
                        runBlocking { port.listTargetServers() }.shouldBeRight() shouldBe emptyList()
                        0
                    }

                exitCode shouldBe 0
                errBuf.toString(StandardCharsets.UTF_8) shouldBe ""

                // Direct factory test for createCanonicalHistoryImportPort
                DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight().use { handle ->
                    val directPort = createCanonicalHistoryImportPort(handle, includeAuthAccounts = true)
                    directPort.listTargetServers().shouldBeRight() shouldBe emptyList()
                }

                // loadMediaFeatures = false bypasses feature flag parsing
                val noFeaturesCode =
                    ImportCliBootstrap.withDatabase(
                        env = mapOf("SQLITE_PATH" to dbPath, "ENABLE_MUSIC" to "not-a-bool"),
                        hocon = null,
                        err = err,
                        loadMediaFeatures = false,
                    ) { ctx ->
                        ctx.featurePolicy shouldBe MediaFeaturePolicy.NONE
                        0
                    }
                noFeaturesCode shouldBe 0
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("withDatabase reports config, feature-flag, and database initialization failures cleanly") {
            // 1. Invalid DB/session config
            val (cfgErrBuf, cfgErr) = captureStream()
            ImportCliBootstrap.withDatabase(
                env = mapOf("WATCHED_THRESHOLD_PERCENT" to "999"),
                hocon = null,
                err = cfgErr,
            ) { 0 } shouldBe 1
            val cfgText = cfgErrBuf.toString(StandardCharsets.UTF_8)
            cfgText shouldContain "Configuration error:"
            cfgText shouldContain "WATCHED_THRESHOLD_PERCENT"

            // 2. Invalid media feature flag
            val (featErrBuf, featErr) = captureStream()
            ImportCliBootstrap.withDatabase(
                env = mapOf("ENABLE_MUSIC" to "sometimes"),
                hocon = null,
                err = featErr,
            ) { 0 } shouldBe 1
            val featText = featErrBuf.toString(StandardCharsets.UTF_8)
            featText shouldContain "Configuration error:"
            featText shouldContain "ENABLE_MUSIC"

            // 3. Database initialization failure (directory path used as SQLite file)
            val dir = Files.createTempDirectory("miru-cli-db-fail-")
            try {
                val (dbErrBuf, dbErr) = captureStream()
                ImportCliBootstrap.withDatabase(
                    env = mapOf("DB_ENGINE" to "sqlite", "SQLITE_PATH" to dir.toString()),
                    hocon = null,
                    err = dbErr,
                ) { 0 } shouldBe 1
                dbErrBuf.toString(StandardCharsets.UTF_8) shouldContain "Database initialization failed:"
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("CliArgScanner and ImportCliBootstrap helpers parse flags, timestamps, ranges, and format output") {
            val usage = "Usage: import demo --file <path>"
            val (errBuf, err) = captureStream()
            val scanner =
                CliArgScanner(
                    args = listOf("--dry-run", "-f", "/tmp/a.db", "--server=srv-1", "--limit=25", "--help"),
                    usage = usage,
                    err = err,
                )

            var dryRun = false
            var file: String? = null
            var server: String? = null
            var limit: Int? = null
            var sawHelp = false

            while (scanner.hasNext()) {
                val arg = scanner.peek()
                when {
                    scanner.isHelpFlag(arg) -> {
                        sawHelp = true
                        break
                    }
                    scanner.consumeFlag("--dry-run") { dryRun = true } -> Unit
                    scanner.consumeValue("--file", shortFlag = "-f") { file = it } -> Unit
                    scanner.consumeValue("--server") { server = it } -> Unit
                    scanner.consumeParsedValue("--limit") { raw ->
                        ImportCliBootstrap.parseIntInRange(raw, "--limit", 1..100, err)?.also { limit = it } != null
                    } -> Unit
                    else -> scanner.failUnknownOption(arg)
                }
            }

            scanner.failed shouldBe false
            dryRun shouldBe true
            file shouldBe "/tmp/a.db"
            server shouldBe "srv-1"
            limit shouldBe 25
            sawHelp shouldBe true
            errBuf.toString(StandardCharsets.UTF_8) shouldBe ""

            // Missing next value, blank inline value, failed parser, and unknown option
            val (missingBuf, missingErr) = captureStream()
            val s1 = CliArgScanner(listOf("--file"), usage, missingErr)
            s1.consumeValue("--file", valueDescription = "a file path") {} shouldBe true
            s1.failed shouldBe true
            missingBuf.toString(StandardCharsets.UTF_8) shouldContain "requires a file path"

            val (blankBuf, blankErr) = captureStream()
            val s2 = CliArgScanner(listOf("--file=   "), usage, blankErr)
            s2.consumeValue("--file") {} shouldBe true
            s2.failed shouldBe true
            blankBuf.toString(StandardCharsets.UTF_8) shouldContain "must not be blank"

            val (blankNextBuf, blankNextErr) = captureStream()
            val s2b = CliArgScanner(listOf("--file", "   "), usage, blankNextErr)
            s2b.consumeValue("--file") {} shouldBe true
            s2b.failed shouldBe true
            blankNextBuf.toString(StandardCharsets.UTF_8) shouldContain "must not be blank"

            val (unknownBuf, unknownErr) = captureStream()
            val s3 = CliArgScanner(listOf("--bogus"), usage, unknownErr)
            s3.failUnknownOption().shouldBeNull()
            s3.failed shouldBe true
            unknownBuf.toString(StandardCharsets.UTF_8) shouldContain "Unknown option '--bogus'"
            unknownBuf.toString(StandardCharsets.UTF_8) shouldContain usage

            // Timestamp & int range parsers
            val (parseBuf, parseErr) = captureStream()
            ImportCliBootstrap.parseTimestampOption("2025-01-01T00:00:00Z", "--since", parseErr) shouldBe 1_735_689_600_000L
            ImportCliBootstrap.parseTimestampOption("1700000000000", "--since", parseErr, allowEpochMs = true) shouldBe 1_700_000_000_000L
            ImportCliBootstrap.parseTimestampOption("1700000000000", "--since", parseErr, allowEpochMs = false).shouldBeNull()
            ImportCliBootstrap.parseTimestampOption("not-a-date", "--since", parseErr, allowEpochMs = true).shouldBeNull()
            ImportCliBootstrap.parseIntInRange("0", "--limit", 1..10, parseErr).shouldBeNull()
            ImportCliBootstrap.parseIntInRange("abc", "--limit", 1..10, parseErr).shouldBeNull()
            parseBuf.toString(StandardCharsets.UTF_8) shouldContain "Invalid --since"
            parseBuf.toString(StandardCharsets.UTF_8) shouldContain "Invalid --limit"

            // Formatting & failure helpers
            val (outBuf, out) = captureStream()
            ImportCliBootstrap.printAlignedFields(out, listOf("imported:" to 42, "skipped:" to 3), labelWidth = 12)
            ImportCliBootstrap.printWarnings(emptyList(), out)
            ImportCliBootstrap.printWarnings(listOf("warn one"), out)
            val formatted = outBuf.toString(StandardCharsets.UTF_8)
            formatted shouldContain "  imported:   42"
            formatted shouldContain "  warnings (1):"
            formatted shouldContain "    - warn one"

            val (failBuf, failErr) = captureStream()
            ImportCliBootstrap.failOperation("Import failed", MiruError.Conflict("busy"), failErr) shouldBe 1
            failBuf.toString(StandardCharsets.UTF_8) shouldContain "Import failed: busy"
        }
    })
