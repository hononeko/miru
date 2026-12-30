package app.hononeko.miru.importer.playbackreporting

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.port.PlaybackReportingFormat
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager
import java.util.zip.GZIPOutputStream

private fun createPlaybackActivityDb(
    dir: Path,
    fileName: String = "playback_reporting.db",
    sqlSetup: (java.sql.Statement) -> Unit,
): Path {
    val dbFile = dir.resolve(fileName)
    DriverManager.getConnection("jdbc:sqlite:${dbFile.toAbsolutePath()}").use { conn ->
        conn.createStatement().use(sqlSetup)
    }
    return dbFile
}

private fun gzipBytes(bytes: ByteArray): ByteArray =
    ByteArrayOutputStream().use { out ->
        GZIPOutputStream(out).use { it.write(bytes) }
        out.toByteArray()
    }

class PlaybackReportingFormatAndReadersTest :
    FunSpec({
        test("PlaybackReportingFormatDetector sniffs SQLite, UTF-8 TSV, gzip, and rejects invalid inputs") {
            val dir = Files.createTempDirectory("miru-pr-detect-")
            try {
                val sqlite =
                    createPlaybackActivityDb(dir) { stmt ->
                        stmt.executeUpdate(
                            "CREATE TABLE PlaybackActivity (DateCreated DATETIME NOT NULL, UserId TEXT, ItemId TEXT, " +
                                "ItemType TEXT, ItemName TEXT, PlaybackMethod TEXT, ClientName TEXT, DeviceName TEXT, PlayDuration INT)",
                        )
                    }
                PlaybackReportingFormatDetector.detect(sqlite).shouldBeRight() shouldBe PlaybackReportingFormat.SQLITE
                PlaybackReportingFormatDetector.hasSqliteMagicHeader(sqlite) shouldBe true
                PlaybackReportingFormatDetector.isGzipFile(sqlite) shouldBe false

                val tsv = dir.resolve("backup.tsv")
                Files.writeString(
                    tsv,
                    "\uFEFF" +
                        listOf("2025-01-15 20:00:00", "u1", "i1", "Movie", "Dune", "DirectPlay", "Jellyfin Web", "Chrome", "3600")
                            .joinToString("\t") +
                        "\n",
                )
                PlaybackReportingFormatDetector.detect(tsv).shouldBeRight() shouldBe PlaybackReportingFormat.TSV

                val gz = dir.resolve("backup.tsv.gz")
                Files.write(gz, gzipBytes(Files.readAllBytes(tsv)))
                PlaybackReportingFormatDetector.isGzipFile(gz) shouldBe true
                val decompressed = dir.resolve("out.tsv")
                PlaybackReportingFormatDetector.decompressGzipFile(gz, decompressed, maxUncompressedBytes = 10_000L).shouldBeRight()
                PlaybackReportingFormatDetector.decompressGzipFile(
                    gz,
                    dir.resolve("too-small.tsv"),
                    maxUncompressedBytes = 10L,
                ).shouldBeLeft().shouldBeInstanceOf<MiruError.PayloadTooLarge>()

                val corruptGz = dir.resolve("corrupt.gz")
                Files.write(corruptGz, byteArrayOf(0x1f, 0x8b.toByte(), 0x08, 0x00, 0x01, 0x02))
                PlaybackReportingFormatDetector
                    .decompressGzipFile(corruptGz, dir.resolve("corrupt.out"), maxUncompressedBytes = 10_000L)
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()

                val empty = dir.resolve("empty.tsv")
                Files.write(empty, ByteArray(0))
                PlaybackReportingFormatDetector.detect(empty).shouldBeLeft()

                val binary = dir.resolve("junk.bin")
                Files.write(binary, byteArrayOf(0x01, 0x00, 0x02, 0x03))
                PlaybackReportingFormatDetector.detect(binary).shouldBeLeft()

                val plainText = dir.resolve("notes.txt")
                Files.writeString(plainText, "hello world without tabs\n")
                PlaybackReportingFormatDetector.detect(plainText).shouldBeLeft()

                val invalidUtf8 = dir.resolve("bad-utf8.tsv")
                Files.write(invalidUtf8, byteArrayOf(0x41, 0x09, 0xFF.toByte(), 0xFE.toByte()))
                PlaybackReportingFormatDetector.detect(invalidUtf8).shouldBeLeft()
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("PlaybackReportingSqliteReader enforces schema checks, rejects virtual tables, and bounds text fields") {
            val dir = Files.createTempDirectory("miru-pr-sqlite-")
            try {
                val longName = "X".repeat(5_000)
                val validDb =
                    createPlaybackActivityDb(dir) { stmt ->
                        stmt.executeUpdate(
                            "CREATE TABLE PlaybackActivity (DateCreated DATETIME NOT NULL, UserId TEXT, ItemId TEXT, " +
                                "ItemType TEXT, ItemName TEXT, PlaybackMethod TEXT, ClientName TEXT, DeviceName TEXT, PlayDuration INT)",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO PlaybackActivity VALUES ('2025-01-15 20:00:00', 'u-1', 'i-1', 'Movie', " +
                                "'$longName', 'DirectPlay', 'Jellyfin Web', 'Firefox', 1800)",
                        )
                    }
                PlaybackReportingSqliteReader.hasCompanionJournalFiles(validDb) shouldBe false
                PlaybackReportingSqliteReader.buildJdbcUrl(validDb, immutable = true) shouldContain "immutable=1"
                PlaybackReportingSqliteReader.buildJdbcUrl(validDb, immutable = false).contains("immutable=1") shouldBe false

                val rows = mutableListOf<PlaybackReportingRow>()
                val warnings = mutableListOf<String>()
                PlaybackReportingSqliteReader.open(validDb).shouldBeRight().use { session ->
                    val summary =
                        session.streamRows(warnings) { row ->
                            rows += row
                            Either.Right(Unit)
                        }.shouldBeRight()
                    summary.rowsRead shouldBe 1
                    summary.malformedRows shouldBe 0
                }
                rows shouldHaveSize 1
                rows.single().itemName?.length shouldBe MAX_PLAYBACK_REPORTING_FIELD_LENGTH
                rows.single().playDurationSec shouldBe 1800L

                val missingTableDb =
                    createPlaybackActivityDb(dir, "missing-table.db") { stmt ->
                        stmt.executeUpdate("CREATE TABLE OtherTable (id INT)")
                    }
                PlaybackReportingSqliteReader.open(missingTableDb).shouldBeLeft().message shouldContain "PlaybackActivity"

                val missingColDb =
                    createPlaybackActivityDb(dir, "missing-col.db") { stmt ->
                        stmt.executeUpdate("CREATE TABLE PlaybackActivity (DateCreated DATETIME NOT NULL, UserId TEXT)")
                    }
                PlaybackReportingSqliteReader.open(missingColDb).shouldBeLeft().message shouldContain "Missing required column"

                val virtualTableDb =
                    createPlaybackActivityDb(dir, "virtual.db") { stmt ->
                        stmt.executeUpdate(
                            "CREATE TABLE PlaybackActivity (DateCreated DATETIME NOT NULL, UserId TEXT, ItemId TEXT, " +
                                "ItemType TEXT, ItemName TEXT, PlayDuration INT)",
                        )
                        stmt.executeUpdate("CREATE VIRTUAL TABLE evil_fts USING fts5(content)")
                    }
                PlaybackReportingSqliteReader.open(virtualTableDb).shouldBeLeft().message shouldContain "virtual table"

                val badDurationDb =
                    createPlaybackActivityDb(dir, "bad-duration.db") { stmt ->
                        stmt.executeUpdate(
                            "CREATE TABLE PlaybackActivity (DateCreated DATETIME NOT NULL, UserId TEXT, ItemId TEXT, " +
                                "ItemType TEXT, ItemName TEXT, PlayDuration TEXT)",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO PlaybackActivity VALUES ('2025-01-15 20:00:00', 'u-1', 'i-1', 'Movie', 'Dune', 'abc')",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO PlaybackActivity VALUES ('2025-01-15 21:00:00', 'u-1', 'i-2', 'Movie', 'Heat', '1200')",
                        )
                    }
                val badRows = mutableListOf<PlaybackReportingRow>()
                val badWarnings = mutableListOf<String>()
                PlaybackReportingSqliteReader.open(badDurationDb).shouldBeRight().use { session ->
                    val summary =
                        session.streamRows(badWarnings) { row ->
                            badRows += row
                            Either.Right(Unit)
                        }.shouldBeRight()
                    summary.rowsRead shouldBe 2
                    summary.malformedRows shouldBe 1
                }
                badRows shouldHaveSize 1
                badRows.single().playDurationSec shouldBe 1200L
                badWarnings.single() shouldContain "PlayDuration"
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("PlaybackReportingTsvReader streams headerless TSV, skips optional header/blanks, and guards malformed and oversized lines") {
            val dir = Files.createTempDirectory("miru-pr-tsv-")
            try {
                val tsv = dir.resolve("PlaybackReportingBackup-2025.tsv")
                val oversized =
                    listOf("2025-01-15 20:00:00", "u1", "i1", "Movie", "A".repeat(MAX_PLAYBACK_REPORTING_TSV_LINE_LENGTH + 100))
                        .joinToString("\t")
                Files.writeString(
                    tsv,
                    listOf(
                        "\uFEFF" +
                            listOf(
                                "DateCreated",
                                "UserId",
                                "ItemId",
                                "ItemType",
                                "ItemName",
                                "PlaybackMethod",
                                "ClientName",
                                "DeviceName",
                                "PlayDuration",
                            ).joinToString("\t"),
                        "",
                        listOf("2025-01-15 20:00:00", "u-1", "i-1", "Movie", "Dune", "DirectPlay", "Jellyfin Web", "Chrome", "3600")
                            .joinToString("\t"),
                        listOf("bad", "line", "only", "four").joinToString("\t"),
                        listOf("2025-01-15 21:00:00", "u-1", "i-2", "Movie", "Heat", "DirectPlay", "Jellyfin Web", "Chrome", "not-a-number")
                            .joinToString("\t"),
                        oversized,
                        listOf(
                            "2025-01-15 22:00:00",
                            "u-2",
                            "i-3",
                            "Episode",
                            "Andor - s01e02 - That Would Be Me",
                            "Transcode (v:h264 a:aac)",
                            "Infuse",
                            "iPad",
                            "1500",
                        ).joinToString("\t"),
                    ).joinToString("\r\n"),
                )

                val rows = mutableListOf<PlaybackReportingRow>()
                val warnings = mutableListOf<String>()
                PlaybackReportingTsvReader.open(tsv).shouldBeRight().use { session ->
                    val summary =
                        session.streamRows(warnings) { row ->
                            rows += row
                            Either.Right(Unit)
                        }.shouldBeRight()
                    summary.rowsRead shouldBe 5
                    summary.malformedRows shouldBe 3
                }
                rows shouldHaveSize 2
                rows[0].itemName shouldBe "Dune"
                rows[1].playbackMethod shouldBe "Transcode (v:h264 a:aac)"
                warnings shouldHaveSize 3

                val runaway = dir.resolve("runaway.tsv")
                val hardCapChars = (MAX_PLAYBACK_REPORTING_TSV_LINE_LENGTH * 4) + 10
                Files.writeString(
                    runaway,
                    listOf("2025-01-15 20:00:00", "u1", "i1", "Movie", "A".repeat(hardCapChars)).joinToString("\t"),
                )
                PlaybackReportingTsvReader.open(runaway).shouldBeRight().use { session ->
                    val err =
                        session
                            .streamRows(mutableListOf()) { Either.Right(Unit) }
                            .shouldBeLeft()
                            .shouldBeInstanceOf<MiruError.ValidationError>()
                    err.message shouldContain "maximum allowed length"
                }
            } finally {
                dir.toFile().deleteRecursively()
            }
        }
    })
