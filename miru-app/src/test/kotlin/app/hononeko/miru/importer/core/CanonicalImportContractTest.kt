package app.hononeko.miru.importer.core

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.TautulliImporterService
import app.hononeko.miru.importer.TautulliSqliteReader
import app.hononeko.miru.importer.tracearr.TracearrImporterService
import app.hononeko.miru.importer.tracearr.TracearrPublicApiClient
import arrow.core.Either
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.sql.DriverManager

private const val FIXTURE_ROOT = "/fixtures/canonical-import"

class CanonicalImportContractTest :
    FunSpec({
        fun loadFixtureText(name: String): String =
            requireNotNull(CanonicalImportContractTest::class.java.getResourceAsStream("$FIXTURE_ROOT/$name")) {
                "Missing test fixture: $FIXTURE_ROOT/$name"
            }.bufferedReader(Charsets.UTF_8).use { it.readText() }

        fun buildSqliteDbFromSqlFixture(
            targetFile: Path,
            sqlFixtureName: String,
        ): Path {
            val sqlText = loadFixtureText(sqlFixtureName)
            val statements =
                sqlText
                    .lines()
                    .filterNot { it.trimStart().startsWith("--") }
                    .joinToString("\n")
                    .split(';')
                    .map { it.trim() }
                    .filter { it.isNotEmpty() }
            DriverManager.getConnection("jdbc:sqlite:${targetFile.toAbsolutePath()}").use { conn ->
                conn.createStatement().use { stmt ->
                    for (sql in statements) {
                        stmt.execute(sql)
                    }
                }
            }
            return targetFile
        }

        context("Golden-file contract tests") {
            test("Tautulli legacy SQLite schema fixture translates verbatim to expected canonical NDJSON") {
                val tempDir = Files.createTempDirectory("miru-golden-tautulli-legacy-")
                try {
                    val dbFile = buildSqliteDbFromSqlFixture(tempDir.resolve("tautulli-legacy.db"), "tautulli-legacy-schema.sql")
                    val records =
                        TautulliImporterService
                            .translateToCanonical(file = dbFile, exportedAtMs = 1_700_005_000_000L)
                            .shouldBeRight()
                    val actualNdjson = CanonicalImportNdjson.encodeToString(records)
                    val expectedNdjson = loadFixtureText("tautulli-legacy-expected.ndjson")
                    actualNdjson shouldBe expectedNdjson

                    // Decoded NDJSON matches in-memory canonical DTOs verbatim
                    CanonicalImportNdjson.decodeFromString(actualNdjson).shouldBeRight() shouldContainExactly records
                } finally {
                    tempDir.toFile().deleteRecursively()
                }
            }

            test("Tautulli current SQLite schema fixture translates verbatim to expected canonical NDJSON") {
                val tempDir = Files.createTempDirectory("miru-golden-tautulli-current-")
                try {
                    val dbFile = buildSqliteDbFromSqlFixture(tempDir.resolve("tautulli-current.db"), "tautulli-current-schema.sql")
                    val records =
                        TautulliImporterService
                            .translateToCanonical(file = dbFile, exportedAtMs = 1_701_009_999_000L)
                            .shouldBeRight()
                    val actualNdjson = CanonicalImportNdjson.encodeToString(records)
                    val expectedNdjson = loadFixtureText("tautulli-current-expected.ndjson")
                    actualNdjson shouldBe expectedNdjson

                    CanonicalImportNdjson.decodeFromString(actualNdjson).shouldBeRight() shouldContainExactly records
                } finally {
                    tempDir.toFile().deleteRecursively()
                }
            }

            test("Tracearr Public API v2 JSON fixtures translate verbatim to expected canonical NDJSON") {
                val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())
                val serversJson = loadFixtureText("tracearr-v2-servers.json")
                val usersJson = loadFixtureText("tracearr-v2-users.json")
                val historyJson = loadFixtureText("tracearr-v2-history.json")

                val mockEngine =
                    MockEngine { req ->
                        when (req.url.encodedPath) {
                            "/api/v2/public/servers" -> respond(serversJson, HttpStatusCode.OK, jsonHeaders)
                            "/api/v2/public/users" -> respond(usersJson, HttpStatusCode.OK, jsonHeaders)
                            "/api/v2/public/history" -> respond(historyJson, HttpStatusCode.OK, jsonHeaders)
                            else -> respond("""{"error":"not found"}""", HttpStatusCode.NotFound, jsonHeaders)
                        }
                    }

                val client =
                    TracearrPublicApiClient
                        .create(
                            rawBaseUrl = "http://tracearr.local:3000",
                            rawApiToken = "trr_pub_golden",
                            engine = mockEngine,
                            validateSsrfDns = false,
                            minRequestSpacingMs = 0L,
                        ).shouldBeRight()

                client.use { source ->
                    val records =
                        TracearrImporterService
                            .translateServerToCanonical(
                                dataSource = source,
                                tracearrServerId = "srv-plex-1",
                                exportedAtMs = 1_768_099_999_000L,
                            ).shouldBeRight()
                    val actualNdjson = CanonicalImportNdjson.encodeToString(records)
                    val expectedNdjson = loadFixtureText("tracearr-v2-expected.ndjson")
                    actualNdjson shouldBe expectedNdjson

                    CanonicalImportNdjson.decodeFromString(actualNdjson).shouldBeRight() shouldContainExactly records
                }
            }
        }

        context("CanonicalImportNdjson codec and schema validation") {
            test("round-trips plain and gzipped NDJSON streams with auto-detection") {
                val records =
                    listOf(
                        CanonicalImportRecord.Manifest(
                            source = "custom-export",
                            exportedAtMs = 1_700_000_000_000L,
                            sourceVersion = "1.0.0",
                            sourceServerType = "plex",
                        ),
                        CanonicalImportRecord.User(
                            externalUserId = "u-1",
                            username = "alice",
                            friendlyName = "Alice",
                            isAdmin = true,
                            lastSeenAtMs = 1_700_001_000_000L,
                        ),
                        CanonicalImportRecord.Play(
                            sourcePlayId = null,
                            userExternalId = "u-1",
                            media =
                                CanonicalImportMedia(
                                    ratingKey = "rk-1",
                                    mediaType = "movie",
                                    title = "Contact",
                                    year = 1997,
                                    durationMs = 9_000_000L,
                                ),
                            watchedDurationSec = 8_900,
                            startedAtMs = 1_700_000_100_000L,
                            stoppedAtMs = 1_700_009_000_000L,
                        ),
                    )

                val gzipBytes = ByteArrayOutputStream()
                CanonicalImportNdjson.encodeToStream(records.asSequence(), gzipBytes, gzip = true)

                val decodedAuto = mutableListOf<CanonicalImportRecord>()
                val manifest =
                    CanonicalImportNdjson
                        .decodeFromStream(ByteArrayInputStream(gzipBytes.toByteArray()), gzip = null) { rec ->
                            decodedAuto += rec
                            Either.Right(Unit)
                        }.shouldBeRight()

                manifest shouldBe records.first()
                decodedAuto shouldContainExactly records
            }

            test("fails fast on missing manifest, unsupported schemaVersion, blank source, duplicate manifest, and corrupt payloads") {
                CanonicalImportNdjson
                    .decodeFromString("")
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
                    .message shouldContain "empty"

                val userFirst =
                    CanonicalImportNdjson.encodeLine(
                        CanonicalImportRecord.User(externalUserId = "u-1", username = "alice"),
                    )
                CanonicalImportNdjson
                    .decodeFromString("$userFirst\n")
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
                    .message shouldContain "manifest"

                val futureManifest =
                    CanonicalImportNdjson.encodeLine(
                        CanonicalImportRecord.Manifest(schemaVersion = 99, source = "tautulli", exportedAtMs = 1L),
                    )
                CanonicalImportNdjson
                    .decodeFromString("$futureManifest\n")
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
                    .message shouldContain "schemaVersion 99"

                val blankSourceManifest =
                    CanonicalImportNdjson.encodeLine(
                        CanonicalImportRecord.Manifest(source = "   ", exportedAtMs = 1L),
                    )
                CanonicalImportNdjson
                    .decodeFromString("$blankSourceManifest\n")
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()

                val validManifest =
                    CanonicalImportNdjson.encodeLine(
                        CanonicalImportRecord.Manifest(source = "tautulli", exportedAtMs = 1L),
                    )
                CanonicalImportNdjson
                    .decodeFromString("$validManifest\n$validManifest\n")
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
                    .message shouldContain "duplicate 'manifest'"

                CanonicalImportNdjson
                    .decodeFromString("{not-valid-json\n")
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()

                CanonicalImportNdjson
                    .decodeFromStream(ByteArrayInputStream(byteArrayOf(0x1F, 0x8B.toByte(), 0x00)), gzip = true) {
                        Either.Right(Unit)
                    }.shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
            }

            test("CanonicalImportKeyBuilder preserves scoped native keys and derives deterministic fallback hashes") {
                val playWithId =
                    CanonicalImportRecord.Play(
                        sourcePlayId = "42",
                        userExternalId = "u-1",
                        media = CanonicalImportMedia(ratingKey = "rk-1", mediaType = "movie", title = "Heat"),
                        startedAtMs = 1_700_000_000_000L,
                        stoppedAtMs = 1_700_003_600_000L,
                    )
                CanonicalImportKeyBuilder.resolveImportKey("Tautulli", "srv-1", playWithId) shouldBe "tautulli:srv-1:42"

                val idLess = playWithId.copy(sourcePlayId = null)
                val hash1 = CanonicalImportKeyBuilder.resolveImportKey("custom", "srv-1", idLess)
                val hash2 = CanonicalImportKeyBuilder.resolveImportKey("custom", "srv-1", idLess)
                val hashOtherStart =
                    CanonicalImportKeyBuilder.resolveImportKey("custom", "srv-1", idLess.copy(startedAtMs = 1_700_000_001_000L))
                hash1 shouldBe hash2
                hash1 shouldContain "custom:srv-1:hash:"
                (hash1 != hashOtherStart) shouldBe true
            }
        }

        context("Defensive source-reading hardening") {
            test("TautulliSqliteReader uses safe immutable=1 URI on read-only non-WAL snapshots and falls back when -wal exists") {
                val tempDir = Files.createTempDirectory("miru-tautulli-ro-")
                val roDir = Files.createDirectory(tempDir.resolve("read only dir"))
                val dbFile = buildSqliteDbFromSqlFixture(roDir.resolve("tautulli snapshot.db"), "tautulli-legacy-schema.sql")
                try {
                    TautulliSqliteReader.hasCompanionJournalFiles(dbFile) shouldBe false
                    TautulliSqliteReader.buildJdbcUrl(dbFile, immutable = true) shouldContain "immutable=1"

                    // Make directory read-only so SQLite cannot create -wal or -shm files
                    Files.setPosixFilePermissions(roDir, PosixFilePermissions.fromString("r-xr-xr-x"))
                    TautulliSqliteReader.open(dbFile).shouldBeRight().use { session ->
                        val (users, malformed) = session.readUsers(mutableListOf()).shouldBeRight()
                        malformed shouldBe 0
                        users shouldHaveSize 2
                    }

                    // Restore permissions and create a WAL-mode DB with active -wal sidecar
                    Files.setPosixFilePermissions(roDir, PosixFilePermissions.fromString("rwxr-xr-x"))
                    val walDb = buildSqliteDbFromSqlFixture(roDir.resolve("live-wal.db"), "tautulli-legacy-schema.sql")
                    DriverManager.getConnection("jdbc:sqlite:${walDb.toAbsolutePath()}").use { conn ->
                        conn.createStatement().use { stmt ->
                            stmt.execute("PRAGMA journal_mode = WAL")
                            stmt.execute("PRAGMA wal_autocheckpoint = 0")
                            stmt.execute("INSERT INTO users (user_id, username) VALUES (303, 'wal_user')")
                        }
                        // While writer connection is open in WAL mode, -wal sidecar exists
                        TautulliSqliteReader.hasCompanionJournalFiles(walDb) shouldBe true
                        TautulliSqliteReader.buildJdbcUrl(walDb, immutable = false) shouldBe
                            "jdbc:sqlite:${walDb.toAbsolutePath()}"
                        TautulliSqliteReader.open(walDb).shouldBeRight().use { session ->
                            val (users, _) = session.readUsers(mutableListOf()).shouldBeRight()
                            users.map { it.username } shouldContainExactly listOf("alice", "ghost_without_plays", "wal_user")
                        }
                    }
                } finally {
                    runCatching { Files.setPosixFilePermissions(roDir, PosixFilePermissions.fromString("rwxr-xr-x")) }
                        .fold(onSuccess = {}, onFailure = {})
                    tempDir.toFile().deleteRecursively()
                }
            }

            test("TracearrPublicApiClient validates Public API v2 envelope contract and tracearr_version compatibility") {
                val jsonHeaders = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString())

                suspend fun inspectPayload(body: String): Either<MiruError, *> {
                    val client =
                        TracearrPublicApiClient
                            .create(
                                rawBaseUrl = "http://tracearr.local:3000",
                                rawApiToken = "trr_pub_check",
                                engine = MockEngine { respond(body, HttpStatusCode.OK, jsonHeaders) },
                                validateSsrfDns = false,
                                minRequestSpacingMs = 0L,
                            ).shouldBeRight()
                    return client.use { it.inspect() }
                }

                // Missing 'data' array fails clearly instead of silently returning 0 servers
                inspectPayload("""{"status":"ok"}""")
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
                    .message shouldContain "missing 'data' array"

                // Non-object root JSON fails clearly
                inspectPayload("""[]""")
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
                    .message shouldContain "JSON object envelope"

                // Pre-1.0 Tracearr version fails fast
                inspectPayload("""{"tracearr_version":"0.9.4","data":[]}""")
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.ValidationError>()
                    .message shouldContain "incompatible with Public API v2"

                // Future major version and non-SemVer versions proceed with tolerant decoding
                inspectPayload("""{"tracearr_version":"3.1.0","data":[],"extra":true}""").shouldBeRight()
                inspectPayload("""{"tracearr_version":"nightly-dev","data":[]}""").shouldBeRight()
            }
        }
    })
