package app.hononeko.miru.persistence

import app.hononeko.miru.adapter.ActiveStreamSnapshot
import app.hononeko.miru.adapter.MediaType
import app.hononeko.miru.adapter.PlaybackState
import app.hononeko.miru.adapter.StreamDecision
import app.hononeko.miru.adapter.StreamLocation
import app.hononeko.miru.adapter.StreamMedia
import app.hononeko.miru.adapter.StreamPlayer
import app.hononeko.miru.adapter.StreamTechnicalInfo
import app.hononeko.miru.adapter.StreamUser
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.config.SessionConfig
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.HistoryFilter
import app.hononeko.miru.persistence.model.MediaItemCacheRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.exposed.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.session.ReconcileTrigger
import app.hononeko.miru.session.event.SessionEvent
import app.hononeko.miru.session.SessionStateEngine
import arrow.core.right
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import java.nio.file.Files
import java.nio.file.Path
import app.hononeko.miru.persistence.port.DatabaseDialect

class SqliteRepositoryTest :
    FunSpec({
        var tempDir: Path? = null
        var handle: DatabaseHandle? = null

        fun requireHandle(): DatabaseHandle = checkNotNull(handle) { "SQLite handle not initialized" }

        beforeSpec {
            val dir = Files.createTempDirectory("miru-sqlite-test-")
            tempDir = dir
            val dbPath = dir.resolve("nested/miru.db")
            handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath.toString())).shouldBeRight()
        }

        afterSpec {
            handle?.close()
            tempDir?.toFile()?.deleteRecursively()
        }

        test("enables WAL mode, foreign keys, and passes DatabaseReadinessCheck") {
            val db = requireHandle()
            db.dialect shouldBe DatabaseDialect.SQLITE

            db.dataSource.connection.use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.executeQuery("PRAGMA journal_mode").use { rs ->
                        rs.next() shouldBe true
                        rs.getString(1).lowercase() shouldBe "wal"
                    }
                    stmt.executeQuery("PRAGMA foreign_keys").use { rs ->
                        rs.next() shouldBe true
                        rs.getInt(1) shouldBe 1
                    }
                    stmt.executeQuery("PRAGMA synchronous").use { rs ->
                        rs.next() shouldBe true
                        rs.getInt(1) shouldBe 1
                    }
                    stmt.executeQuery("PRAGMA busy_timeout").use { rs ->
                        rs.next() shouldBe true
                        rs.getInt(1) shouldBe 5000
                    }
                }
            }

            DatabaseReadinessCheck(db.dataSource).check().shouldBeRight()
        }

        test("returns PersistenceError when readiness check runs against closed pool and on blank sqlite path") {
            val emptyPathResult = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite("   "))
            emptyPathResult.shouldBeLeft()

            val ephemeral = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(":memory:")).shouldBeRight()
            ephemeral.close()
            DatabaseReadinessCheck(ephemeral.dataSource).check().shouldBeLeft()
        }

        test("buildHikariConfig configures PostgreSQL and SQLite driver and pool tuning defaults") {
            val hikari =
                DatabaseFactory.buildHikariConfig(
                    DatabaseConfig.Postgres(
                        url = "jdbc:postgresql://db.local:5432/miru",
                        user = "miru",
                        password = "secret",
                        maxPoolSize = 8,
                    ),
                )
            hikari.poolName shouldBe "miru-postgres"
            hikari.driverClassName shouldBe "org.postgresql.Driver"
            hikari.jdbcUrl shouldBe "jdbc:postgresql://db.local:5432/miru"
            hikari.username shouldBe "miru"
            hikari.password shouldBe "secret"
            hikari.maximumPoolSize shouldBe 8
            hikari.minimumIdle shouldBe 2
            hikari.keepaliveTime shouldBe 300_000L
            hikari.dataSourceProperties.getProperty("ApplicationName") shouldBe "miru-postgres"
            hikari.dataSourceProperties.getProperty("tcpKeepAlive") shouldBe "true"
            hikari.dataSourceProperties.getProperty("connectTimeout") shouldBe "10"
            hikari.dataSourceProperties.getProperty("reWriteBatchedInserts") shouldBe "true"

            val sqliteWriter = DatabaseFactory.buildHikariConfig(DatabaseConfig.Sqlite(":memory:"))
            sqliteWriter.maximumPoolSize shouldBe 1
            sqliteWriter.dataSourceProperties.getProperty("transaction_mode") shouldBe "IMMEDIATE"
        }

        test("V8 marks existing SSO accounts AUTO only when their links are all email matches") {
            val dir = Files.createTempDirectory("miru-sqlite-link-mode-")
            try {
                assertMediaUserLinkModeBackfill(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString()))
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("V16 and V17 index the plays and library items an existing database already has") {
            val dir = Files.createTempDirectory("miru-sqlite-query-indexes-")
            try {
                assertQueryIndexesBuildOverExistingRows(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString()))
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("V83 hot and partial indexes eliminate sequential scans on SQLite query plans") {
            val dir = Files.createTempDirectory("miru-sqlite-hot-plans-")
            try {
                assertHotIndexQueryPlans(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString()))
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("V41 backfills deterministic unique slugs for existing media servers") {
            val dir = Files.createTempDirectory("miru-sqlite-server-slug-")
            try {
                assertMediaServerSlugBackfill(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString()))
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("V50 backfills Star Schema dimensions cleanly when upgrading from V44") {
            val dir = Files.createTempDirectory("miru-sqlite-star-schema-upgrade-")
            try {
                assertStarSchemaUpgradeFromV44(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString()))
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("V59 backfills Canonical Media Graph cleanly when upgrading from V56") {
            val dir = Files.createTempDirectory("miru-sqlite-media-graph-upgrade-")
            try {
                assertMediaGraphUpgradeFromV56(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString()))
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("V60 resets metadata_synced_at_ms only for unenriched episodes when upgrading from V59") {
            val dir = Files.createTempDirectory("miru-sqlite-episode-meta-upgrade-")
            try {
                assertEpisodeMetadataResetUpgradeFromV59(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString()))
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("V61 creates server_excluded_libraries with composite PK and cascade delete when upgrading from V60") {
            val dir = Files.createTempDirectory("miru-sqlite-excluded-libraries-upgrade-")
            try {
                assertServerExcludedLibrariesUpgradeFromV60(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString()))
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("V62 creates library_bundles and library_bundle_members with unique member PK and cascade delete from V61") {
            val dir = Files.createTempDirectory("miru-sqlite-library-bundles-upgrade-")
            try {
                assertLibraryBundlesUpgradeFromV61(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString()))
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("V63 and V64 index secondary GUIDs and merge split cross-server media entities from V62") {
            val dir = Files.createTempDirectory("miru-sqlite-media-graph-reconcile-")
            try {
                assertMediaGraphReconciliationUpgradeFromV62(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString()))
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("V84 normalizes transcode_causes and section_keys_json and maintains has_enriched_metadata from V83") {
            val dir = Files.createTempDirectory("miru-sqlite-schema-normalization-")
            try {
                assertSchemaNormalizationUpgradeFromV83(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString()))
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("V94 and V95 backfill link_source and server_id non-destructively and enforce partial unique index from V93") {
            val dir = Files.createTempDirectory("miru-sqlite-self-link-upgrade-")
            try {
                assertSelfServiceAccountLinkingUpgradeFromV93(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString()))
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("plans unscoped stats, library access checks and stale media plays on the query indexes") {
            val db = requireHandle()

            fun plan(sql: String): String =
                db.dataSource.connection.use { conn ->
                    conn.createStatement().use { stmt ->
                        stmt.executeQuery("EXPLAIN QUERY PLAN $sql").use { rs ->
                            buildList { while (rs.next()) add(rs.getString("detail")) }.joinToString("\n")
                        }
                    }
                }

            // The shape of the default history page: read in order from the index, with no sort
            val historyPage = plan("SELECT * FROM playback_history WHERE 1 ORDER BY stopped_at_ms DESC, id ASC LIMIT 50 OFFSET 50")
            historyPage shouldContain "USING INDEX idx_playback_history_stopped_at"
            historyPage shouldNotContain "TEMP B-TREE"
            // The shapes of the unscoped overview, heatmap and client stats reads
            plan(
                "SELECT user_id, media_dim_id FROM playback_history WHERE stopped_at_ms >= 1 ORDER BY stopped_at_ms ASC, id ASC",
            ) shouldContain "USING INDEX idx_playback_history_stopped_at"
            plan(
                "SELECT stopped_at_ms, watched_duration_sec FROM playback_history WHERE stopped_at_ms >= 1 AND stopped_at_ms <= 2",
            ) shouldContain "USING COVERING INDEX idx_playback_history_stopped_dims"
            plan(
                "SELECT server_id, rating_key FROM playback_history " +
                    "WHERE is_watched = 1 AND stopped_at_ms >= 1 AND stopped_at_ms <= 2 " +
                    "GROUP BY server_id, rating_key HAVING COUNT(*) >= 2",
            ) shouldContain "USING COVERING INDEX idx_playback_history_watched_rewatch"
            plan(
                "SELECT server_id, rating_key FROM playback_history " +
                    "WHERE user_id = 'u-1' AND is_watched = 1 AND stopped_at_ms >= 1 " +
                    "GROUP BY server_id, rating_key HAVING COUNT(*) >= 2",
            ) shouldContain "USING COVERING INDEX idx_playback_history_user_watched_rewatch"
            val sectionFallbackPlan =
                plan(
                    "SELECT DISTINCT m.server_id, m.library_section_key " +
                        "FROM history_media_dim m INNER JOIN playback_history p ON p.media_dim_id = m.id " +
                        "WHERE m.rating_key = 'rk-1'",
                )
            sectionFallbackPlan shouldContain "idx_history_media_dim_rating_key"
            sectionFallbackPlan shouldContain "USING COVERING INDEX idx_playback_history_media_stopped"
            plan("SELECT server_id, section_key FROM media_items_cache WHERE rating_key = 'rk-1'") shouldContain
                "USING COVERING INDEX idx_media_items_cache_rating_key"
            // The plays that the stale media report aggregates per item, read in rating key order from the index alone
            val stalePlays =
                plan(
                    "SELECT rating_key, COUNT(*) AS play_count, MAX(stopped_at_ms) AS last_played_at_ms " +
                        "FROM playback_history WHERE server_id = 'srv-1' GROUP BY rating_key",
                )
            stalePlays shouldContain "USING COVERING INDEX idx_playback_history_server_rating_stopped"
            stalePlays shouldNotContain "TEMP B-TREE"
        }

        test("findSectionKeysByRatingKey prefers live cache per server and falls back to history and active sessions") {
            val db = requireHandle()
            val servers = ExposedMediaServerRepository(db)
            val users = ExposedUserRepository(db)
            val library = ExposedLibraryRepository(db)
            val history = ExposedPlaybackHistoryRepository(db)
            val sessions = ExposedActiveSessionRepository(db)

            library.findSectionKeysByRatingKey("   ").shouldBeRight() shouldBe emptySet()

            servers
                .upsert(
                    MediaServerRecord(
                        id = "srv-rk",
                        name = "RK Plex",
                        serverType = "PLEX",
                        machineId = "mach-rk",
                        baseUrl = "http://plex.rk:32400",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()
            users
                .upsert(
                    UserRecord(
                        id = "u-rk",
                        serverId = "srv-rk",
                        externalUserId = "rk-ext-1",
                        username = "rkuser",
                        createdAtMs = 1_000L,
                        updatedAtMs = 1_000L,
                    ),
                ).shouldBeRight()

            library
                .upsertMediaItems(
                    listOf(
                        MediaItemCacheRecord(
                            serverId = "srv-rk",
                            ratingKey = "rk-shared",
                            sectionKey = "sec-cache",
                            mediaType = "movie",
                            title = "Cached Movie",
                            addedAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ),
                ).shouldBeRight()

            history
                .insert(
                    PlaybackHistoryRecord(
                        id = "hist-rk-1",
                        serverId = "srv-rk",
                        userId = "u-rk",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "rk-shared",
                                mediaType = "movie",
                                title = "History Movie",
                                librarySectionKey = "sec-history",
                                durationMs = 120_000L,
                            ),
                        viewOffsetMs = 60_000L,
                        watchedDurationSec = 60,
                        completionPercent = 50.0,
                        isWatched = false,
                        streamTech = StreamTechRecord(streamDecision = "direct_play"),
                        player = PlayerRecord(playerName = "Web"),
                        startedAtMs = 1_000L,
                        stoppedAtMs = 61_000L,
                    ),
                ).shouldBeRight()

            sessions
                .upsert(
                    ActiveSessionRecord(
                        serverId = "srv-rk",
                        sessionKey = "sess-rk-1",
                        userId = "u-rk",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "rk-shared",
                                mediaType = "movie",
                                title = "Active Movie",
                                librarySectionKey = "sec-session",
                                durationMs = 120_000L,
                            ),
                        viewOffsetMs = 10_000L,
                        state = "playing",
                        streamTech = StreamTechRecord(streamDecision = "direct_play"),
                        player = PlayerRecord(playerName = "Web"),
                        startedAtMs = 2_000L,
                        lastSeenAtMs = 2_500L,
                    ),
                ).shouldBeRight()

            history
                .insert(
                    PlaybackHistoryRecord(
                        id = "hist-rk-archived",
                        serverId = "srv-rk",
                        userId = "u-rk",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "rk-archived",
                                mediaType = "movie",
                                title = "Archived Movie",
                                librarySectionKey = "sec-history",
                                durationMs = 120_000L,
                            ),
                        viewOffsetMs = 60_000L,
                        watchedDurationSec = 60,
                        completionPercent = 50.0,
                        isWatched = false,
                        streamTech = StreamTechRecord(streamDecision = "direct_play"),
                        player = PlayerRecord(playerName = "Web"),
                        startedAtMs = 1_000L,
                        stoppedAtMs = 61_000L,
                    ),
                ).shouldBeRight()

            sessions
                .upsert(
                    ActiveSessionRecord(
                        serverId = "srv-rk",
                        sessionKey = "sess-rk-archived",
                        userId = "u-rk",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "rk-archived",
                                mediaType = "movie",
                                title = "Archived Active Movie",
                                librarySectionKey = "sec-session",
                                durationMs = 120_000L,
                            ),
                        viewOffsetMs = 10_000L,
                        state = "playing",
                        streamTech = StreamTechRecord(streamDecision = "direct_play"),
                        player = PlayerRecord(playerName = "Web"),
                        startedAtMs = 2_000L,
                        lastSeenAtMs = 2_500L,
                    ),
                ).shouldBeRight()

            val cachedSections = library.findSectionKeysByRatingKey("rk-shared").shouldBeRight()
            cachedSections shouldContainExactlyInAnyOrder listOf("srv-rk" to "sec-cache")

            val archivedSections = library.findSectionKeysByRatingKey("rk-archived").shouldBeRight()
            archivedSections shouldContainExactlyInAnyOrder
                listOf(
                    "srv-rk" to "sec-history",
                    "srv-rk" to "sec-session",
                )
        }

        test("two separate SQLite DatabaseHandle processes finalizing the same active session write exactly one play") {
            val dir = Files.createTempDirectory("miru-sqlite-multi-proc-")
            val dbPath = dir.resolve("shared.db").toString()
            val handleA = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            val handleB = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            try {
                ExposedMediaServerRepository(handleA)
                    .upsert(
                        MediaServerRecord(
                            id = "srv-mp",
                            name = "Shared Plex",
                            serverType = "plex",
                            machineId = "mach-mp",
                            baseUrl = "http://plex.local:32400",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                var nowMs = 10_000L
                val engineA =
                    SessionStateEngine(
                        serverIdProvider = { "srv-mp".right() },
                        userRepository = ExposedUserRepository(handleA),
                        activeSessionRepository = ExposedActiveSessionRepository(handleA),
                        playbackHistoryRepository = ExposedPlaybackHistoryRepository(handleA),
                        config = SessionConfig(minPlayDurationSeconds = 30),
                        clock = { nowMs },
                    )
                val engineB =
                    SessionStateEngine(
                        serverIdProvider = { "srv-mp".right() },
                        userRepository = ExposedUserRepository(handleB),
                        activeSessionRepository = ExposedActiveSessionRepository(handleB),
                        playbackHistoryRepository = ExposedPlaybackHistoryRepository(handleB),
                        config = SessionConfig(minPlayDurationSeconds = 30),
                        clock = { nowMs },
                    )

                val playSnap =
                    ActiveStreamSnapshot(
                        sessionId = "plex-mp-1",
                        sessionKey = "mp-10",
                        state = PlaybackState.PLAYING,
                        viewOffsetMs = 10_000L,
                        media =
                            StreamMedia(
                                ratingKey = "mov-mp",
                                mediaType = MediaType.MOVIE,
                                title = "Shared",
                                durationMs = 1_000_000L,
                            ),
                        user = StreamUser(externalId = "1", username = "alice"),
                        player =
                            StreamPlayer(
                                machineIdentifier = "p-1",
                                product = "Plex Web",
                                location = StreamLocation.LAN,
                                isLocal = true,
                            ),
                        technical = StreamTechnicalInfo(decision = StreamDecision.DIRECT_PLAY),
                    )
                engineA.reconcile(listOf(playSnap), ReconcileTrigger.NOTIFICATION).shouldBeRight()
                engineB.recoverFromPersistence().shouldBeRight()

                nowMs = 100_000L
                val stopSnap = listOf(playSnap.copy(state = PlaybackState.STOPPED, viewOffsetMs = 500_000L))
                val stopped =
                    coroutineScope {
                        listOf(
                            async(Dispatchers.IO) { engineA.reconcile(stopSnap, ReconcileTrigger.NOTIFICATION) },
                            async(Dispatchers.IO) { engineB.reconcile(stopSnap, ReconcileTrigger.NOTIFICATION) },
                        ).awaitAll()
                    }.flatMap { it.shouldBeRight() }.filterIsInstance<SessionEvent.SessionStopped>()

                stopped shouldHaveSize 1
                ExposedPlaybackHistoryRepository(handleA).query(HistoryFilter(serverId = "srv-mp")).shouldBeRight().totalCount shouldBe 1L
            } finally {
                handleB.close()
                handleA.close()
                dir.toFile().deleteRecursively()
            }
        }

        include(libraryExclusionContractSpec { requireHandle() })
        include(libraryBundleContractSpec { requireHandle() })
        include(referenceSnapshotContractSpec { requireHandle() })
        include(statsCacheContractSpec { requireHandle() })
        include(limitBoundaryContractSpec { requireHandle() })
        include(transactionRunnerContractSpec { requireHandle() })
    })
