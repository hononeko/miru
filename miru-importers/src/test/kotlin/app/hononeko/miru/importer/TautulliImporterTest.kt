package app.hononeko.miru.importer

import app.hononeko.miru.adapter.MediaFeaturePolicy
import app.hononeko.miru.config.AppConfigLoader
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.importer.core.MiruCanonicalHistoryImportPort
import app.hononeko.miru.importer.port.TautulliImportOptions
import app.hononeko.miru.importer.port.TautulliImportPhase
import app.hononeko.miru.importer.port.TautulliImportProgress
import app.hononeko.miru.persistence.DatabaseFactory
import app.hononeko.miru.persistence.DatabaseHandle
import app.hononeko.miru.persistence.model.AuthAccountRecord
import app.hononeko.miru.persistence.model.DisplayNameMutation
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import java.nio.file.Files
import java.nio.file.Path
import java.sql.DriverManager

private class ImporterTestHarness(
    val tempDir: Path,
    val dbHandle: DatabaseHandle,
    val serverRepo: ExposedMediaServerRepository,
    val userRepo: ExposedUserRepository,
    val historyRepo: ExposedPlaybackHistoryRepository,
    val service: TautulliImporterService,
    val accountRepo: ExposedAuthAccountRepository,
    val renamedAccounts: MutableList<String>,
) : AutoCloseable {
    override fun close() {
        dbHandle.close()
        tempDir.toFile().deleteRecursively()
    }
}

private fun createImporterHarness(): ImporterTestHarness {
    val dir = Files.createTempDirectory("miru-tautulli-test-")
    val dbPath = dir.resolve("miru.db").toString()
    val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
    val serverRepo = ExposedMediaServerRepository(handle)
    val userRepo = ExposedUserRepository(handle)
    val historyRepo = ExposedPlaybackHistoryRepository(handle)
    val accountRepo = ExposedAuthAccountRepository(handle)
    val renamedAccounts = mutableListOf<String>()
    val service =
        TautulliImporterService(
            importPort =
                MiruCanonicalHistoryImportPort(
                    mediaServerRepository = serverRepo,
                    userRepository = userRepo,
                    playbackHistoryRepository = historyRepo,
                    authAccountRepository = accountRepo,
                    onAccountProfileChanged = { renamedAccounts += it },
                    featurePolicy = MediaFeaturePolicy.ALL_ENABLED,
                ),
        )
    return ImporterTestHarness(
        tempDir = dir,
        dbHandle = handle,
        serverRepo = serverRepo,
        userRepo = userRepo,
        historyRepo = historyRepo,
        service = service,
        accountRepo = accountRepo,
        renamedAccounts = renamedAccounts,
    )
}

private fun createRichTautulliFixture(path: Path): Path {
    DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}").use { conn ->
        conn.createStatement().use { stmt ->
            createRichTautulliSchema(stmt)
            seedRichTautulliData(stmt)
        }
    }
    return path
}

private fun createRichTautulliSchema(stmt: java.sql.Statement) {
    stmt.executeUpdate(
        """
        CREATE TABLE users (
            user_id INTEGER PRIMARY KEY,
            username TEXT,
            friendly_name TEXT,
            email TEXT,
            thumb TEXT,
            is_admin INTEGER
        )
        """.trimIndent(),
    )
    stmt.executeUpdate(
        """
        CREATE TABLE session_history (
            id INTEGER PRIMARY KEY,
            reference_id INTEGER,
            started INTEGER,
            stopped INTEGER,
            rating_key TEXT,
            user_id INTEGER,
            user TEXT,
            ip_address TEXT,
            paused_counter INTEGER,
            player TEXT,
            product TEXT,
            platform TEXT,
            machine_id TEXT,
            location TEXT,
            media_type TEXT,
            view_offset INTEGER,
            section_id TEXT
        )
        """.trimIndent(),
    )
    stmt.executeUpdate(
        """
        CREATE TABLE session_history_metadata (
            id INTEGER PRIMARY KEY,
            rating_key TEXT,
            title TEXT,
            full_title TEXT,
            parent_title TEXT,
            grandparent_title TEXT,
            parent_media_index INTEGER,
            media_index INTEGER,
            year INTEGER,
            thumb TEXT,
            duration INTEGER
        )
        """.trimIndent(),
    )
    stmt.executeUpdate(
        """
        CREATE TABLE session_history_media_info (
            id INTEGER PRIMARY KEY,
            transcode_decision TEXT,
            video_decision TEXT,
            audio_decision TEXT,
            transcode_hw_decoding INTEGER,
            transcode_hw_encoding INTEGER,
            video_codec TEXT,
            audio_codec TEXT,
            video_resolution TEXT,
            stream_video_resolution TEXT,
            stream_video_codec TEXT,
            stream_audio_codec TEXT,
            bandwidth INTEGER,
            bitrate INTEGER,
            container TEXT,
            stream_container TEXT,
            stream_subtitle_decision TEXT,
            transcode_container TEXT,
            transcode_video_codec TEXT
        )
        """.trimIndent(),
    )
}

private fun seedRichTautulliData(stmt: java.sql.Statement) {
    stmt.executeUpdate("INSERT INTO users VALUES (101, 'alice', 'Alice K', 'alice@example.com', '/thumb/alice', 1)")
    stmt.executeUpdate("INSERT INTO users VALUES (102, 'bob', NULL, NULL, NULL, 0)")

    // Grouped session reference_id=500 across rows 1 and 2
    stmt.executeUpdate(
        "INSERT INTO session_history VALUES (1, 500, 1700000000, 1700000600, 'rk-ep1', 101, 'alice', " +
            "'10.0.0.10', 30, 'Living Room TV', 'Plex for Apple TV', 'tvOS', 'atv-1', 'LAN', 'episode', 400000, '2')",
    )
    stmt.executeUpdate(
        "INSERT INTO session_history VALUES (2, 500, 1700000700, 1700001800, 'rk-ep1', 101, 'alice', " +
            "'10.0.0.10', 20, 'Living Room TV', 'Plex for Apple TV', 'tvOS', 'atv-1', 'LAN', 'episode', 1350000, '2')",
    )
    // Single direct stream row (missing from users table -> fallback stub user 205)
    stmt.executeUpdate(
        "INSERT INTO session_history VALUES (3, NULL, 1700005000, 1700006800, 'rk-mov1', 205, 'charlie', " +
            "'203.0.113.5', 0, 'Chrome', 'Plex Web', 'Web', 'web-1', 'WAN', 'movie', 1750000, '1')",
    )
    // Row with stopped = 0 (falls back to started) and direct play
    stmt.executeUpdate(
        "INSERT INTO session_history VALUES (4, 600, 1700008000, 0, 'rk-mov2', 102, 'bob', " +
            "'10.0.0.11', 0, 'Shield', 'Plex for Android', 'Android', 'shield-1', 'LAN', 'movie', 500000, '1')",
    )
    // Malformed rows: missing rating_key, stopped < started, invalid started timestamp
    stmt.executeUpdate(
        "INSERT INTO session_history VALUES (5, 700, 1700009000, 1700009100, NULL, 102, 'bob', " +
            "NULL, 0, NULL, NULL, NULL, NULL, NULL, 'movie', 0, '1')",
    )
    stmt.executeUpdate(
        "INSERT INTO session_history VALUES (6, 701, 1700010000, 1700009000, 'rk-bad', 102, 'bob', " +
            "NULL, 0, NULL, NULL, NULL, NULL, NULL, 'movie', 0, '1')",
    )
    stmt.executeUpdate(
        "INSERT INTO session_history VALUES (7, 702, 'not-a-timestamp', 1700010000, 'rk-bad2', 102, 'bob', " +
            "NULL, 0, NULL, NULL, NULL, NULL, NULL, 'movie', 0, '1')",
    )

    stmt.executeUpdate(
        "INSERT INTO session_history_metadata VALUES " +
            "(1, 'rk-ep1', 'Pilot', 'Show - Pilot', 'Season 1', 'Frieren', 1, 1, 2023, '/thumb/ep1', 1500000)",
    )
    stmt.executeUpdate(
        "INSERT INTO session_history_metadata VALUES " +
            "(2, 'rk-ep1', 'Pilot', 'Show - Pilot', 'Season 1', 'Frieren', 1, 1, 2023, '/thumb/ep1-v2', 1500000)",
    )
    stmt.executeUpdate(
        "INSERT INTO session_history_metadata VALUES " +
            "(3, 'rk-mov1', NULL, 'Spirited Away', NULL, NULL, NULL, NULL, 2001, '/thumb/mov1', 2000000)",
    )
    stmt.executeUpdate(
        "INSERT INTO session_history_metadata VALUES " +
            "(4, 'rk-mov2', 'Akira', 'Akira', NULL, NULL, NULL, NULL, 1988, NULL, 2000000)",
    )
    stmt.executeUpdate(
        "INSERT INTO session_history_metadata VALUES " +
            "(5, NULL, 'Missing Key', NULL, NULL, NULL, NULL, NULL, 2020, NULL, 1000000)",
    )
    stmt.executeUpdate(
        "INSERT INTO session_history_metadata VALUES " +
            "(6, 'rk-bad', 'Bad Times', NULL, NULL, NULL, NULL, NULL, 2020, NULL, 1000000)",
    )
    stmt.executeUpdate(
        "INSERT INTO session_history_metadata VALUES " +
            "(7, 'rk-bad2', 'Bad Ts', NULL, NULL, NULL, NULL, NULL, 2020, NULL, 1000000)",
    )

    stmt.executeUpdate(
        "INSERT INTO session_history_media_info VALUES " +
            "(1, 'direct play', 'direct play', 'direct play', 0, 0, 'h264', 'aac', '1080', NULL, NULL, NULL, 8000, 7500, " +
            "'mp4', 'mp4', NULL, NULL, NULL)",
    )
    stmt.executeUpdate(
        "INSERT INTO session_history_media_info VALUES " +
            "(2, 'transcode', 'transcode', 'copy', 1, 0, 'hevc', 'aac', '4k', '1080', 'h264', 'aac', 12000, 10000, " +
            "'mkv', 'mpegts', 'Burn', 'mp4', 'hevc')",
    )
    stmt.executeUpdate(
        "INSERT INTO session_history_media_info VALUES " +
            "(3, 'copy', 'copy', 'copy', 0, 0, 'h264', 'ac3', '1080', NULL, NULL, NULL, NULL, 6000, " +
            "'mkv', 'mp4', NULL, NULL, NULL)",
    )
    stmt.executeUpdate(
        "INSERT INTO session_history_media_info VALUES " +
            "(4, 'direct play', NULL, NULL, 0, 0, 'h264', 'dts', '1080', NULL, NULL, NULL, 5000, NULL, " +
            "'mkv', 'mkv', NULL, NULL, NULL)",
    )
}

private fun createPlexPyMinimalDb(path: Path): Path {
    DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}").use { conn ->
        conn.createStatement().use { stmt ->
            stmt.executeUpdate("CREATE TABLE users (user_id INTEGER, username TEXT)")
            stmt.executeUpdate(
                "CREATE TABLE session_history (id INTEGER PRIMARY KEY, started INTEGER, stopped INTEGER, " +
                    "rating_key TEXT, user_id INTEGER, user TEXT, media_type TEXT)",
            )
            stmt.executeUpdate(
                "CREATE TABLE session_history_metadata (id INTEGER PRIMARY KEY, title TEXT)",
            )
            stmt.executeUpdate(
                "CREATE TABLE session_history_media_info (id INTEGER PRIMARY KEY, video_decision TEXT)",
            )
            stmt.executeUpdate("INSERT INTO users VALUES (1, 'plexpy_user')")
            stmt.executeUpdate(
                "INSERT INTO session_history VALUES (42, 1700000000, 1700000900, 'rk-pp', 1, 'plexpy_user', 'movie')",
            )
            stmt.executeUpdate("INSERT INTO session_history_metadata VALUES (42, 'Legacy Movie')")
            stmt.executeUpdate("INSERT INTO session_history_media_info VALUES (42, 'direct stream')")
        }
    }
    return path
}

class TautulliImporterTest :
    FunSpec({
        test("dry-run previews counts with zero DB mutations and real import merges grouped sessions idempotently") {
            createImporterHarness().use { harness ->
                val fixture = createRichTautulliFixture(harness.tempDir.resolve("tautulli.db"))

                val dryReport = harness.service.import(fixture, TautulliImportOptions(dryRun = true)).shouldBeRight()
                dryReport.dryRun shouldBe true
                dryReport.serverId shouldBe "dry-run-server"
                dryReport.usersDiscovered shouldBe 3
                dryReport.usersUpserted shouldBe 0
                dryReport.historyRowsRead shouldBe 7
                dryReport.historyImported shouldBe 3
                dryReport.historySkippedDuplicate shouldBe 0
                dryReport.malformedRows shouldBe 3
                dryReport.warnings shouldHaveSize 3

                harness.serverRepo.findAll().shouldBeRight().shouldBeEmpty()
                harness.userRepo.findAll().shouldBeRight().shouldBeEmpty()
                harness.historyRepo.query(HistoryFilter()).shouldBeRight().totalCount shouldBe 0L

                val realReport = harness.service.import(fixture, TautulliImportOptions(dryRun = false, batchSize = 2)).shouldBeRight()
                realReport.dryRun shouldBe false
                realReport.usersDiscovered shouldBe 3
                realReport.usersUpserted shouldBe 3
                realReport.historyRowsRead shouldBe 7
                realReport.historyImported shouldBe 3
                realReport.historySkippedDuplicate shouldBe 0
                realReport.malformedRows shouldBe 3

                val servers = harness.serverRepo.findAll().shouldBeRight()
                servers shouldHaveSize 1
                servers.first().machineId shouldBe "tautulli-import"
                realReport.serverId shouldBe servers.first().id

                val users = harness.userRepo.findAll().shouldBeRight()
                users shouldHaveSize 3
                val alice = users.first { it.externalUserId == "101" }
                // Tautulli's friendly_name is the name its admin chose, so it becomes Alice's alias; the server's own name
                // for her comes with the next user sync.
                alice.alias shouldBe "Alice K"
                alice.displayName shouldBe null
                alice.shownName shouldBe "Alice K"
                alice.isAdmin shouldBe true
                users.first { it.externalUserId == "102" }.alias shouldBe null
                val charlie = users.first { it.externalUserId == "205" }
                charlie.username shouldBe "charlie"

                val historyPage = harness.historyRepo.query(HistoryFilter()).shouldBeRight()
                historyPage.totalCount shouldBe 3L

                val grouped = historyPage.items.first { it.externalImportKey == "tautulli:${realReport.serverId}:500" }
                grouped.startedAtMs shouldBe 1_700_000_000_000L
                grouped.stoppedAtMs shouldBe 1_700_001_800_000L
                grouped.pausedDurationSec shouldBe 50
                grouped.watchedDurationSec shouldBe 1_650
                grouped.viewOffsetMs shouldBe 1_350_000L
                grouped.media.durationMs shouldBe 1_500_000L
                grouped.completionPercent shouldBe 90.0
                grouped.isWatched shouldBe true
                grouped.streamTech.streamDecision shouldBe "transcode"
                grouped.streamTech.hwTranscode shouldBe true
                grouped.streamTech.bandwidthKbps shouldBe 12_000
                // Only the transcoded video stream gets a target codec; audio was copied.
                // transcode_* columns win over stream_* ones when both are present.
                grouped.streamTech.transcodeVideoCodec shouldBe "hevc"
                grouped.streamTech.transcodeAudioCodec shouldBe null
                grouped.streamTech.container shouldBe "mkv"
                grouped.streamTech.transcodeContainer shouldBe "mp4"
                grouped.streamTech.subtitleDecision shouldBe "burn"
                grouped.player.location shouldBe "lan"
                grouped.media.thumbPath shouldBe "/thumb/ep1-v2"

                val directStream = historyPage.items.first { it.externalImportKey == "tautulli:${realReport.serverId}:3" }
                directStream.streamTech.streamDecision shouldBe "direct_stream"
                directStream.streamTech.bandwidthKbps shouldBe 6_000
                directStream.streamTech.container shouldBe "mkv"
                directStream.streamTech.transcodeContainer shouldBe "mp4"
                directStream.streamTech.transcodeVideoCodec shouldBe null
                directStream.player.location shouldBe "wan"
                directStream.isWatched shouldBe true

                val postDryRun = harness.service.import(fixture, TautulliImportOptions(dryRun = true)).shouldBeRight()
                postDryRun.historyImported shouldBe 0
                postDryRun.historySkippedDuplicate shouldBe 3

                val secondReal = harness.service.import(fixture, TautulliImportOptions(dryRun = false)).shouldBeRight()
                secondReal.historyImported shouldBe 0
                secondReal.historySkippedDuplicate shouldBe 3
                harness.historyRepo.query(HistoryFilter()).shouldBeRight().totalCount shouldBe 3L
            }
        }

        test("keeps what the media server synced for existing users and only fills in what is missing") {
            createImporterHarness().use { harness ->
                val fixture = createRichTautulliFixture(harness.tempDir.resolve("tautulli.db"))
                harness.service.import(fixture, TautulliImportOptions(dryRun = false)).shouldBeRight()

                suspend fun user(externalId: String) =
                    harness.userRepo.findAll().shouldBeRight().first { it.externalUserId == externalId }

                // The media server's sync has since given Alice her real profile and Bob a picture
                harness.userRepo
                    .upsert(
                        user("101").copy(
                            displayName = "Alice Kowalski",
                            email = "alice@plex.example",
                            thumbUrl = "https://plex.tv/users/101/avatar",
                            isAdmin = false,
                        ),
                    ).shouldBeRight()
                // ... and found that Bob lost access to the server.
                harness.userRepo
                    .upsert(user("102").copy(thumbUrl = "https://plex.tv/users/102/avatar", deactivatedAtMs = 7_000L))
                    .shouldBeRight()

                harness.service.import(fixture, TautulliImportOptions(dryRun = false)).shouldBeRight()
                val alice = user("101")
                alice.displayName shouldBe "Alice Kowalski"
                alice.alias shouldBe "Alice K"
                alice.email shouldBe "alice@plex.example"
                alice.thumbUrl shouldBe "https://plex.tv/users/101/avatar"
                alice.isAdmin shouldBe false
                val bob = user("102")
                bob.thumbUrl shouldBe "https://plex.tv/users/102/avatar"
                bob.email shouldBe null
                // Only the user sync knows who has access, so a re-import does not reactivate Bob.
                bob.deactivatedAtMs shouldBe 7_000L
                alice.deactivatedAtMs shouldBe null

                // The synced name stays the server's, even when it only repeats the username
                harness.userRepo.upsert(alice.copy(displayName = "alice")).shouldBeRight()
                harness.service.import(fixture, TautulliImportOptions(dryRun = false)).shouldBeRight()
                user("101").displayName shouldBe "alice"
                user("101").shownName shouldBe "Alice K"
            }
        }

        test("makes a custom friendly_name the alias, unless it repeats the username or synced name or an alias is set") {
            createImporterHarness().use { harness ->
                val fixture = createRichTautulliFixture(harness.tempDir.resolve("tautulli.db"))
                DriverManager.getConnection("jdbc:sqlite:${fixture.toAbsolutePath()}").use { conn ->
                    conn.createStatement().use { stmt ->
                        // Bob's friendly_name only repeats his username, as Tautulli's often does
                        stmt.executeUpdate("UPDATE users SET friendly_name = ' bob ' WHERE user_id = 102")
                        stmt.executeUpdate("INSERT INTO users VALUES (205, 'charlie', 'Chuck', NULL, NULL, 0)")
                    }
                }
                harness.service.import(fixture, TautulliImportOptions(dryRun = true)).shouldBeRight()
                harness.userRepo.findAll().shouldBeRight().shouldBeEmpty()

                harness.service.import(fixture, TautulliImportOptions(dryRun = false)).shouldBeRight()
                suspend fun user(externalId: String) =
                    harness.userRepo.findAll().shouldBeRight().first { it.externalUserId == externalId }
                user("101").alias shouldBe "Alice K"
                user("102").alias shouldBe null
                user("205").alias shouldBe "Chuck"

                // An alias set in Miru stays, and a cleared one is filled again only by a friendly_name that is new
                harness.userRepo.updateAlias(user("101").id, "Ally", updatedAtMs = 2_000L).shouldBeRight()
                harness.userRepo.updateAlias(user("205").id, null, updatedAtMs = 2_000L).shouldBeRight()
                harness.userRepo.upsert(user("205").copy(displayName = "Chuck")).shouldBeRight()
                harness.service.import(fixture, TautulliImportOptions(dryRun = false)).shouldBeRight()
                user("101").alias shouldBe "Ally"
                // Charlie's friendly_name is now his synced name too, so it is no alias
                user("205").alias shouldBe null
                user("205").shownName shouldBe "Chuck"
                harness.renamedAccounts.shouldBeEmpty()
            }
        }

        test("names the account of a linked user after their friendly_name, unless the account has a name") {
            createImporterHarness().use { harness ->
                val fixture = createRichTautulliFixture(harness.tempDir.resolve("tautulli.db"))
                harness.service.import(fixture, TautulliImportOptions(dryRun = false)).shouldBeRight()
                suspend fun user(externalId: String) =
                    harness.userRepo.findAll().shouldBeRight().first { it.externalUserId == externalId }
                harness.userRepo.updateAlias(user("101").id, null, updatedAtMs = 2_000L).shouldBeRight()
                val account =
                    AuthAccountRecord(
                        id = "acc-alice",
                        username = "alice",
                        usernameNormalized = "alice",
                        passwordHash = "hash",
                        role = "USER",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    )
                harness.accountRepo.insert(account).shouldBeRight()
                harness.accountRepo.replaceLinkedMediaUserIds("acc-alice", setOf(user("101").id), createdAtMs = 2_000L).shouldBeRight()

                harness.service.import(fixture, TautulliImportOptions(dryRun = false)).shouldBeRight()
                // Alice is one person, so her name goes on her account rather than on her Plex user
                harness.accountRepo.findById("acc-alice").shouldBeRight()?.displayName shouldBe "Alice K"
                user("101").alias shouldBe null
                harness.renamedAccounts shouldBe listOf("acc-alice")

                harness.accountRepo
                    .updateProfile("acc-alice", displayName = DisplayNameMutation.Set("Ally"), updatedAtMs = 3_000L)
                    .shouldBeRight()
                harness.service.import(fixture, TautulliImportOptions(dryRun = false)).shouldBeRight()
                harness.accountRepo.findById("acc-alice").shouldBeRight()?.displayName shouldBe "Ally"
                harness.renamedAccounts shouldBe listOf("acc-alice")
            }
        }

        test("handles minimal PlexPy schema without optional columns") {
            createImporterHarness().use { harness ->
                val legacyDb = createPlexPyMinimalDb(harness.tempDir.resolve("plexpy.db"))
                val report = harness.service.import(legacyDb).shouldBeRight()

                report.usersDiscovered shouldBe 1
                report.historyImported shouldBe 1
                report.malformedRows shouldBe 0

                val record = harness.historyRepo.query(HistoryFilter()).shouldBeRight().items.single()
                record.externalImportKey shouldBe "tautulli:${report.serverId}:42"
                record.streamTech.streamDecision shouldBe "direct_stream"
                record.media.title shouldBe "Legacy Movie"
            }
        }

        test("keeps transcode source codecs separate from output, ignores wildcard codecs, and merges grouped rows by conversion") {
            createImporterHarness().use { harness ->
                val dbFile = harness.tempDir.resolve("tautulli-conversion-edges.db")
                DriverManager.getConnection("jdbc:sqlite:${dbFile.toAbsolutePath()}").use { conn ->
                    conn.createStatement().use { stmt ->
                        createRichTautulliSchema(stmt)
                        stmt.executeUpdate(
                            "ALTER TABLE session_history_media_info ADD COLUMN transcode_audio_codec TEXT",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO users VALUES (101, 'alice', 'Alice', 'alice@example.com', NULL, 1)",
                        )
                        // Group ref=900: segment 1 transcoded with null source codecs & wildcard transcode_*,
                        // segment 2 resumed as direct play. Grouped record must keep the transcode segment.
                        stmt.executeUpdate(
                            "INSERT INTO session_history VALUES " +
                                "(1, 900, 1700000000, 1700000600, 'rk-900', 101, 'alice', '10.0.0.1', 0, " +
                                "'Chrome', 'Plex Web', 'Web', 'm1', 'lan', 'movie', 600000, '1')",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO session_history VALUES " +
                                "(2, 900, 1700000700, 1700001200, 'rk-900', 101, 'alice', '10.0.0.1', 0, " +
                                "'Chrome', 'Plex Web', 'Web', 'm1', 'lan', 'movie', 1200000, '1')",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO session_history_metadata VALUES " +
                                "(1, 'rk-900', 'Edge Movie', 'Edge Movie', NULL, NULL, NULL, NULL, 2024, NULL, 1200000)",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO session_history_metadata VALUES " +
                                "(2, 'rk-900', 'Edge Movie', 'Edge Movie', NULL, NULL, NULL, NULL, 2024, NULL, 1200000)",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO session_history_media_info VALUES " +
                                "(1, 'transcode', 'transcode', 'transcode', 1, 0, NULL, NULL, '1080', '1080', 'h264', 'aac', " +
                                "8000, 7000, 'mkv', 'mp4', 'burn', '*', '*', '*')",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO session_history_media_info VALUES " +
                                "(2, 'direct play', 'direct play', 'direct play', 0, 0, 'hevc', 'truehd', '1080', NULL, NULL, NULL, " +
                                "8000, 7000, 'mkv', 'mkv', NULL, NULL, NULL, NULL)",
                        )
                    }
                }

                harness.service.import(dbFile).shouldBeRight().historyImported shouldBe 1
                val imported = harness.historyRepo.query(HistoryFilter()).shouldBeRight().items.single()
                imported.streamTech.streamDecision shouldBe "transcode"
                imported.streamTech.videoCodec shouldBe null
                imported.streamTech.audioCodec shouldBe null
                imported.streamTech.transcodeVideoCodec shouldBe "h264"
                imported.streamTech.transcodeAudioCodec shouldBe "aac"
                imported.streamTech.container shouldBe "mkv"
                imported.streamTech.transcodeContainer shouldBe "mp4"
                imported.streamTech.subtitleDecision shouldBe "burn"
            }
        }

        test("rejects missing file, non-SQLite file, missing Tautulli tables, and unknown serverId") {
            createImporterHarness().use { harness ->
                val missing = harness.tempDir.resolve("missing.db")
                harness.service.import(missing).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()

                val textFile = Files.writeString(harness.tempDir.resolve("not-sqlite.db"), "plain text content")
                harness.service.import(textFile).shouldBeLeft().message shouldContain "Invalid SQLite"

                val emptySqlite = harness.tempDir.resolve("empty.db")
                DriverManager.getConnection("jdbc:sqlite:${emptySqlite.toAbsolutePath()}").use { conn ->
                    conn.createStatement().use { it.executeUpdate("CREATE TABLE other (id INTEGER)") }
                }
                val tableErr = harness.service.import(emptySqlite).shouldBeLeft().shouldBeInstanceOf<MiruError.ValidationError>()
                tableErr.message shouldContain "Missing required Tautulli table"

                val validDb = createPlexPyMinimalDb(harness.tempDir.resolve("valid.db"))
                harness.service
                    .import(validDb, TautulliImportOptions(serverId = "does-not-exist"))
                    .shouldBeLeft()
                    .shouldBeInstanceOf<MiruError.NotFound>()
            }
        }

        test("caps warnings at 50 items when many malformed rows exist") {
            createImporterHarness().use { harness ->
                val dbFile = harness.tempDir.resolve("many-malformed.db")
                DriverManager.getConnection("jdbc:sqlite:${dbFile.toAbsolutePath()}").use { conn ->
                    conn.createStatement().use { stmt ->
                        stmt.executeUpdate("CREATE TABLE users (user_id INTEGER, username TEXT)")
                        stmt.executeUpdate(
                            "CREATE TABLE session_history (id INTEGER PRIMARY KEY, started INTEGER, stopped INTEGER, " +
                                "rating_key TEXT, user_id INTEGER)",
                        )
                        stmt.executeUpdate("CREATE TABLE session_history_metadata (id INTEGER PRIMARY KEY, title TEXT)")
                        stmt.executeUpdate("CREATE TABLE session_history_media_info (id INTEGER PRIMARY KEY, transcode_decision TEXT)")
                        for (i in 1..60) {
                            stmt.executeUpdate("INSERT INTO session_history VALUES ($i, 1700000000, 1700000100, NULL, 1)")
                            stmt.executeUpdate("INSERT INTO session_history_metadata VALUES ($i, 'Title $i')")
                            stmt.executeUpdate("INSERT INTO session_history_media_info VALUES ($i, 'direct play')")
                        }
                    }
                }
                val report = harness.service.import(dbFile).shouldBeRight()
                report.malformedRows shouldBe 60
                report.warnings shouldHaveSize MAX_TAUTULLI_IMPORT_WARNINGS
            }
        }

        test("AppConfigLoader.loadDatabaseAndSessionConfig succeeds without PLEX_TOKEN or AUTH_SESSION_SECRET") {
            val config =
                AppConfigLoader
                    .loadDatabaseAndSessionConfig(
                        env = mapOf("SQLITE_PATH" to "/tmp/miru-cli-test.db", "WATCHED_THRESHOLD_PERCENT" to "90"),
                        hocon = null,
                    ).shouldBeRight()
            config.database shouldBe DatabaseConfig.Sqlite("/tmp/miru-cli-test.db")
            config.session.watchedThresholdPercent shouldBe 90
        }

        test("excludes multi-day idle gaps when merging reference_id chunks, keeps millisecond units, and skips unused Local user") {
            createImporterHarness().use { harness ->
                val dbFile = harness.tempDir.resolve("multiday-gap.db")
                DriverManager.getConnection("jdbc:sqlite:${dbFile.toAbsolutePath()}").use { conn ->
                    conn.createStatement().use { stmt ->
                        createRichTautulliSchema(stmt)
                        // Unused Tautulli dummy user_id=0 ("Local") should be skipped; active user kept
                        stmt.executeUpdate("INSERT INTO users VALUES (0, 'Local', 'Local', NULL, NULL, 0)")
                        stmt.executeUpdate("INSERT INTO users VALUES (18475316, 'Vehkiya', 'Vehkiya', 'v@example.com', NULL, 1)")

                        // Same reference_id resumed 13 days later: two 600s chunks with 30s paused each => 1140s watched
                        stmt.executeUpdate(
                            "INSERT INTO session_history VALUES (1, 1440, 1792952215, 1792952815, 'rk-abbott', 18475316, " +
                                "'Vehkiya', '10.0.0.10', 30, 'Apple TV', 'Plex', 'tvOS', 'atv-1', 'LAN', 'episode', 645024, '2')",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO session_history VALUES (2, 1440, 1794065842, 1794066442, 'rk-abbott', 18475316, " +
                                "'Vehkiya', '10.0.0.10', 30, 'Apple TV', 'Plex', 'tvOS', 'atv-1', 'LAN', 'episode', 1290048, '2')",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO session_history_metadata VALUES (1, 'rk-abbott', 'Check-Ins', " +
                                "'Abbott Elementary - Check-Ins', 'Season 4', 'Abbott Elementary', 4, 1, 2024, " +
                                "'/thumb/1', 1290048)",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO session_history_metadata VALUES (2, 'rk-abbott', 'Check-Ins', " +
                                "'Abbott Elementary - Check-Ins', 'Season 4', 'Abbott Elementary', 4, 1, 2024, " +
                                "'/thumb/1', 1290048)",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO session_history_media_info VALUES " +
                                "(1, 'direct play', NULL, NULL, 0, 0, 'h264', 'aac', '1080', NULL, NULL, NULL, 8000, 8000, " +
                                "NULL, NULL, NULL, NULL, NULL)",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO session_history_media_info VALUES " +
                                "(2, 'direct play', NULL, NULL, 0, 0, 'h264', 'aac', '1080', NULL, NULL, NULL, 8000, 8000, " +
                                "NULL, NULL, NULL, NULL, NULL)",
                        )
                    }
                }

                val report = harness.service.import(dbFile).shouldBeRight()
                report.usersDiscovered shouldBe 1
                report.usersUpserted shouldBe 1
                report.historyImported shouldBe 1

                val users = harness.userRepo.findAll().shouldBeRight()
                users.map { it.username } shouldBe listOf("Vehkiya")

                val item = harness.historyRepo.query(HistoryFilter()).shouldBeRight().items.single()
                item.watchedDurationSec shouldBe 1_140
                item.pausedDurationSec shouldBe 60
                item.media.durationMs shouldBe 1_290_048L
                item.viewOffsetMs shouldBe 1_290_048L
                item.completionPercent shouldBe 100.0
                item.isWatched shouldBe true
            }
        }

        test("imports only Tautulli users that playback history needs, whatever Tautulli's deleted flag says") {
            createImporterHarness().use { harness ->
                val dbFile = harness.tempDir.resolve("users-without-history.db")
                DriverManager.getConnection("jdbc:sqlite:${dbFile.toAbsolutePath()}").use { conn ->
                    conn.createStatement().use { stmt ->
                        createRichTautulliSchema(stmt)
                        stmt.executeUpdate("ALTER TABLE users ADD COLUMN deleted_user INTEGER DEFAULT 0")
                        val insertUser = "INSERT INTO users (user_id, username, friendly_name, is_admin, deleted_user) VALUES "
                        stmt.executeUpdate("$insertUser (101, 'alice', 'Alice', 1, 0)")
                        // Deleted in Tautulli, but has history: kept so the history keeps its user.
                        stmt.executeUpdate("$insertUser (102, 'bob', 'Bob', 0, 1)")
                        // Deleted and never played anything: left out.
                        stmt.executeUpdate("$insertUser (103, 'carol', 'Carol', 0, 1)")
                        // Not deleted, but never played anything: left out too; the Plex user sync adds dave if he has access.
                        stmt.executeUpdate("$insertUser (104, 'dave', 'Dave', 0, 0)")
                        // Only an unusable history row (no rating_key, no metadata): nothing is imported for erin.
                        stmt.executeUpdate("$insertUser (105, 'erin', 'Erin', 0, NULL)")

                        stmt.executeUpdate(
                            "INSERT INTO session_history VALUES (1, 1, 1700000000, 1700000600, 'rk-a', 101, 'alice', " +
                                "'10.0.0.10', 0, 'TV', 'Plex', 'tvOS', 'atv-1', 'LAN', 'movie', 600000, '1')",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO session_history VALUES (2, 2, 1700001000, 1700001600, 'rk-b', 102, 'bob', " +
                                "'10.0.0.11', 0, 'Shield', 'Plex', 'Android', 'shield-1', 'LAN', 'movie', 600000, '1')",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO session_history VALUES (3, 3, 1700002000, 1700002600, NULL, 105, 'erin', " +
                                "NULL, 0, NULL, NULL, NULL, NULL, NULL, 'movie', 0, '1')",
                        )
                        for ((id, ratingKey) in listOf(1 to "rk-a", 2 to "rk-b")) {
                            stmt.executeUpdate(
                                "INSERT INTO session_history_metadata VALUES " +
                                    "($id, '$ratingKey', 'Movie $id', 'Movie $id', NULL, NULL, NULL, NULL, 2020, NULL, 600000)",
                            )
                            stmt.executeUpdate(
                                "INSERT INTO session_history_media_info VALUES " +
                                    "($id, 'direct play', NULL, NULL, 0, 0, 'h264', 'aac', '1080', NULL, NULL, NULL, 8000, 8000, " +
                                    "NULL, NULL, NULL, NULL, NULL)",
                            )
                        }
                    }
                }

                val preview = harness.service.import(dbFile, TautulliImportOptions(dryRun = true)).shouldBeRight()
                preview.usersDiscovered shouldBe 2
                harness.userRepo.findAll().shouldBeRight().shouldBeEmpty()

                val report = harness.service.import(dbFile).shouldBeRight()
                report.usersDiscovered shouldBe 2
                report.usersUpserted shouldBe 2
                report.historyImported shouldBe 2
                report.warnings.filter { it.contains("no playback history") } shouldBe
                    listOf(
                        "Skipped 3 Tautulli user(s) with no playback history; " +
                            "the media server's user sync adds the ones who still have access",
                    )

                val users = harness.userRepo.findAll().shouldBeRight()
                users.map { it.username }.sorted() shouldBe listOf("alice", "bob")

                val bob = users.single { it.externalUserId == "102" }
                val bobItem =
                    harness.historyRepo
                        .query(HistoryFilter())
                        .shouldBeRight()
                        .items
                        .single { it.externalImportKey == "tautulli:${report.serverId}:2" }
                bobItem.userId shouldBe bob.id
            }
        }

        test("streams interleaved non-contiguous reference_id groups accurately across multiple small batches") {
            createImporterHarness().use { harness ->
                val dbFile = harness.tempDir.resolve("interleaved-stream.db")
                DriverManager.getConnection("jdbc:sqlite:${dbFile.toAbsolutePath()}").use { conn ->
                    conn.createStatement().use { stmt ->
                        createRichTautulliSchema(stmt)
                        stmt.executeUpdate("INSERT INTO users VALUES (101, 'alice', 'Alice', NULL, NULL, 1)")
                        // Interleaved rows in session_history:
                        // id=1 (ref=10), id=2 (ref=20), id=3 (ref=10 resumed), id=4 (ref=NULL -> id 4), id=5 (ref=20 resumed)
                        val rows =
                            listOf(
                                Triple(1, "10", 1_700_000_000L to 1_700_000_300L),
                                Triple(2, "20", 1_700_001_000L to 1_700_001_200L),
                                Triple(3, "10", 1_700_000_400L to 1_700_000_900L),
                                Triple(4, "NULL", 1_700_002_000L to 1_700_002_600L),
                                Triple(5, "20", 1_700_001_300L to 1_700_001_700L),
                            )
                        for ((id, refExpr, times) in rows) {
                            stmt.executeUpdate(
                                "INSERT INTO session_history VALUES ($id, $refExpr, ${times.first}, ${times.second}, " +
                                    "'rk-$refExpr', 101, 'alice', '10.0.0.1', 0, 'TV', 'Plex', 'tvOS', 'm1', 'lan', 'movie', 600000, '1')",
                            )
                            stmt.executeUpdate(
                                "INSERT INTO session_history_metadata VALUES ($id, 'rk-$refExpr', 'Title $id', 'Title $id', " +
                                    "NULL, NULL, NULL, NULL, 2024, NULL, 1000000)",
                            )
                            stmt.executeUpdate(
                                "INSERT INTO session_history_media_info VALUES ($id, 'direct play', 'direct play', 'direct play', " +
                                    "0, 0, 'h264', 'aac', '1080', NULL, NULL, NULL, 8000, 8000, 'mkv', 'mkv', NULL, NULL, NULL)",
                            )
                        }
                    }
                }

                val report = harness.service.import(dbFile, TautulliImportOptions(batchSize = 2)).shouldBeRight()
                report.historyRowsRead shouldBe 5
                report.historyImported shouldBe 3
                report.malformedRows shouldBe 0

                val sid = report.serverId
                val items = harness.historyRepo.query(HistoryFilter()).shouldBeRight().items.associateBy { it.externalImportKey }
                items.keys shouldBe setOf("tautulli:$sid:4", "tautulli:$sid:10", "tautulli:$sid:20")
                items.getValue("tautulli:$sid:10").watchedDurationSec shouldBe 800
                items.getValue("tautulli:$sid:10").media.title shouldBe "Title 3"
                items.getValue("tautulli:$sid:20").watchedDurationSec shouldBe 600
                items.getValue("tautulli:$sid:20").media.title shouldBe "Title 5"
                items.getValue("tautulli:$sid:4").watchedDurationSec shouldBe 600
            }
        }

        test("emits phase and batch progress updates and stops cleanly on coroutine cancellation") {
            createImporterHarness().use { harness ->
                val dbFile = harness.tempDir.resolve("progress-cancel.db")
                DriverManager.getConnection("jdbc:sqlite:${dbFile.toAbsolutePath()}").use { conn ->
                    conn.createStatement().use { stmt ->
                        createRichTautulliSchema(stmt)
                        stmt.executeUpdate("INSERT INTO users VALUES (101, 'alice', 'Alice', NULL, NULL, 1)")
                        for (id in 1..6) {
                            val started = 1_700_000_000L + id * 1_000L
                            stmt.executeUpdate(
                                "INSERT INTO session_history VALUES ($id, $id, $started, ${started + 300}, " +
                                    "'rk-$id', 101, 'alice', '10.0.0.1', 0, 'TV', 'Plex', 'tvOS', 'm1', 'lan', 'movie', 600000, '1')",
                            )
                            stmt.executeUpdate(
                                "INSERT INTO session_history_metadata VALUES ($id, 'rk-$id', 'Movie $id', 'Movie $id', " +
                                    "NULL, NULL, NULL, NULL, 2024, NULL, 1000000)",
                            )
                            stmt.executeUpdate(
                                "INSERT INTO session_history_media_info VALUES ($id, 'direct play', 'direct play', 'direct play', " +
                                    "0, 0, 'h264', 'aac', '1080', NULL, NULL, NULL, 8000, 8000, 'mkv', 'mkv', NULL, NULL, NULL)",
                            )
                        }
                    }
                }

                val phases = mutableListOf<TautulliImportProgress>()
                val report =
                    harness.service
                        .import(
                            file = dbFile,
                            options = TautulliImportOptions(dryRun = true, batchSize = 2),
                            onProgress = { phases += it },
                        ).shouldBeRight()
                report.historyImported shouldBe 6
                phases.first().phase shouldBe TautulliImportPhase.OPENING
                phases.any { it.phase == TautulliImportPhase.READING_USERS } shouldBe true
                val importingEvents = phases.filter { it.phase == TautulliImportPhase.IMPORTING_HISTORY }
                importingEvents.size shouldBe 4 // initial + 2 batch flushes + final flush
                importingEvents.last().historyImported shouldBe 6
                phases.last() shouldBe
                    TautulliImportProgress(
                        phase = TautulliImportPhase.DONE,
                        rowsRead = 6,
                        historyImported = 6,
                        historySkippedDuplicate = 0,
                        malformedRows = 0,
                    )

                // Cooperative cancellation during streaming stops before completing import
                var cancelled = false
                val cancelJob =
                    kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch {
                        try {
                            harness.service.import(
                                file = dbFile,
                                options = TautulliImportOptions(dryRun = false, batchSize = 2),
                                onProgress = { progress ->
                                    if (progress.phase == TautulliImportPhase.IMPORTING_HISTORY && progress.historyImported >= 2) {
                                        this.cancel()
                                    }
                                },
                            )
                        } catch (_: CancellationException) {
                            cancelled = true
                        }
                    }
                cancelJob.join()
                cancelled shouldBe true
            }
        }

        test("resolves generic Flutter platform from Tautulli platform_version when present and from player name when absent") {
            createImporterHarness().use { harness ->
                val dbWithVersion = harness.tempDir.resolve("tautulli-plezy-with-version.db")
                DriverManager.getConnection("jdbc:sqlite:${dbWithVersion.toAbsolutePath()}").use { conn ->
                    conn.createStatement().use { stmt ->
                        createRichTautulliSchema(stmt)
                        stmt.executeUpdate("ALTER TABLE session_history ADD COLUMN platform_version TEXT")
                        stmt.executeUpdate("INSERT INTO users VALUES (101, 'alice', 'Alice', NULL, NULL, 1)")
                        stmt.executeUpdate(
                            "INSERT INTO session_history (id, reference_id, started, stopped, rating_key, user_id, " +
                                "user, paused_counter, player, product, platform, platform_version, location, " +
                                "media_type, view_offset, section_id) VALUES (1, 1, 1700000000, 1700001800, 'rk-p1', " +
                                "101, 'alice', 0, 'Desk', 'Plezy', 'Flutter', 'macOS 15.2', 'lan', 'movie', 1800000, '1')",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO session_history (id, reference_id, started, stopped, rating_key, user_id, " +
                                "user, paused_counter, player, product, platform, platform_version, location, " +
                                "media_type, view_offset, section_id) VALUES (2, 2, 1700002000, 1700003800, 'rk-p2', " +
                                "101, 'alice', 0, 'Living Room Apple TV', 'Plezy', 'Flutter', NULL, 'lan', 'movie', 1800000, '1')",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO session_history (id, reference_id, started, stopped, rating_key, user_id, " +
                                "user, paused_counter, player, product, platform, platform_version, location, " +
                                "media_type, view_offset, section_id) VALUES (3, 3, 1700004000, 1700005800, 'rk-p3', " +
                                "101, 'alice', 0, 'SHIELD Android TV', 'Plex for Android (TV)', 'Android', '11', " +
                                "'lan', 'movie', 1800000, '1')",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO session_history (id, reference_id, started, stopped, rating_key, user_id, " +
                                "user, paused_counter, player, product, platform, platform_version, location, " +
                                "media_type, view_offset, section_id) VALUES (4, 4, 1700006000, 1700007800, 'rk-p4', " +
                                "101, 'alice', 0, 'Pixel 9', 'Plex for Android (Mobile)', 'Android', '15', 'wan', 'movie', 1800000, '1')",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO session_history_metadata VALUES " +
                                "(1, 'rk-p1', 'Arrival', 'Arrival', NULL, NULL, NULL, NULL, 2016, NULL, 1800000)",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO session_history_metadata VALUES " +
                                "(2, 'rk-p2', 'Dune', 'Dune', NULL, NULL, NULL, NULL, 2021, NULL, 1800000)",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO session_history_metadata VALUES " +
                                "(3, 'rk-p3', 'Akira', 'Akira', NULL, NULL, NULL, NULL, 1988, NULL, 1800000)",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO session_history_metadata VALUES " +
                                "(4, 'rk-p4', 'Blade Runner', 'Blade Runner', NULL, NULL, NULL, NULL, 1982, NULL, 1800000)",
                        )
                        stmt.executeUpdate("INSERT INTO session_history_media_info (id, transcode_decision) VALUES (1, 'direct play')")
                        stmt.executeUpdate("INSERT INTO session_history_media_info (id, transcode_decision) VALUES (2, 'direct play')")
                        stmt.executeUpdate("INSERT INTO session_history_media_info (id, transcode_decision) VALUES (3, 'direct play')")
                        stmt.executeUpdate("INSERT INTO session_history_media_info (id, transcode_decision) VALUES (4, 'direct play')")
                    }
                }

                val report = harness.service.import(dbWithVersion).shouldBeRight()
                report.historyImported shouldBe 4

                val imported = harness.historyRepo.query(HistoryFilter(limit = 10)).shouldBeRight().items.associateBy { it.media.ratingKey }
                imported.getValue("rk-p1").player.playerPlatform shouldBe "macOS"
                imported.getValue("rk-p2").player.playerPlatform shouldBe "tvOS"
                imported.getValue("rk-p3").player.playerPlatform shouldBe "Android TV"
                imported.getValue("rk-p4").player.playerPlatform shouldBe "Android"
            }
        }

        test("imports Tautulli music tracks honoring watched_status and watchedDuration when view_offset is 0 and clearing hwTranscode") {
            createImporterHarness().use { harness ->
                val dbFile = harness.tempDir.resolve("tautulli-music.db")
                DriverManager.getConnection("jdbc:sqlite:${dbFile.toAbsolutePath()}").use { conn ->
                    conn.createStatement().use { stmt ->
                        createRichTautulliSchema(stmt)
                        stmt.executeUpdate("ALTER TABLE session_history ADD COLUMN watched_status INTEGER")
                        stmt.executeUpdate("INSERT INTO users VALUES (101, 'alice', 'Alice', NULL, NULL, 1)")
                        // Track 1: view_offset=0 with watched_status=1 -> 100%/isWatched=true; track audio transcode clears hwTranscode
                        stmt.executeUpdate(
                            "INSERT INTO session_history (id, reference_id, started, stopped, rating_key, user_id, " +
                                "user, paused_counter, player, product, platform, location, media_type, view_offset, " +
                                "section_id, watched_status) VALUES (1, 1, 1700000000, 1700000180, 'rk-trk-1', 101, " +
                                "'alice', 0, 'Plexamp', 'Plexamp', 'iOS', 'lan', 'track', 0, '3', 1)",
                        )
                        // Track 2: view_offset=0, watched_status=NULL, watched 162s of 180s -> 90.0% / isWatched=true
                        stmt.executeUpdate(
                            "INSERT INTO session_history (id, reference_id, started, stopped, rating_key, user_id, " +
                                "user, paused_counter, player, product, platform, location, media_type, view_offset, " +
                                "section_id, watched_status) VALUES (2, 2, 1700001000, 1700001162, 'rk-trk-2', 101, " +
                                "'alice', 0, 'Plexamp', 'Plexamp', 'iOS', 'lan', 'track', 0, '3', NULL)",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO session_history_metadata VALUES " +
                                "(1, 'rk-trk-1', 'Feather', 'Nujabes - Feather', 'Modal Soul', 'Nujabes', 1, 1, 2005, NULL, 180000)",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO session_history_metadata VALUES " +
                                "(2, 'rk-trk-2', 'Luv(sic)', 'Nujabes - Luv(sic)', 'Modal Soul', 'Nujabes', 1, 2, 2005, NULL, 180000)",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO session_history_media_info VALUES " +
                                "(1, 'transcode', NULL, 'transcode', 1, 1, NULL, 'flac', NULL, NULL, NULL, 'opus', " +
                                "960, 128, 'flac', 'ogg', NULL, NULL, NULL)",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO session_history_media_info VALUES " +
                                "(2, 'direct play', NULL, 'direct play', 0, 0, NULL, 'flac', NULL, NULL, NULL, NULL, " +
                                "960, 960, 'flac', 'flac', NULL, NULL, NULL)",
                        )
                    }
                }

                val report = harness.service.import(dbFile).shouldBeRight()
                report.historyImported shouldBe 2
                val imported =
                    harness.historyRepo
                        .query(HistoryFilter(mediaType = "track"))
                        .shouldBeRight()
                        .items
                        .associateBy { it.media.ratingKey }

                imported.getValue("rk-trk-1").let { trk1 ->
                    trk1.isWatched shouldBe true
                    trk1.completionPercent shouldBe 100.0
                    trk1.streamTech.streamDecision shouldBe "transcode"
                    trk1.streamTech.hwTranscode shouldBe false
                }
                imported.getValue("rk-trk-2").let { trk2 ->
                    trk2.isWatched shouldBe true
                    trk2.completionPercent shouldBe 90.0
                }
            }
        }

        test("rejects omitted serverId with 400 ValidationError when multiple Plex servers exist and succeeds with explicit serverId") {
            createImporterHarness().use { harness ->
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-plex-1",
                            name = "Home Plex",
                            serverType = "plex",
                            machineId = "mach-1",
                            baseUrl = "http://plex-1:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                harness.serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-plex-2",
                            name = "Plex 4K",
                            serverType = "plex",
                            machineId = "mach-2",
                            baseUrl = "http://plex-2:32400",
                            createdAtMs = 2_000L,
                            updatedAtMs = 2_000L,
                        ),
                    ).shouldBeRight()

                val dbFile = harness.tempDir.resolve("tautulli-multi-plex.db")
                DriverManager.getConnection("jdbc:sqlite:${dbFile.toAbsolutePath()}").use { conn ->
                    conn.createStatement().use { stmt ->
                        createRichTautulliSchema(stmt)
                        stmt.executeUpdate("INSERT INTO users VALUES (101, 'alice', 'Alice', NULL, NULL, 1)")
                        stmt.executeUpdate(
                            "INSERT INTO session_history (id, reference_id, started, stopped, rating_key, user_id, " +
                                "user, paused_counter, player, product, platform, location, media_type, view_offset, section_id) " +
                                "VALUES (1, 1, 1700000000, 1700003600, 'rk-1', 101, 'alice', 0, 'Web', 'Plex Web', 'Web', " +
                                "'lan', 'movie', 3600000, '1')",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO session_history_metadata VALUES " +
                                "(1, 'rk-1', 'Dune', 'Dune', NULL, NULL, NULL, NULL, 2021, NULL, 3600000)",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO session_history_media_info VALUES (1, 'direct play', NULL, 'direct play', 0, 0, " +
                                "'h264', 'aac', '1080p', 'h264', 'aac', '1080p', 8000, 8000, 'mkv', 'mkv', NULL, NULL, NULL)",
                        )
                    }
                }

                // Omitted serverId with 2 Plex servers -> ValidationError
                val ambiguousErr = harness.service.import(dbFile, TautulliImportOptions(serverId = null)).shouldBeLeft()
                ambiguousErr.shouldBeInstanceOf<MiruError.ValidationError>().fieldErrors.keys shouldBe setOf("serverId")

                // Explicit serverId succeeds and imports into the selected Plex server
                val report = harness.service.import(dbFile, TautulliImportOptions(serverId = "srv-plex-2")).shouldBeRight()
                report.serverId shouldBe "srv-plex-2"
                report.historyImported shouldBe 1
            }
        }

        test("rejects crafted Tautulli SQLite databases with virtual tables or duplicate join IDs") {
            createImporterHarness().use { harness ->
                // 1. Virtual table in sqlite_master -> rejected
                val virtualTableDb = harness.tempDir.resolve("tautulli-virtual-table.db")
                DriverManager.getConnection("jdbc:sqlite:${virtualTableDb.toAbsolutePath()}").use { conn ->
                    conn.createStatement().use { stmt ->
                        createRichTautulliSchema(stmt)
                        stmt.executeUpdate("CREATE VIRTUAL TABLE evil_fts USING fts5(content)")
                    }
                }
                val vtErr = harness.service.import(virtualTableDb).shouldBeLeft()
                vtErr.shouldBeInstanceOf<MiruError.ValidationError>().message shouldContain "virtual table"

                // 2. Duplicate id in session_history_metadata (Cartesian join bomb) -> rejected
                val dupIdDb = harness.tempDir.resolve("tautulli-dup-join-id.db")
                DriverManager.getConnection("jdbc:sqlite:${dupIdDb.toAbsolutePath()}").use { conn ->
                    conn.createStatement().use { stmt ->
                        stmt.executeUpdate("CREATE TABLE users (user_id INTEGER, username TEXT)")
                        stmt.executeUpdate(
                            "CREATE TABLE session_history (id INTEGER, reference_id INTEGER, started INTEGER, stopped INTEGER, " +
                                "rating_key TEXT, user_id INTEGER, user TEXT, media_type TEXT)",
                        )
                        stmt.executeUpdate("CREATE TABLE session_history_metadata (id INTEGER, rating_key TEXT, title TEXT)")
                        stmt.executeUpdate("CREATE TABLE session_history_media_info (id INTEGER, transcode_decision TEXT)")
                        stmt.executeUpdate("INSERT INTO users VALUES (101, 'alice')")
                        stmt.executeUpdate(
                            "INSERT INTO session_history VALUES (1, 1, 1700000000, 1700001000, 'rk-1', 101, 'alice', 'movie')",
                        )
                        stmt.executeUpdate("INSERT INTO session_history_metadata VALUES (1, 'rk-1', 'Dup A')")
                        stmt.executeUpdate("INSERT INTO session_history_metadata VALUES (1, 'rk-1', 'Dup B')")
                        stmt.executeUpdate("INSERT INTO session_history_media_info VALUES (1, 'direct play')")
                    }
                }
                val dupErr = harness.service.import(dupIdDb).shouldBeLeft()
                dupErr.shouldBeInstanceOf<MiruError.ValidationError>().message shouldContain "duplicate 'id'"
            }
        }

        test("caps oversized Tautulli field strings, rejects excessive reference_id groups, and caps user counts") {
            createImporterHarness().use { harness ->
                // 1. Oversized title (> MAX_TAUTULLI_FIELD_LENGTH) is truncated cleanly
                val longTextDb = harness.tempDir.resolve("tautulli-long-field.db")
                val oversizedTitle = "A".repeat(MAX_TAUTULLI_FIELD_LENGTH + 500)
                DriverManager.getConnection("jdbc:sqlite:${longTextDb.toAbsolutePath()}").use { conn ->
                    conn.createStatement().use { stmt ->
                        createRichTautulliSchema(stmt)
                        stmt.executeUpdate("INSERT INTO users VALUES (101, 'alice', 'Alice', NULL, NULL, 1)")
                        stmt.executeUpdate(
                            "INSERT INTO session_history (id, reference_id, started, stopped, rating_key, user_id, " +
                                "user, paused_counter, player, product, platform, location, media_type, view_offset, section_id) " +
                                "VALUES (1, 1, 1700000000, 1700003600, 'rk-long', 101, 'alice', 0, 'Web', 'Plex Web', 'Web', " +
                                "'lan', 'movie', 3600000, '1')",
                        )
                    }
                    conn.prepareStatement(
                        "INSERT INTO session_history_metadata VALUES (1, 'rk-long', ?, ?, NULL, NULL, NULL, NULL, 2024, NULL, 3600000)",
                    ).use { ps ->
                        ps.setString(1, oversizedTitle)
                        ps.setString(2, oversizedTitle)
                        ps.executeUpdate()
                    }
                    conn.createStatement().use { stmt ->
                        stmt.executeUpdate(
                            "INSERT INTO session_history_media_info VALUES (1, 'direct play', NULL, 'direct play', 0, 0, " +
                                "'h264', 'aac', '1080p', 'h264', 'aac', '1080p', 8000, 8000, 'mkv', 'mkv', NULL, NULL, NULL)",
                        )
                    }
                }
                val longReport = harness.service.import(longTextDb).shouldBeRight()
                longReport.historyImported shouldBe 1
                val imported = harness.historyRepo.query(HistoryFilter()).shouldBeRight().items.single()
                imported.media.title.length shouldBe MAX_TAUTULLI_FIELD_LENGTH

                // 2. Group exceeding MAX_TAUTULLI_GROUP_SIZE rows with the same reference_id -> rejected
                val bigGroupDb = harness.tempDir.resolve("tautulli-big-group.db")
                DriverManager.getConnection("jdbc:sqlite:${bigGroupDb.toAbsolutePath()}").use { conn ->
                    conn.autoCommit = false
                    conn.createStatement().use { stmt ->
                        createRichTautulliSchema(stmt)
                        stmt.executeUpdate("INSERT INTO users VALUES (101, 'alice', 'Alice', NULL, NULL, 1)")
                    }
                    conn.prepareStatement(
                        "INSERT INTO session_history (id, reference_id, started, stopped, rating_key, user_id, user, media_type) " +
                            "VALUES (?, 99, ?, ?, 'rk-grp', 101, 'alice', 'movie')",
                    ).use { shStmt ->
                        conn.prepareStatement(
                            "INSERT INTO session_history_metadata (id, rating_key, title) VALUES (?, 'rk-grp', 'Big Group')",
                        ).use { shmStmt ->
                            conn.prepareStatement(
                                "INSERT INTO session_history_media_info (id, transcode_decision) VALUES (?, 'direct play')",
                            ).use { shmiStmt ->
                                for (i in 1..(MAX_TAUTULLI_GROUP_SIZE + 1)) {
                                    shStmt.setInt(1, i)
                                    shStmt.setLong(2, 1_700_000_000L + i * 10L)
                                    shStmt.setLong(3, 1_700_000_005L + i * 10L)
                                    shStmt.addBatch()
                                    shmStmt.setInt(1, i)
                                    shmStmt.addBatch()
                                    shmiStmt.setInt(1, i)
                                    shmiStmt.addBatch()
                                }
                                shStmt.executeBatch()
                                shmStmt.executeBatch()
                                shmiStmt.executeBatch()
                            }
                        }
                    }
                    conn.commit()
                }
                val groupErr = harness.service.import(bigGroupDb, TautulliImportOptions(dryRun = true)).shouldBeLeft()
                groupErr.shouldBeInstanceOf<MiruError.ValidationError>().message shouldContain "exceeds maximum supported row count"

                // 3. Users table exceeding MAX_TAUTULLI_USERS -> rejected
                val manyUsersDb = harness.tempDir.resolve("tautulli-many-users.db")
                DriverManager.getConnection("jdbc:sqlite:${manyUsersDb.toAbsolutePath()}").use { conn ->
                    conn.autoCommit = false
                    conn.createStatement().use { stmt -> createRichTautulliSchema(stmt) }
                    conn.prepareStatement("INSERT INTO users (user_id, username) VALUES (?, ?)").use { ps ->
                        for (i in 1..(MAX_TAUTULLI_USERS + 1)) {
                            ps.setInt(1, i)
                            ps.setString(2, "user-$i")
                            ps.addBatch()
                        }
                        ps.executeBatch()
                    }
                    conn.commit()
                }
                val usersErr = harness.service.import(manyUsersDb, TautulliImportOptions(dryRun = true)).shouldBeLeft()
                usersErr.shouldBeInstanceOf<MiruError.ValidationError>().message shouldContain "maximum supported user count"
            }
        }

        test("imports Plex Live TV SQLite rows with live=1 and media_type=episode as live_tv with zero completionPercent") {
            createImporterHarness().use { harness ->
                val dbWithShmLive = harness.tempDir.resolve("tautulli-live-tv-shm.db")
                DriverManager.getConnection("jdbc:sqlite:${dbWithShmLive.toAbsolutePath()}").use { conn ->
                    conn.createStatement().use { stmt ->
                        createRichTautulliSchema(stmt)
                        stmt.executeUpdate("ALTER TABLE session_history_metadata ADD COLUMN live INTEGER")
                        stmt.executeUpdate("INSERT INTO users VALUES (101, 'alice', 'Alice', NULL, NULL, 1)")

                        stmt.executeUpdate(
                            "INSERT INTO session_history VALUES " +
                                "(1, 801, 1700000000, 1700000600, 'rk-live-long', 101, 'alice', '10.0.0.1', 0, " +
                                "'Apple TV', 'Plex', 'tvOS', 'atv-1', 'lan', 'episode', 1800000, NULL), " +
                                "(2, 802, 1700001000, 1700001010, 'rk-live-short', 101, 'alice', '10.0.0.1', 0, " +
                                "'Apple TV', 'Plex', 'tvOS', 'atv-1', 'lan', 'episode', 1800000, NULL), " +
                                "(3, 900, 1700002000, 1700002200, 'rk-live-grp', 101, 'alice', '10.0.0.1', 0, " +
                                "'Apple TV', 'Plex', 'tvOS', 'atv-1', 'lan', 'episode', 600000, NULL), " +
                                "(4, 900, 1700002250, 1700002550, 'rk-live-grp', 101, 'alice', '10.0.0.1', 0, " +
                                "'Apple TV', 'Plex', 'tvOS', 'atv-1', 'lan', 'episode', 1200000, NULL), " +
                                "(5, 803, 1700005000, 1700006800, 'rk-vod-ep', 101, 'alice', '10.0.0.1', 0, " +
                                "'Apple TV', 'Plex', 'tvOS', 'atv-1', 'lan', 'episode', 1800000, '2')",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO session_history_metadata VALUES " +
                                "(1, 'rk-live-long', 'Evening News', 'NBC - Evening News', " +
                                "NULL, 'NBC', NULL, NULL, 2025, NULL, 1800000, 1), " +
                                "(2, 'rk-live-short', 'Weather', 'NBC - Weather', " +
                                "NULL, 'NBC', NULL, NULL, 2025, NULL, 1800000, 1), " +
                                "(3, 'rk-live-grp', 'Live Match', 'ESPN - Live Match', " +
                                "NULL, 'ESPN', NULL, NULL, 2025, NULL, 3600000, 1), " +
                                "(4, 'rk-live-grp', 'Live Match', 'ESPN - Live Match', " +
                                "NULL, 'ESPN', NULL, NULL, 2025, NULL, 3600000, 0), " +
                                "(5, 'rk-vod-ep', 'Pilot', 'Show - Pilot', 'Season 1', 'Show', 1, 1, 2025, NULL, 1800000, 0)",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO session_history_media_info (id, transcode_decision) VALUES " +
                                "(1, 'direct play'), (2, 'direct play'), (3, 'direct play'), (4, 'direct play'), (5, 'direct play')",
                        )
                    }
                }

                val report = harness.service.import(dbWithShmLive).shouldBeRight()
                report.historyImported shouldBe 4

                val items =
                    harness.historyRepo
                        .query(HistoryFilter(limit = 10))
                        .shouldBeRight()
                        .items
                        .associateBy { it.media.ratingKey }

                items.getValue("rk-live-long").let { item ->
                    item.media.mediaType shouldBe "live_tv"
                    item.completionPercent shouldBe 0.0
                    item.isWatched shouldBe true
                }
                items.getValue("rk-live-short").let { item ->
                    item.media.mediaType shouldBe "live_tv"
                    item.completionPercent shouldBe 0.0
                    item.isWatched shouldBe false
                }
                items.getValue("rk-live-grp").let { item ->
                    item.media.mediaType shouldBe "live_tv"
                    item.completionPercent shouldBe 0.0
                    item.isWatched shouldBe true
                }
                items.getValue("rk-vod-ep").let { item ->
                    item.media.mediaType shouldBe "episode"
                    item.completionPercent shouldBe 100.0
                    item.isWatched shouldBe true
                }
            }
        }

        test("reads optional live column from session_history when absent on session_history_metadata") {
            createImporterHarness().use { harness ->
                val dbWithShLive = harness.tempDir.resolve("tautulli-live-tv-sh.db")
                DriverManager.getConnection("jdbc:sqlite:${dbWithShLive.toAbsolutePath()}").use { conn ->
                    conn.createStatement().use { stmt ->
                        createRichTautulliSchema(stmt)
                        stmt.executeUpdate("ALTER TABLE session_history ADD COLUMN live INTEGER")
                        stmt.executeUpdate("INSERT INTO users VALUES (101, 'alice', 'Alice', NULL, NULL, 1)")
                        stmt.executeUpdate(
                            "INSERT INTO session_history VALUES (1, 950, 1700000000, 1700000600, 'rk-sh-live', 101, " +
                                "'alice', '10.0.0.1', 0, 'Web', 'Plex Web', 'Web', 'w-1', 'lan', 'episode', 1800000, NULL, 1)",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO session_history_metadata VALUES (1, 'rk-sh-live', 'Morning Show', " +
                                "'CBS - Morning Show', NULL, 'CBS', NULL, NULL, 2025, NULL, 1800000)",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO session_history_media_info (id, transcode_decision) VALUES (1, 'direct play')",
                        )
                    }
                }

                harness.service.import(dbWithShLive).shouldBeRight().historyImported shouldBe 1
                val stored = harness.historyRepo.query(HistoryFilter(limit = 10)).shouldBeRight().items.single()
                stored.media.mediaType shouldBe "live_tv"
                stored.completionPercent shouldBe 0.0
                stored.isWatched shouldBe true
            }
        }

        test("skips GROUP BY validation on PK and unique-indexed tables while preserving duplicate detection on unindexed tables") {
            createImporterHarness().use { harness ->
                // Single-column UNIQUE index on id without PK still passes
                val uniqueIdxDb = harness.tempDir.resolve("tautulli-unique-idx.db")
                DriverManager.getConnection("jdbc:sqlite:${uniqueIdxDb.toAbsolutePath()}").use { conn ->
                    conn.createStatement().use { stmt ->
                        stmt.executeUpdate("CREATE TABLE users (user_id INTEGER, username TEXT)")
                        stmt.executeUpdate(
                            "CREATE TABLE session_history (id INTEGER, reference_id INTEGER, started INTEGER, stopped INTEGER, " +
                                "rating_key TEXT, user_id INTEGER, user TEXT, media_type TEXT)",
                        )
                        stmt.executeUpdate("CREATE UNIQUE INDEX idx_sh_unique_id ON session_history (id)")
                        stmt.executeUpdate("CREATE TABLE session_history_metadata (id INTEGER PRIMARY KEY, title TEXT)")
                        stmt.executeUpdate("CREATE TABLE session_history_media_info (id INTEGER PRIMARY KEY, video_decision TEXT)")
                        stmt.executeUpdate("INSERT INTO users VALUES (1, 'alice')")
                        stmt.executeUpdate(
                            "INSERT INTO session_history VALUES (1, 1, 1700000000, 1700000900, 'rk-1', 1, 'alice', 'movie')",
                        )
                        stmt.executeUpdate("INSERT INTO session_history_metadata VALUES (1, 'Unique Index Movie')")
                        stmt.executeUpdate("INSERT INTO session_history_media_info VALUES (1, 'direct play')")
                    }
                }
                harness.service.import(uniqueIdxDb).shouldBeRight().historyImported shouldBe 1

                // Composite PK and partial unique index are NOT trusted; duplicates in session_history_metadata fail cleanly
                val dupPartialDb = harness.tempDir.resolve("tautulli-partial-dup.db")
                DriverManager.getConnection("jdbc:sqlite:${dupPartialDb.toAbsolutePath()}").use { conn ->
                    conn.createStatement().use { stmt ->
                        stmt.executeUpdate("CREATE TABLE users (user_id INTEGER, username TEXT)")
                        stmt.executeUpdate(
                            "CREATE TABLE session_history (id INTEGER, extra INTEGER, reference_id INTEGER, started INTEGER, " +
                                "stopped INTEGER, rating_key TEXT, user_id INTEGER, user TEXT, media_type TEXT, PRIMARY KEY (id, extra))",
                        )
                        stmt.executeUpdate("CREATE TABLE session_history_metadata (id INTEGER, title TEXT)")
                        stmt.executeUpdate("CREATE UNIQUE INDEX idx_shm_partial ON session_history_metadata (id) WHERE id > 100")
                        stmt.executeUpdate("CREATE TABLE session_history_media_info (id INTEGER, video_decision TEXT)")
                        stmt.executeUpdate("INSERT INTO session_history_metadata VALUES (5, 'First'), (5, 'Dup')")
                        stmt.executeUpdate("INSERT INTO session_history_media_info VALUES (7, 'a'), (7, 'b')")
                    }
                }
                val err = TautulliSqliteReader.open(dupPartialDb).shouldBeLeft()
                err.message shouldContain "session_history_metadata"
            }
        }

        test("groups interleaved cross-row reference_ids contiguously in ascending group and id order via narrow CTE") {
            createImporterHarness().use { harness ->
                val groupedDb = harness.tempDir.resolve("tautulli-interleaved-refs.db")
                DriverManager.getConnection("jdbc:sqlite:${groupedDb.toAbsolutePath()}").use { conn ->
                    conn.createStatement().use { stmt ->
                        createRichTautulliSchema(stmt)
                        stmt.executeUpdate("INSERT INTO users VALUES (101, 'alice', 'Alice', NULL, NULL, 1)")
                        val rows =
                            listOf(
                                Triple(1, 10, 1700000100),
                                Triple(2, 2, 1700001000),
                                Triple(3, 10, 1700000200),
                                Triple(4, null, 1700002000),
                                Triple(5, 2, 1700001100),
                                Triple(10, 10, 1700000300),
                            )
                        for ((id, refId, started) in rows) {
                            val refSql = refId?.toString() ?: "NULL"
                            stmt.executeUpdate(
                                "INSERT INTO session_history VALUES ($id, $refSql, $started, ${started + 300}, 'rk-$id', 101, " +
                                    "'alice', '10.0.0.1', 0, 'Web', 'Plex Web', 'Web', 'w-1', 'lan', 'movie', 600000, '1')",
                            )
                            stmt.executeUpdate(
                                "INSERT INTO session_history_metadata VALUES ($id, 'rk-$id', 'Title $id', 'Title $id', " +
                                    "NULL, NULL, NULL, NULL, 2024, NULL, 600000)",
                            )
                            stmt.executeUpdate(
                                "INSERT INTO session_history_media_info (id, transcode_decision) VALUES ($id, 'direct play')",
                            )
                        }
                    }
                }
                val streamedIds = mutableListOf<Long>()
                TautulliSqliteReader.open(groupedDb).shouldBeRight().use { session ->
                    session
                        .streamHistoryGrouped(
                            warnings = mutableListOf(),
                            onRowProgress = { _, _ -> },
                        ) { row ->
                            streamedIds += row.id
                            arrow.core.Either.Right(Unit)
                        }.shouldBeRight()
                }
                // Effective group keys: id=2->2, id=5->2, id=4->4, id=1->10, id=3->10, id=10->10
                streamedIds shouldBe listOf(2L, 5L, 4L, 1L, 3L, 10L)

                // Table-constraint PRIMARY KEY ("id" DESC) must fall back to full ORDER BY rather than INTEGER PRIMARY KEY fast path
                val descPkDb = harness.tempDir.resolve("tautulli-pk-desc-table-constraint.db")
                DriverManager.getConnection("jdbc:sqlite:${descPkDb.toAbsolutePath()}").use { conn ->
                    conn.createStatement().use { stmt ->
                        stmt.executeUpdate("CREATE TABLE users (user_id INTEGER, username TEXT)")
                        stmt.executeUpdate(
                            "CREATE TABLE session_history (id INTEGER, reference_id INTEGER, started INTEGER, stopped INTEGER, " +
                                "rating_key TEXT, user_id INTEGER, user TEXT, media_type TEXT, PRIMARY KEY (\"id\" DESC))",
                        )
                        stmt.executeUpdate("CREATE TABLE session_history_metadata (id INTEGER PRIMARY KEY, title TEXT)")
                        stmt.executeUpdate("CREATE TABLE session_history_media_info (id INTEGER PRIMARY KEY, video_decision TEXT)")
                        stmt.executeUpdate("INSERT INTO session_history VALUES (1, 10, 100, 200, 'rk-1', 1, 'a', 'movie')")
                        stmt.executeUpdate("INSERT INTO session_history VALUES (2, 2, 110, 210, 'rk-2', 1, 'a', 'movie')")
                        stmt.executeUpdate("INSERT INTO session_history VALUES (5, 2, 120, 220, 'rk-5', 1, 'a', 'movie')")
                        stmt.executeUpdate("INSERT INTO session_history VALUES (10, 10, 130, 230, 'rk-10', 1, 'a', 'movie')")
                        stmt.executeUpdate("INSERT INTO session_history_metadata VALUES (1, 'A'), (2, 'B'), (5, 'C'), (10, 'D')")
                        stmt.executeUpdate(
                            "INSERT INTO session_history_media_info VALUES (1, 'direct play'), (2, 'direct play'), " +
                                "(5, 'direct play'), (10, 'direct play')",
                        )
                    }
                }
                val descStreamedIds = mutableListOf<Long>()
                TautulliSqliteReader.open(descPkDb).shouldBeRight().use { session ->
                    session
                        .streamHistoryGrouped(
                            warnings = mutableListOf(),
                            onRowProgress = { _, _ -> },
                        ) { row ->
                            descStreamedIds += row.id
                            arrow.core.Either.Right(Unit)
                        }.shouldBeRight()
                }
                descStreamedIds shouldBe listOf(2L, 5L, 1L, 10L)
            }
        }
    })
