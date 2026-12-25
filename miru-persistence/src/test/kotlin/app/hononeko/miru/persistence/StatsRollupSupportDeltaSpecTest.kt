package app.hononeko.miru.persistence

import app.hononeko.miru.analytics.rollup.rollupUtcDay
import app.hononeko.miru.analytics.rollup.rollupUtcMonth
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackWriteRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.rollup.StatsRollupDeltaBatch
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.assertSoftly
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.shouldBe
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.sql.Connection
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
    })
