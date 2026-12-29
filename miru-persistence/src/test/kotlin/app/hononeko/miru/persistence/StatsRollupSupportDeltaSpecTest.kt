package app.hononeko.miru.persistence

import app.hononeko.miru.analytics.rollup.rollupUtcDay
import app.hononeko.miru.analytics.rollup.rollupUtcMonth
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackWriteRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.exposed.isSparseUpgradeRowUpdated
import app.hononeko.miru.persistence.model.DuplicateRemovalSpec
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryUpgrade
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.TopMediaRankingStrategy
import app.hononeko.miru.persistence.model.TopMediaSortMetric
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.rollup.RebuildStartAction
import app.hononeko.miru.persistence.rollup.STATS_ROLLUP_VERSION
import app.hononeko.miru.persistence.rollup.StatsQueryScope
import app.hononeko.miru.persistence.rollup.StatsRollupDeltaBatch
import app.hononeko.miru.persistence.rollup.beginOrResumeRollupRebuildInTransaction
import app.hononeko.miru.persistence.rollup.isStatsRollupStateInSync
import app.hononeko.miru.persistence.rollup.processRollupRebuildChunkInTransaction
import app.hononeko.miru.persistence.rollup.queryDailyPlaybackRollup
import app.hononeko.miru.persistence.rollup.queryMostRewatched
import app.hononeko.miru.persistence.rollup.queryTopMediaRollup
import app.hononeko.miru.persistence.table.StatsRollupStateTable
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.assertSoftly
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.booleans.shouldBeTrue
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.shouldBe
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.sql.Connection
import java.sql.Statement
import java.time.Instant
import java.time.LocalDate

class StatsRollupSupportDeltaSpecTest :
    FunSpec({
        test("parameterized applyRollupDeltas inserts, accumulates, decrements, and prunes zeroed rollup rows") {
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(":memory:")).shouldBeRight()
            try {
                val serverRepo = ExposedMediaServerRepository(handle.database, handle.readDatabase)
                val userRepo = ExposedUserRepository(handle.database, handle.readDatabase)
                val writeRepo = ExposedPlaybackWriteRepository(handle.database, handle.readDatabase)

                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-rollup",
                            slug = "srv-rollup",
                            name = "Rollup Plex",
                            serverType = "PLEX",
                            baseUrl = "http://localhost:32400",
                            machineId = "mach-rollup",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                userRepo
                    .upsert(
                        UserRecord(
                            id = "user-rollup",
                            serverId = "srv-rollup",
                            externalUserId = "ext-1",
                            username = "alice",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                val play1 =
                    PlaybackHistoryRecord(
                        id = "play-1",
                        serverId = "srv-rollup",
                        userId = "user-rollup",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "rk-movie-1",
                                mediaType = "movie",
                                title = "Blade Runner",
                                year = 1982,
                                durationMs = 7_000_000L,
                                librarySectionKey = "1",
                            ),
                        viewOffsetMs = 6_500_000L,
                        watchedDurationSec = 6_500,
                        completionPercent = 92.8,
                        isWatched = true,
                        streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                        player = PlayerRecord(playerName = "Apple TV", playerPlatform = "tvOS"),
                        startedAtMs = 1_700_000_000_000L,
                        stoppedAtMs = 1_700_006_500_000L,
                    )
                val play2 =
                    play1.copy(
                        id = "play-2",
                        watchedDurationSec = 3_500,
                        startedAtMs = 1_700_010_000_000L,
                        stoppedAtMs = 1_700_013_500_000L,
                    )

                // Insert two plays on the same UTC day and movie key -> rollups accumulate.
                writeRepo.insert(play1).shouldBeRight()
                writeRepo.insert(play2).shouldBeRight()

                val day = rollupUtcDay(play1.stoppedAtMs)
                val month = rollupUtcMonth(play1.stoppedAtMs)
                val year = LocalDate.ofEpochDay(day).year

                fun countDaily(): Pair<Long, Long>? =
                    transaction(handle.database) {
                        val jdbc = connection.connection as Connection
                        buildSql {
                            append("SELECT play_count, watch_duration_sec FROM daily_playback_rollups WHERE utc_day = ")
                            param(day)
                            append(" AND server_id = ")
                            param("srv-rollup")
                            append(" AND user_id = ")
                            param("user-rollup")
                        }.query(jdbc) { rs ->
                            if (rs.next()) rs.getLong(1) to rs.getLong(2) else null
                        }
                    }

                fun countMonthlyMedia(): Pair<Long, Long>? =
                    transaction(handle.database) {
                        val jdbc = connection.connection as Connection
                        buildSql {
                            append(
                                "SELECT play_count, completed_plays FROM monthly_media_rollups WHERE utc_month = ",
                            )
                            param(month)
                            append(" AND server_id = ")
                            param("srv-rollup")
                            append(" AND user_id = ")
                            param("user-rollup")
                        }.query(jdbc) { rs ->
                            if (rs.next()) rs.getLong(1) to rs.getLong(2) else null
                        }
                    }

                fun countYearlyMedia(): Long =
                    transaction(handle.database) {
                        val jdbc = connection.connection as Connection
                        buildSql {
                            append("SELECT COALESCE(SUM(play_count), 0) FROM yearly_media_rollups WHERE utc_year = ")
                            param(year)
                            append(" AND server_id = ")
                            param("srv-rollup")
                        }.query(jdbc) { rs ->
                            if (rs.next()) rs.getLong(1) else 0L
                        }
                    }

                assertSoftly {
                    countDaily() shouldBe (2L to 10_000L)
                    countMonthlyMedia() shouldBe (2L to 2L)
                    countYearlyMedia() shouldBe 2L
                }

                // Apply negative delta for play-1 (decrement) and verify row remains with play-2 totals.
                transaction(handle.database) {
                    val decBatch = StatsRollupDeltaBatch()
                    decBatch.addRecord(play1, sign = -1)
                    decBatch.applyToDatabase(insertOnly = false)
                }
                assertSoftly {
                    countDaily() shouldBe (1L to 3_500L)
                    countMonthlyMedia() shouldBe (1L to 1L)
                    countYearlyMedia() shouldBe 1L
                }

                // Apply negative delta for play-2 -> zeroed rows must be deleted cleanly across all rollup tables.
                transaction(handle.database) {
                    val decBatch = StatsRollupDeltaBatch()
                    decBatch.addRecord(play2, sign = -1)
                    decBatch.applyToDatabase(insertOnly = false)
                }
                assertSoftly {
                    countDaily() shouldBe null
                    countMonthlyMedia() shouldBe null
                    countYearlyMedia() shouldBe 0L
                }

                // Verify batching unsorted multi-day records applies cleanly in deterministic PK order.
                transaction(handle.database) {
                    val batch = StatsRollupDeltaBatch()
                    batch.addRecord(play2.copy(stoppedAtMs = play1.stoppedAtMs + 2L * 86_400_000L))
                    batch.addRecord(play1)
                    batch.applyToDatabase(insertOnly = false)
                }
                countDaily() shouldBe (1L to 6_500L)
            } finally {
                handle.close()
            }
        }

        test("JDBC batched non-positive updates preserve mediaEntityId via COALESCE and handle hwTranscode & zero-play deltas") {
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(":memory:")).shouldBeRight()
            try {
                val serverRepo = ExposedMediaServerRepository(handle.database, handle.readDatabase)
                val userRepo = ExposedUserRepository(handle.database, handle.readDatabase)
                val writeRepo = ExposedPlaybackWriteRepository(handle.database, handle.readDatabase)

                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-batch",
                            slug = "srv-batch",
                            name = "Batch Plex",
                            serverType = "PLEX",
                            baseUrl = "http://localhost:32400",
                            machineId = "mach-batch",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                userRepo
                    .upsert(
                        UserRecord(
                            id = "u-batch",
                            serverId = "srv-batch",
                            externalUserId = "ext-batch",
                            username = "bob",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                val baseStopped = 1_710_000_000_000L
                val movieHw =
                    PlaybackHistoryRecord(
                        id = "p-hw",
                        serverId = "srv-batch",
                        userId = "u-batch",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "rk-hw",
                                mediaType = "movie",
                                title = "Dune",
                                year = 2021,
                                durationMs = 9_000_000L,
                                librarySectionKey = "1",
                                providerGuid = "tmdb://438631",
                            ),
                        viewOffsetMs = 4_500_000L,
                        watchedDurationSec = 4_500,
                        completionPercent = 50.0,
                        isWatched = false,
                        streamTech =
                            StreamTechRecord(
                                streamDecision = "transcode",
                                videoDecision = "transcode",
                                hwTranscode = true,
                                bandwidthKbps = 12_000,
                            ),
                        player = PlayerRecord(playerName = "Shield", playerPlatform = "Android", ipAddress = "10.0.0.2", location = "lan"),
                        startedAtMs = baseStopped - 4_500_000L,
                        stoppedAtMs = baseStopped,
                    )
                val movieSw =
                    movieHw.copy(
                        id = "p-sw",
                        media =
                            movieHw.media.copy(
                                ratingKey = "rk-sw",
                                title = "Arrival",
                                year = 2016,
                                providerGuid = "tmdb://329865",
                            ),
                        watchedDurationSec = 2_000,
                        streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                        startedAtMs = baseStopped - 86_400_000L - 2_000_000L,
                        stoppedAtMs = baseStopped - 86_400_000L,
                    )
                val movieSw2 =
                    movieSw.copy(
                        id = "p-sw-2",
                        watchedDurationSec = 3_000,
                        startedAtMs = baseStopped - 86_400_000L - 3_000_000L,
                        stoppedAtMs = baseStopped - 86_400_000L + 1_000L,
                    )

                writeRepo.insert(movieHw).shouldBeRight()
                writeRepo.insert(movieSw).shouldBeRight()
                writeRepo.insert(movieSw2).shouldBeRight()

                // 0-play-count merge delta (same bucket, duration +1000s, mediaEntityId = null on merge delta)
                // must preserve existing media_entity_id
                val existingEntityId =
                    transaction(handle.database) {
                        val jdbc = connection.connection as Connection
                        val sql = "SELECT media_entity_id FROM monthly_media_rollups WHERE media_key LIKE '%dune%'"
                        jdbc.prepareStatement(sql).use { ps ->
                            ps.executeQuery().use { rs ->
                                rs.next() shouldBe true
                                rs.getLong(1)
                            }
                        }
                    }

                // Merge p-hw with increased duration (non-positive playCount delta = 0 in same bucket) + verify state & mediaEntityId
                val mergedHw = movieHw.copy(watchedDurationSec = 5_500, completionPercent = 61.1, stoppedAtMs = baseStopped + 5_000L)
                writeRepo.updateMergedSession(mergedHw).shouldBeRight() shouldBe true
                transaction(handle.database) {
                    isStatsRollupStateInSync().shouldBeTrue()
                    val jdbc = connection.connection as Connection
                    val sql = "SELECT media_entity_id, watch_duration_sec FROM monthly_media_rollups WHERE media_key LIKE '%dune%'"
                    jdbc.prepareStatement(sql).use { ps ->
                        ps.executeQuery().use { rs ->
                            rs.next() shouldBe true
                            rs.getLong(1) shouldBe existingEntityId
                            rs.getLong(2) shouldBe 5_500L
                        }
                    }
                }

                // Lowering non-max merged timestamp keeps currentMax;
                // lowering max merged timestamp recomputes via queryGlobalMaxStoppedAtMs
                val loweredNonMax = movieSw.copy(watchedDurationSec = 1_500, stoppedAtMs = movieSw.stoppedAtMs - 10_000L)
                writeRepo.updateMergedSession(loweredNonMax).shouldBeRight() shouldBe true
                transaction(handle.database) {
                    isStatsRollupStateInSync().shouldBeTrue()
                    val state = StatsRollupStateTable.selectAll().where { StatsRollupStateTable.id eq 1 }.single()
                    state[StatsRollupStateTable.historyMaxStoppedAtMs] shouldBe mergedHw.stoppedAtMs
                }

                val loweredMax = mergedHw.copy(stoppedAtMs = movieSw2.stoppedAtMs - 500L)
                writeRepo.updateMergedSession(loweredMax).shouldBeRight() shouldBe true
                transaction(handle.database) {
                    isStatsRollupStateInSync().shouldBeTrue()
                    val state = StatsRollupStateTable.selectAll().where { StatsRollupStateTable.id eq 1 }.single()
                    state[StatsRollupStateTable.historyMaxStoppedAtMs] shouldBe movieSw2.stoppedAtMs
                }

                // Delete batch including max timestamp AND unsorted PKs (one partial decrement, one zero-pruned hwTranscode row)
                writeRepo
                    .deleteDuplicatesBatch(
                        listOf(
                            DuplicateRemovalSpec(loserId = "p-sw-2", keeperId = "p-sw"),
                            DuplicateRemovalSpec(loserId = "p-hw", keeperId = "p-sw"),
                        ),
                    ).shouldBeRight() shouldBe 2

                transaction(handle.database) {
                    isStatsRollupStateInSync().shouldBeTrue()
                    val state = StatsRollupStateTable.selectAll().where { StatsRollupStateTable.id eq 1 }.single()
                    state[StatsRollupStateTable.historyRowCount] shouldBe 1L
                    state[StatsRollupStateTable.historyMaxStoppedAtMs] shouldBe loweredNonMax.stoppedAtMs
                    val jdbc = connection.connection as Connection
                    jdbc.prepareStatement("SELECT COUNT(*) FROM monthly_decision_rollups WHERE hw_transcode = 1").use { ps ->
                        ps.executeQuery().use { rs ->
                            rs.next() shouldBe true
                            rs.getLong(1) shouldBe 0L
                        }
                    }
                }

                // Delete last remaining play -> historyMaxStoppedAtMs resets to null cleanly
                writeRepo.insert(movieSw2).shouldBeRight()
                writeRepo
                    .deleteDuplicatesBatch(listOf(DuplicateRemovalSpec(loserId = "p-sw", keeperId = "p-sw-2")))
                    .shouldBeRight() shouldBe 1
                transaction(handle.database) { isStatsRollupStateInSync().shouldBeTrue() }
            } finally {
                handle.close()
            }
        }

        test(
            "JDBC batched executeSparseUpgradeWrites handles mixed null/non-null import keys, " +
                "tail-of-TX max recompute, and active rebuild",
        ) {
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(":memory:")).shouldBeRight()
            try {
                val serverRepo = ExposedMediaServerRepository(handle.database, handle.readDatabase)
                val userRepo = ExposedUserRepository(handle.database, handle.readDatabase)
                val writeRepo = ExposedPlaybackWriteRepository(handle.database, handle.readDatabase)

                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-sp",
                            slug = "srv-sp",
                            name = "Sparse Plex",
                            serverType = "PLEX",
                            baseUrl = "http://localhost:32400",
                            machineId = "mach-sp",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                userRepo
                    .upsert(
                        UserRecord(
                            id = "u-sp",
                            serverId = "srv-sp",
                            externalUserId = "ext-sp",
                            username = "carol",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                val t1 = 1_720_000_000_000L
                val t2 = t1 + 100_000L
                val t3 = t1 + 200_000L

                val sparseImportPlay =
                    PlaybackHistoryRecord(
                        id = "z-sparse-1",
                        serverId = "srv-sp",
                        userId = "u-sp",
                        externalImportKey = "plex-native:srv-sp:1",
                        media = MediaMetadataRecord(ratingKey = "plex-deleted:1", mediaType = "movie", title = "Matrix", durationMs = 0L),
                        viewOffsetMs = 0L,
                        watchedDurationSec = 600,
                        completionPercent = 10.0,
                        isWatched = false,
                        streamTech = StreamTechRecord(streamDecision = "direct_play", bandwidthKbps = null),
                        player = PlayerRecord(playerName = "Web", ipAddress = null, location = null),
                        startedAtMs = t1 - 600_000L,
                        stoppedAtMs = t1,
                    )
                val sparseLivePlay =
                    PlaybackHistoryRecord(
                        id = "a-sparse-2",
                        serverId = "srv-sp",
                        userId = "u-sp",
                        externalImportKey = "jellyfin-native:srv-sp:2",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "rk-2",
                                mediaType = "movie",
                                title = "Interstellar",
                                durationMs = 10_000_000L,
                            ),
                        viewOffsetMs = 1_000_000L,
                        watchedDurationSec = 1_000,
                        completionPercent = 10.0,
                        isWatched = false,
                        streamTech = StreamTechRecord(streamDecision = "direct_play", bandwidthKbps = 8_000),
                        player = PlayerRecord(playerName = "TV", ipAddress = "10.0.0.5", location = "lan"),
                        startedAtMs = t3 - 1_000_000L,
                        stoppedAtMs = t3,
                    )
                val anchorPlay =
                    sparseLivePlay.copy(
                        id = "m-anchor",
                        externalImportKey = "tautulli:srv-sp:anchor",
                        media = sparseLivePlay.media.copy(ratingKey = "rk-3", title = "Tenet"),
                        startedAtMs = t2 - 1_000_000L,
                        stoppedAtMs = t2,
                    )

                writeRepo.insertBatchIfAbsentByImportKey(listOf(sparseImportPlay, sparseLivePlay, anchorPlay)).shouldBeRight() shouldBe 3
                transaction(handle.database) { isStatsRollupStateInSync().shouldBeTrue() }

                // Upgrade in reverse PK order (z-sparse-1 then a-sparse-2) with mixed null/non-null existing externalImportKey,
                // lowering the current max (t3 -> t1 + 50_000) so tail-of-TX batch merge triggers queryGlobalMaxStoppedAtMs -> t2!
                val upgrades =
                    listOf(
                        PlaybackHistoryUpgrade(
                            targetId = "z-sparse-1",
                            upgradedRecord =
                                sparseImportPlay.copy(
                                    externalImportKey = "tautulli:srv-sp:1",
                                    media =
                                        sparseImportPlay.media.copy(
                                            ratingKey = "rk-1-real",
                                            durationMs = 8_000_000L,
                                            year = 1999,
                                            providerGuid = "tmdb://603",
                                        ),
                                    watchedDurationSec = 7_500,
                                    completionPercent = 93.75,
                                    isWatched = true,
                                    streamTech = StreamTechRecord(streamDecision = "transcode", hwTranscode = true, bandwidthKbps = 15_000),
                                    player = PlayerRecord(playerName = "Plex Web", ipAddress = "192.168.1.9", location = "lan"),
                                    stoppedAtMs = t1 + 10_000L,
                                ),
                        ),
                        PlaybackHistoryUpgrade(
                            targetId = "a-sparse-2",
                            upgradedRecord =
                                sparseLivePlay.copy(
                                    externalImportKey = null,
                                    watchedDurationSec = 9_500,
                                    completionPercent = 95.0,
                                    isWatched = true,
                                    streamTech = StreamTechRecord(streamDecision = "direct_play", bandwidthKbps = null),
                                    player = PlayerRecord(playerName = "Apple TV", ipAddress = null, location = null),
                                    stoppedAtMs = t1 + 50_000L,
                                ),
                        ),
                    )
                writeRepo.upgradeSparseBatch(upgrades).shouldBeRight() shouldBe 2

                transaction(handle.database) {
                    isStatsRollupStateInSync().shouldBeTrue()
                    val state = StatsRollupStateTable.selectAll().where { StatsRollupStateTable.id eq 1 }.single()
                    state[StatsRollupStateTable.historyMaxStoppedAtMs] shouldBe t2
                }

                // Active chunked rebuild fallback path: writes while rebuild_target_version IS NOT NULL update rebuild_* cleanly
                handle.dataSource.connection.use { conn ->
                    conn.createStatement().use { stmt ->
                        stmt.executeUpdate("UPDATE stats_rollup_state SET rollup_version = 0 WHERE id = 1")
                    }
                }
                transaction(handle.database) {
                    beginOrResumeRollupRebuildInTransaction(nowMs = t3 + 1_000L) shouldBe RebuildStartAction.StartedFresh
                }
                transaction(handle.database) {
                    processRollupRebuildChunkInTransaction(chunkSize = 1, nowMs = t3 + 1_000L)
                }
                // Insert newer play (covered by DESC cursor) during active rebuild
                val duringRebuild =
                    anchorPlay.copy(
                        id = "rebuild-play-1",
                        externalImportKey = "tautulli:srv-sp:rebuild-1",
                        startedAtMs = t3 + 5_000L,
                        stoppedAtMs = t3 + 10_000L,
                    )
                writeRepo.insert(duringRebuild).shouldBeRight()
                // Complete remaining chunks and verify exact sync
                writeRepo.reconcileStatsRollupsChunked(nowMs = t3 + 20_000L, chunkSize = 2).shouldBeRight()
                transaction(handle.database) {
                    isStatsRollupStateInSync().shouldBeTrue()
                    val state = StatsRollupStateTable.selectAll().where { StatsRollupStateTable.id eq 1 }.single()
                    state[StatsRollupStateTable.rebuildTargetVersion].shouldBeNull()
                    state[StatsRollupStateTable.historyRowCount] shouldBe 4L
                    state[StatsRollupStateTable.historyMaxStoppedAtMs] shouldBe duringRebuild.stoppedAtMs
                }
            } finally {
                handle.close()
            }
        }

        test("isSparseUpgradeRowUpdated accepts exact positive counts, skips zero, and rejects SUCCESS_NO_INFO") {
            isSparseUpgradeRowUpdated(1, "play-1") shouldBe true
            isSparseUpgradeRowUpdated(0, "play-2") shouldBe false
            shouldThrow<IllegalStateException> {
                isSparseUpgradeRowUpdated(Statement.SUCCESS_NO_INFO, "play-3")
            }
        }

        test("applyRollupDeltas handles interleaved mixed-sign runs and skips deletes for missing rows") {
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(":memory:")).shouldBeRight()
            try {
                val serverRepo = ExposedMediaServerRepository(handle.database, handle.readDatabase)
                val userRepo = ExposedUserRepository(handle.database, handle.readDatabase)
                val writeRepo = ExposedPlaybackWriteRepository(handle.database, handle.readDatabase)

                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-mix",
                            slug = "srv-mix",
                            name = "Mix Plex",
                            serverType = "PLEX",
                            baseUrl = "http://localhost:32400",
                            machineId = "mach-mix",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                userRepo
                    .upsert(
                        UserRecord(
                            id = "u-mix",
                            serverId = "srv-mix",
                            externalUserId = "ext-mix",
                            username = "dana",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                val day1 = Instant.parse("2026-06-01T23:50:00Z").toEpochMilli()
                val day2 = Instant.parse("2026-06-02T00:10:00Z").toEpochMilli()
                val day3 = Instant.parse("2026-06-03T00:10:00Z").toEpochMilli()
                val basePlay =
                    PlaybackHistoryRecord(
                        id = "mix-1",
                        serverId = "srv-mix",
                        userId = "u-mix",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "rk-mix-1",
                                mediaType = "movie",
                                title = "Blade Runner 2049",
                                year = 2017,
                                durationMs = 9_000_000L,
                                librarySectionKey = "1",
                            ),
                        viewOffsetMs = 9_000_000L,
                        watchedDurationSec = 1_200,
                        completionPercent = 90.0,
                        isWatched = true,
                        streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                        player = PlayerRecord(playerName = "Apple TV", playerPlatform = "tvOS"),
                        startedAtMs = day2 - 1_200_000L,
                        stoppedAtMs = day2,
                    )
                writeRepo.insert(basePlay).shouldBeRight()

                // Interleaved deltas along composite PK: day1 (+1), day2 (-1, zero-pruned), day3 (+1), plus missing day0 (-1)
                transaction(handle.database) {
                    val batch = StatsRollupDeltaBatch()
                    batch.addRecord(basePlay.copy(stoppedAtMs = day1 - 86_400_000L), sign = -1)
                    batch.addRecord(basePlay.copy(stoppedAtMs = day1), sign = 1)
                    batch.addRecord(basePlay, sign = -1)
                    batch.addRecord(basePlay.copy(stoppedAtMs = day3, watchedDurationSec = 1_500), sign = 1)
                    batch.applyToDatabase(insertOnly = false)
                }

                val remainingDays =
                    transaction(handle.database) {
                        val jdbc = connection.connection as Connection
                        jdbc.createStatement().use { st ->
                            st.executeQuery("SELECT utc_day, play_count FROM daily_playback_rollups ORDER BY utc_day").use { rs ->
                                buildList {
                                    while (rs.next()) add(rs.getLong(1) to rs.getLong(2))
                                }
                            }
                        }
                    }
                remainingDays shouldBe
                    listOf(
                        rollupUtcDay(day1) to 1L,
                        rollupUtcDay(day3) to 1L,
                    )
            } finally {
                handle.close()
            }
        }

        test(
            "V82 rollup queries fall back to live playback_history when rollup_version is stale or rebuild is active, " +
                "and canResumeRollupRebuild rejects missing daily tables",
        ) {
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(":memory:")).shouldBeRight()
            try {
                val serverRepo = ExposedMediaServerRepository(handle.database, handle.readDatabase)
                val userRepo = ExposedUserRepository(handle.database, handle.readDatabase)
                val writeRepo = ExposedPlaybackWriteRepository(handle.database, handle.readDatabase)

                serverRepo
                    .upsert(
                        MediaServerRecord(
                            id = "srv-fb",
                            slug = "srv-fb",
                            name = "Fallback Plex",
                            serverType = "PLEX",
                            baseUrl = "http://localhost:32400",
                            machineId = "mach-fb",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                userRepo
                    .upsert(
                        UserRecord(
                            id = "u-fb",
                            serverId = "srv-fb",
                            externalUserId = "ext-fb",
                            username = "eve",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()

                val day1Ms = Instant.parse("2026-07-05T12:00:00Z").toEpochMilli()
                val day2Ms = Instant.parse("2026-07-06T12:00:00Z").toEpochMilli()
                val movie1 =
                    PlaybackHistoryRecord(
                        id = "fb-1",
                        serverId = "srv-fb",
                        userId = "u-fb",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "rk-fb-m1",
                                mediaType = "movie",
                                title = "Heat",
                                year = 1995,
                                durationMs = 10_000_000L,
                                librarySectionKey = "1",
                            ),
                        viewOffsetMs = 10_000_000L,
                        watchedDurationSec = 10_000,
                        completionPercent = 100.0,
                        isWatched = true,
                        streamTech = StreamTechRecord(streamDecision = "direct_play"),
                        player = PlayerRecord(playerName = "Apple TV", playerPlatform = "tvOS"),
                        startedAtMs = day1Ms - 10_000_000L,
                        stoppedAtMs = day1Ms,
                    )
                val movie2 = movie1.copy(id = "fb-2", startedAtMs = day2Ms - 10_000_000L, stoppedAtMs = day2Ms)
                val liveTvPlay =
                    movie1.copy(
                        id = "fb-3",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "rk-fb-live",
                                mediaType = "live_tv",
                                title = "Evening News",
                                grandparentTitle = "BBC One",
                                durationMs = 0L,
                            ),
                        watchedDurationSec = 1_800,
                        completionPercent = 0.0,
                        isWatched = false,
                        startedAtMs = day2Ms + 10_000L,
                        stoppedAtMs = day2Ms + 1_810_000L,
                    )
                writeRepo.insert(movie1).shouldBeRight()
                writeRepo.insert(movie2).shouldBeRight()
                writeRepo.insert(liveTvPlay).shouldBeRight()

                val scope =
                    StatsQueryScope(
                        serverId = "srv-fb",
                        userIds = null,
                        fromMs = Instant.parse("2026-07-04T00:00:00Z").toEpochMilli(),
                        toMs = Instant.parse("2026-07-07T23:59:59Z").toEpochMilli(),
                    )
                val personalScope = scope.copy(userIds = setOf("u-fb"))

                fun assertLiveFallbackMatches() {
                    transaction(handle.database) {
                        val daily = queryDailyPlaybackRollup(this, scope, includePerDayUsers = true, includeDailyBuckets = true)
                        daily.decisions.sumOf { it.playCount } shouldBe 3L
                        daily.decisions.sumOf { it.watchDurationSec } shouldBe 21_800L
                        daily.completionExcludedPlays shouldBe 1L
                        daily.dailyBuckets.size shouldBe 2

                        val overviewTop = queryTopMediaRollup(this, scope, TopMediaSortMetric.PLAYS, limit = 5)
                        overviewTop.uniqueMoviesCount shouldBe 1
                        overviewTop.topMovies.single().playCount shouldBe 2L
                        overviewTop.uniqueChannelsCount shouldBe 1

                        val wrappedPersonal =
                            queryTopMediaRollup(
                                tx = this,
                                scope = personalScope,
                                movieMetric = TopMediaSortMetric.PLAYS,
                                limit = 5,
                                rankingStrategy = TopMediaRankingStrategy.WRAPPED,
                            )
                        wrappedPersonal.topMovies.single().playCount shouldBe 2L

                        val wrappedServerWide =
                            queryTopMediaRollup(
                                tx = this,
                                scope = scope,
                                movieMetric = TopMediaSortMetric.PLAYS,
                                limit = 5,
                                rankingStrategy = TopMediaRankingStrategy.WRAPPED,
                            )
                        wrappedServerWide.topMovies.single().playCount shouldBe 2L

                        val rewatched = queryMostRewatched(this, scope, TopMediaSortMetric.PLAYS, limit = 5)
                        rewatched.single().rewatchCount shouldBe 1L
                    }
                }

                // Case 1: Stale rollup_version (< STATS_ROLLUP_VERSION) with empty V82 daily tables
                handle.dataSource.connection.use { conn ->
                    conn.createStatement().use { st ->
                        st.executeUpdate("DELETE FROM daily_decision_rollups")
                        st.executeUpdate("DELETE FROM daily_media_rollups")
                        st.executeUpdate("DELETE FROM server_daily_media_rollups")
                        st.executeUpdate("UPDATE stats_rollup_state SET rollup_version = ${STATS_ROLLUP_VERSION - 1} WHERE id = 1")
                    }
                }
                assertLiveFallbackMatches()

                // Case 2: Active rebuild (rebuild_target_version != null) with ALL rollup tables emptied
                handle.dataSource.connection.use { conn ->
                    conn.createStatement().use { st ->
                        st.executeUpdate("DELETE FROM daily_playback_rollups")
                        st.executeUpdate("DELETE FROM monthly_decision_rollups")
                        st.executeUpdate("DELETE FROM monthly_media_rollups")
                        st.executeUpdate("DELETE FROM server_monthly_media_rollups")
                        st.executeUpdate("DELETE FROM yearly_media_rollups")
                        st.executeUpdate(
                            "UPDATE stats_rollup_state SET rollup_version = 0, rebuild_target_version = $STATS_ROLLUP_VERSION WHERE id = 1",
                        )
                    }
                }
                assertLiveFallbackMatches()

                // Case 3: canResumeRollupRebuild must restart fresh when any V82 daily table is missing/corrupted
                for (tableToClear in listOf("daily_decision_rollups", "daily_media_rollups", "server_daily_media_rollups")) {
                    handle.dataSource.connection.use { conn ->
                        conn.createStatement().use { st ->
                            st.executeUpdate("UPDATE stats_rollup_state SET rollup_version = 0 WHERE id = 1")
                        }
                    }
                    transaction(handle.database) {
                        beginOrResumeRollupRebuildInTransaction(day2Ms + 2_000_000L) shouldBe RebuildStartAction.StartedFresh
                        processRollupRebuildChunkInTransaction(chunkSize = 1, nowMs = day2Ms + 2_000_000L)
                    }
                    handle.dataSource.connection.use { conn ->
                        conn.createStatement().use { st ->
                            st.executeUpdate("DELETE FROM $tableToClear")
                        }
                    }
                    transaction(handle.database) {
                        beginOrResumeRollupRebuildInTransaction(day2Ms + 3_000_000L) shouldBe RebuildStartAction.StartedFresh
                    }
                }
            } finally {
                handle.close()
            }
        }
    })
