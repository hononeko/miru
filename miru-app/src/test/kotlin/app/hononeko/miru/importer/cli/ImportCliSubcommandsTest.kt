package app.hononeko.miru.importer.cli

import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.tracearr.TracearrDataSource
import app.hononeko.miru.importer.tracearr.TracearrDataSourceFactory
import app.hononeko.miru.importer.tracearr.TracearrHistoryUserRef
import app.hononeko.miru.importer.tracearr.TracearrInspectSnapshot
import app.hononeko.miru.importer.tracearr.TracearrSourceHistoryRow
import app.hononeko.miru.importer.tracearr.TracearrSourceServer
import app.hononeko.miru.importer.tracearr.TracearrSourceUserIdentity
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.exposed.ExposedHistoryReadRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.MediaServerRecord
import arrow.core.Either
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager

private fun createSampleTautulliCliFixture(path: Path): Path {
    DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}").use { conn ->
        conn.createStatement().use { stmt ->
            stmt.executeUpdate(
                "CREATE TABLE users (user_id INTEGER PRIMARY KEY, username TEXT, friendly_name TEXT, " +
                    "email TEXT, thumb TEXT, is_admin INTEGER)",
            )
            stmt.executeUpdate(
                "CREATE TABLE session_history (id INTEGER PRIMARY KEY, reference_id INTEGER, started INTEGER, " +
                    "stopped INTEGER, rating_key TEXT, user_id INTEGER, user TEXT, ip_address TEXT, " +
                    "paused_counter INTEGER, player TEXT, product TEXT, platform TEXT, machine_id TEXT, " +
                    "location TEXT, media_type TEXT, view_offset INTEGER, section_id TEXT)",
            )
            stmt.executeUpdate(
                "CREATE TABLE session_history_metadata (id INTEGER PRIMARY KEY, rating_key TEXT, title TEXT, " +
                    "full_title TEXT, parent_title TEXT, grandparent_title TEXT, parent_media_index INTEGER, " +
                    "media_index INTEGER, year INTEGER, thumb TEXT, duration INTEGER)",
            )
            stmt.executeUpdate(
                "CREATE TABLE session_history_media_info (id INTEGER PRIMARY KEY, transcode_decision TEXT)",
            )
            stmt.executeUpdate("INSERT INTO users VALUES (101, 'alice', 'Alice K', 'alice@example.com', '/thumb/alice', 1)")
            stmt.executeUpdate("INSERT INTO users VALUES (102, 'bob', NULL, NULL, NULL, 0)")
            stmt.executeUpdate(
                "INSERT INTO session_history VALUES (1, 500, 1700000000, 1700000600, 'rk-ep1', 101, 'alice', " +
                    "'10.0.0.10', 30, 'Living Room TV', 'Plex for Apple TV', 'tvOS', 'atv-1', 'LAN', 'episode', 400000, '2')",
            )
            stmt.executeUpdate(
                "INSERT INTO session_history VALUES (2, 500, 1700000700, 1700001800, 'rk-ep1', 101, 'alice', " +
                    "'10.0.0.10', 20, 'Living Room TV', 'Plex for Apple TV', 'tvOS', 'atv-1', 'LAN', 'episode', 1350000, '2')",
            )
            stmt.executeUpdate(
                "INSERT INTO session_history VALUES (3, NULL, 1700005000, 1700006800, 'rk-mov1', 205, 'charlie', " +
                    "'203.0.113.5', 0, 'Chrome', 'Plex Web', 'Web', 'web-1', 'WAN', 'movie', 1750000, '1')",
            )
            stmt.executeUpdate(
                "INSERT INTO session_history VALUES (4, 600, 1700008000, 0, 'rk-mov2', 102, 'bob', " +
                    "'10.0.0.11', 0, 'Shield', 'Plex for Android', 'Android', 'shield-1', 'LAN', 'movie', 500000, '1')",
            )
            stmt.executeUpdate(
                "INSERT INTO session_history_metadata VALUES " +
                    "(1, 'rk-ep1', 'Pilot', 'Show - Pilot', 'Season 1', 'Frieren', 1, 1, 2023, '/thumb/ep1', 1500000), " +
                    "(2, 'rk-ep1', 'Pilot', 'Show - Pilot', 'Season 1', 'Frieren', 1, 1, 2023, '/thumb/ep1', 1500000), " +
                    "(3, 'rk-mov1', NULL, 'Spirited Away', NULL, NULL, NULL, NULL, 2001, '/thumb/mov1', 2000000), " +
                    "(4, 'rk-mov2', 'Akira', 'Akira', NULL, NULL, NULL, NULL, 1988, NULL, 2000000)",
            )
            stmt.executeUpdate(
                "INSERT INTO session_history_media_info VALUES (1, 'direct play'), (2, 'transcode'), (3, 'copy'), (4, 'direct play')",
            )
        }
    }
    return path
}

class ImportCliSubcommandsTest :
    FunSpec({
        test("TautulliCli runs dry-run and real import without PLEX_TOKEN and rejects invalid args") {
            val dir = Files.createTempDirectory("miru-cli-test-")
            try {
                val targetDbPath = dir.resolve("miru-cli.db").toString()
                val sourceDb = createSampleTautulliCliFixture(dir.resolve("tautulli.db"))
                val cliEnv = mapOf("DB_ENGINE" to "sqlite", "SQLITE_PATH" to targetDbPath)

                val dryOut = ByteArrayOutputStream()
                val dryErr = ByteArrayOutputStream()
                val dryCode =
                    TautulliCli.run(
                        args = listOf("tautulli", "--file", sourceDb.toString(), "--dry-run"),
                        out = PrintStream(dryOut, true, StandardCharsets.UTF_8),
                        err = PrintStream(dryErr, true, StandardCharsets.UTF_8),
                        env = cliEnv,
                        hocon = null,
                    )
                dryCode shouldBe 0
                dryOut.toString(StandardCharsets.UTF_8) shouldContain "Tautulli DRY-RUN complete"

                DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(targetDbPath)).shouldBeRight().use { handle ->
                    ExposedMediaServerRepository(handle)
                        .upsert(
                            MediaServerRecord(
                                id = "srv-cli",
                                name = "CLI Plex",
                                serverType = "plex",
                                machineId = "mach-cli",
                                baseUrl = "http://plex.local:32400",
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()
                }

                val realOut = ByteArrayOutputStream()
                val realErr = ByteArrayOutputStream()
                val realCode =
                    TautulliCli.run(
                        args = listOf("tautulli", "-f", sourceDb.toString(), "--server-id=srv-cli"),
                        out = PrintStream(realOut, true, StandardCharsets.UTF_8),
                        err = PrintStream(realErr, true, StandardCharsets.UTF_8),
                        env = cliEnv,
                        hocon = null,
                    )
                realCode shouldBe 0
                val realText = realOut.toString(StandardCharsets.UTF_8)
                realText shouldContain "serverId:                srv-cli"
                realText shouldContain "historyImported:         3"

                DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(targetDbPath)).shouldBeRight().use { handle ->
                    ExposedPlaybackHistoryRepository(handle)
                        .query(HistoryFilter(serverId = "srv-cli"))
                        .shouldBeRight()
                        .totalCount shouldBe 3L
                }

                val badOut = ByteArrayOutputStream()
                val badErr = ByteArrayOutputStream()
                TautulliCli.run(
                    args = listOf("tautulli", "--unknown-flag"),
                    out = PrintStream(badOut, true, StandardCharsets.UTF_8),
                    err = PrintStream(badErr, true, StandardCharsets.UTF_8),
                    env = cliEnv,
                    hocon = null,
                ) shouldBe 1
                badErr.toString(StandardCharsets.UTF_8) shouldContain "Unknown option"

                TautulliCli.run(
                    args = listOf("other"),
                    out = PrintStream(badOut, true, StandardCharsets.UTF_8),
                    err = PrintStream(badErr, true, StandardCharsets.UTF_8),
                    env = cliEnv,
                    hocon = null,
                ) shouldBe 1

                val missingFileErr = ByteArrayOutputStream()
                TautulliCli.run(
                    args = listOf("tautulli"),
                    out = PrintStream(badOut, true, StandardCharsets.UTF_8),
                    err = PrintStream(missingFileErr, true, StandardCharsets.UTF_8),
                    env = cliEnv,
                    hocon = null,
                ) shouldBe 1
                missingFileErr.toString(StandardCharsets.UTF_8).shouldNotBeNull()
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("TracearrCli honors ENABLE_MUSIC env var via central MiruCanonicalHistoryImportPort gating") {
            val dir = Files.createTempDirectory("miru-tracearr-cli-gating-")
            val dbPath = dir.resolve("miru.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            val now = 1_765_000_000_000L
            ExposedMediaServerRepository(handle)
                .upsert(
                    MediaServerRecord(
                        id = "miru-plex-1",
                        name = "Main Plex",
                        serverType = "plex",
                        machineId = "mach-cli",
                        baseUrl = "http://plex:32400",
                        createdAtMs = now,
                        updatedAtMs = now,
                    ),
                ).shouldBeRight()
            handle.close()

            val dataSourceFactory =
                TracearrDataSourceFactory { _, _ ->
                    Either.Right(
                        object : TracearrDataSource {
                            override suspend fun inspect() =
                                TracearrInspectSnapshot(
                                    tracearrVersion = "1.4.0",
                                    servers = listOf(TracearrSourceServer("tsrv-1", "Main Plex", "plex", historical = false)),
                                ).right()

                            override suspend fun fetchUsers(onRateLimitWait: (Long) -> Unit) =
                                emptyList<TracearrSourceUserIdentity>().right()

                            override suspend fun streamHistory(
                                tracearrServerId: String,
                                sinceMs: Long?,
                                onRateLimitWait: (Long) -> Unit,
                                onRow: suspend (TracearrSourceHistoryRow) -> Either<MiruError, Unit>,
                            ): Either<MiruError, Unit> {
                                onRow(
                                    TracearrSourceHistoryRow(
                                        id = "tr-movie",
                                        referenceId = "tr-movie",
                                        state = "stopped",
                                        mediaType = "movie",
                                        mediaTitle = "Arrival",
                                        ratingKey = "101",
                                        startedAt = "2025-07-01T20:00:00Z",
                                        stoppedAt = "2025-07-01T21:56:00Z",
                                        watched = true,
                                        user = TracearrHistoryUserRef(serverUserId = "su-1", username = "louise"),
                                    ),
                                ).shouldBeRight()
                                onRow(
                                    TracearrSourceHistoryRow(
                                        id = "tr-track",
                                        referenceId = "tr-track",
                                        state = "stopped",
                                        mediaType = "track",
                                        mediaTitle = "On the Nature of Daylight",
                                        ratingKey = "202",
                                        startedAt = "2025-07-01T22:00:00Z",
                                        stoppedAt = "2025-07-01T22:06:00Z",
                                        watched = true,
                                        user = TracearrHistoryUserRef(serverUserId = "su-1", username = "louise"),
                                    ),
                                ).shouldBeRight()
                                return Unit.right()
                            }
                        },
                    )
                }

            try {
                val baseEnv = mapOf("DB_ENGINE" to "sqlite", "SQLITE_PATH" to dbPath, "TRACEARR_API_TOKEN" to "trr_pub_cli")

                val out1 = ByteArrayOutputStream()
                val err1 = ByteArrayOutputStream()
                val code1 =
                    TracearrCli.run(
                        args = listOf("--url", "http://tracearr:3000", "--map", "tsrv-1=miru-plex-1"),
                        out = PrintStream(out1),
                        err = PrintStream(err1),
                        env = baseEnv,
                        hocon = null,
                        dataSourceFactory = dataSourceFactory,
                    )
                code1 shouldBe 0
                DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight().use { h ->
                    ExposedHistoryReadRepository(h)
                        .query(HistoryFilter(serverId = "miru-plex-1"))
                        .shouldBeRight()
                        .items
                        .map { it.media.mediaType } shouldBe listOf("movie")
                }

                val out2 = ByteArrayOutputStream()
                val err2 = ByteArrayOutputStream()
                val code2 =
                    TracearrCli.run(
                        args = listOf("--url", "http://tracearr:3000", "--map", "tsrv-1=miru-plex-1"),
                        out = PrintStream(out2),
                        err = PrintStream(err2),
                        env = baseEnv + ("ENABLE_MUSIC" to "true"),
                        hocon = null,
                        dataSourceFactory = dataSourceFactory,
                    )
                code2 shouldBe 0
                DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight().use { h ->
                    ExposedHistoryReadRepository(h)
                        .query(HistoryFilter(serverId = "miru-plex-1"))
                        .shouldBeRight()
                        .items
                        .map { it.media.mediaType } shouldContainExactlyInAnyOrder listOf("movie", "track")
                }
            } finally {
                dir.toFile().deleteRecursively()
            }
        }
    })
