package app.hononeko.miru.persistence

import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.persistence.model.DailyUserRollupBucket
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.analytics.rollup.MILLIS_PER_UTC_DAY
import app.hononeko.miru.analytics.rollup.MILLIS_PER_UTC_HOUR
import app.hononeko.miru.persistence.exposed.isCompilationArtistName
import app.hononeko.miru.persistence.rollup.RebuildChunkOutcome
import app.hononeko.miru.persistence.rollup.RebuildStartAction
import app.hononeko.miru.persistence.model.RollupReconcileSummary
import app.hononeko.miru.analytics.rollup.averageCompletionPercentFromBp
import app.hononeko.miru.persistence.rollup.beginOrResumeRollupRebuildInTransaction
import app.hononeko.miru.analytics.rollup.completionPercentToBp
import app.hononeko.miru.analytics.rollup.effectiveCompletions
import app.hononeko.miru.analytics.rollup.effectiveCompletionsDivisor
import app.hononeko.miru.analytics.rollup.hybridSublinearWeight
import app.hononeko.miru.persistence.rollup.effectiveCompletionPercentBp
import app.hononeko.miru.persistence.rollup.isCoveredByRebuildCursor
import app.hononeko.miru.domain.normalizeClientKey
import app.hononeko.miru.persistence.rollup.normalizeLibrarySectionKey
import app.hononeko.miru.domain.normalizeMovieKey
import app.hononeko.miru.domain.normalizePlatformKey
import app.hononeko.miru.domain.normalizePlayerPlatformKey
import app.hononeko.miru.domain.normalizeShowKey
import app.hononeko.miru.domain.normalizeShowTitle
import app.hononeko.miru.domain.parseMovieKey
import app.hononeko.miru.domain.parsePlayerPlatformKey
import app.hononeko.miru.persistence.rollup.processRollupRebuildChunkInTransaction
import app.hononeko.miru.persistence.rollup.reconcileStatsRollupsInTransaction
import app.hononeko.miru.analytics.cache.StatsInvalidatingPlaybackHistoryRepository
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.repository.PlaybackHistoryRepository
import arrow.core.Either
import io.mockk.coEvery
import io.mockk.mockk
import app.hononeko.miru.analytics.rollup.rollupUtcMonth
import app.hononeko.miru.analytics.rollup.rollupUtcYear
import app.hononeko.miru.persistence.rollup.SqlColumnPrefix
import app.hononeko.miru.persistence.rollup.StatsQueryScope
import app.hononeko.miru.persistence.rollup.buildHistoryWhereQuery
import app.hononeko.miru.persistence.rollup.splitRangeByUtcDay
import app.hononeko.miru.persistence.rollup.splitRangeByUtcHour
import app.hononeko.miru.persistence.rollup.splitRangeByUtcMonth
import app.hononeko.miru.analytics.rollup.utcMonthEndMs
import app.hononeko.miru.analytics.rollup.utcMonthStartMs
import app.hononeko.miru.analytics.rollup.watchRatioToBp
import app.hononeko.miru.analytics.service.AnalyticsMetric
import app.hononeko.miru.analytics.service.buildDailyPlayStatsFromRollup
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.nio.file.Files
import java.sql.DriverManager
import java.time.Instant

class StatsRollupSupportTest :
    FunSpec({
        test("normalizes show titles, platforms, clients, library keys, and completion basis points deterministically") {
            completionPercentToBp(97.225) shouldBe 9723L
            effectiveCompletionPercentBp("movie", 50.0) shouldBe 5_000L
            effectiveCompletionPercentBp("episode", 75.5) shouldBe 7_550L
            effectiveCompletionPercentBp("track", 100.0) shouldBe 10_000L
            effectiveCompletionPercentBp("live_tv", 50.0) shouldBe 0L
            effectiveCompletionPercentBp("LIVE_TV", 99.9) shouldBe 0L
            isCompilationArtistName("Various Artists") shouldBe true
            isCompilationArtistName("various") shouldBe true
            isCompilationArtistName(" VA ") shouldBe true
            isCompilationArtistName("Pink Floyd") shouldBe false
            isCompilationArtistName(null) shouldBe false
            isCompilationArtistName("   ") shouldBe false
            averageCompletionPercentFromBp(0L, 0L) shouldBe 0.0
            averageCompletionPercentFromBp(19_445L, 2L) shouldBe 97.23

            normalizeShowTitle("  Über Show  ", "Pilot") shouldBe "Über Show"
            normalizeShowTitle("   ", "  Standalone  ") shouldBe "Standalone"
            normalizeShowTitle(null, "  Episode Title  ") shouldBe "Episode Title"
            normalizeShowKey("  ÜBER SHOW ", "Pilot") shouldBe "über show"

            normalizePlatformKey("  tvOS ", "Plex") shouldBe "tvOS"
            normalizePlatformKey("   ", " Infuse ") shouldBe "Infuse"
            normalizePlatformKey(null, "  ") shouldBe "Unknown"
            normalizePlatformKey("Flutter", "Plezy", "John's iPhone") shouldBe "iOS"
            normalizePlatformKey("Flutter", "Plezy", "Alex's MacBook Pro") shouldBe "macOS"
            normalizePlatformKey("Flutter", "Plezy", "Living Room") shouldBe "Flutter"
            normalizePlatformKey("Generic", "Plezy", "Living Room") shouldBe "Plezy"
            normalizePlatformKey("Generic", "Plezy", "Living Room Apple TV") shouldBe "tvOS"
            normalizePlatformKey("Unknown", "Plex Web", "Chrome") shouldBe "Chrome"
            normalizePlatformKey("Unknown", "Plex Web", "Living Room") shouldBe "Web"
            normalizePlatformKey("Unknown", null, null) shouldBe "Unknown"

            normalizeClientKey("  Plex Web ", "Chrome") shouldBe "Plex Web"
            normalizeClientKey("  ", " Living Room ") shouldBe "Living Room"
            normalizeClientKey(null, null) shouldBe "Unknown"

            parsePlayerPlatformKey(normalizePlayerPlatformKey("Android", "Plex for Android (TV)", "SHIELD Android TV")) shouldBe
                ("Plex for Android (TV)" to "Android TV")
            parsePlayerPlatformKey(normalizePlayerPlatformKey("Apple TV", "Infuse", "Living Room")) shouldBe
                ("Infuse" to "tvOS")
            parsePlayerPlatformKey(normalizePlayerPlatformKey("Web", "Jellyfin Web", "Firefox")) shouldBe
                ("Jellyfin Web" to "Firefox")
            parsePlayerPlatformKey(normalizePlayerPlatformKey(null, "Infuse", "Living Room")) shouldBe
                ("Infuse" to null)
            parsePlayerPlatformKey(normalizePlayerPlatformKey("Android", null, "SHIELD Android TV")) shouldBe
                ("SHIELD Android TV" to "Android TV")
            parsePlayerPlatformKey("LegacyKeyWithoutSep") shouldBe ("LegacyKeyWithoutSep" to null)

            normalizeLibrarySectionKey("sec-1") shouldBe "sec-1"
            normalizeLibrarySectionKey("   ") shouldBe ""
            normalizeLibrarySectionKey(null) shouldBe ""
        }

        test("splits UTC hour ranges accurately across aligned, partial, single-hour, open-ended, and inverted bounds") {
            val h10Start = 10L * MILLIS_PER_UTC_HOUR
            val h10Mid = h10Start + 1_800_000L
            val h10End = 11L * MILLIS_PER_UTC_HOUR - 1L
            val h12Mid = 12L * MILLIS_PER_UTC_HOUR + 60_000L
            val h12End = 13L * MILLIS_PER_UTC_HOUR - 1L

            splitRangeByUtcHour(h10End, h10Start).isEmpty shouldBe true

            splitRangeByUtcHour(null, null).let { split ->
                split.isEmpty shouldBe false
                split.isFullHoursOnly shouldBe true
                split.partialStart.shouldBeNull()
                split.partialEnd.shouldBeNull()
            }
            splitRangeByUtcHour(h10Start, null).let { split ->
                split.isFullHoursOnly shouldBe true
                split.fullFromHour shouldBe 10L
                split.fullToHour.shouldBeNull()
            }
            splitRangeByUtcHour(h10Mid, null).let { split ->
                split.partialStart.shouldNotBeNull().let {
                    it.fromMs shouldBe h10Mid
                    it.toMs shouldBe h10End
                }
                split.fullFromHour shouldBe 11L
            }
            splitRangeByUtcHour(null, h10End).let { split ->
                split.isFullHoursOnly shouldBe true
                split.fullToHour shouldBe 10L
            }
            splitRangeByUtcHour(null, h10Mid).let { split ->
                split.fullToHour shouldBe 9L
                split.partialEnd.shouldNotBeNull().let {
                    it.fromMs shouldBe h10Start
                    it.toMs shouldBe h10Mid
                }
            }
            splitRangeByUtcHour(h10Start, h10End).let { split ->
                split.isFullHoursOnly shouldBe true
                split.fullFromHour shouldBe 10L
                split.fullToHour shouldBe 10L
            }
            splitRangeByUtcHour(h10Mid, h10End).let { split ->
                split.hasFullHours shouldBe false
                split.partialStart.shouldNotBeNull().let {
                    it.fromMs shouldBe h10Mid
                    it.toMs shouldBe h10End
                }
            }
            splitRangeByUtcHour(h10Mid, h12Mid).let { split ->
                split.partialStart.shouldNotBeNull()
                split.hasFullHours shouldBe true
                split.fullFromHour shouldBe 11L
                split.fullToHour shouldBe 11L
                split.partialEnd.shouldNotBeNull()
            }
            splitRangeByUtcHour(h10Start, h12End).let { split ->
                split.isFullHoursOnly shouldBe true
                split.fullFromHour shouldBe 10L
                split.fullToHour shouldBe 12L
            }
        }

        test("splits UTC day ranges accurately across aligned, partial, single-day, open-ended, and inverted bounds") {
            val day10Start = 10L * MILLIS_PER_UTC_DAY
            val day10Mid = day10Start + 12L * 3_600_000L
            val day10End = 11L * MILLIS_PER_UTC_DAY - 1L
            val day12Mid = 12L * MILLIS_PER_UTC_DAY + 60_000L
            val day12End = 13L * MILLIS_PER_UTC_DAY - 1L

            // Inverted
            splitRangeByUtcDay(day10End, day10Start).isEmpty shouldBe true

            // Unbounded
            splitRangeByUtcDay(null, null).let { split ->
                split.isEmpty shouldBe false
                split.hasFullDays shouldBe true
                split.partialStart.shouldBeNull()
                split.partialEnd.shouldBeNull()
            }

            // Open-ended fromMs aligned vs mid-day
            splitRangeByUtcDay(day10Start, null).let { split ->
                split.partialStart.shouldBeNull()
                split.fullFromDay shouldBe 10L
                split.fullToDay.shouldBeNull()
            }
            splitRangeByUtcDay(day10Mid, null).let { split ->
                split.partialStart.shouldNotBeNull().let {
                    it.fromMs shouldBe day10Mid
                    it.toMs shouldBe day10End
                }
                split.fullFromDay shouldBe 11L
            }

            // Open-ended toMs aligned vs mid-day
            splitRangeByUtcDay(null, day10End).let { split ->
                split.partialEnd.shouldBeNull()
                split.fullToDay shouldBe 10L
            }
            splitRangeByUtcDay(null, day10Mid).let { split ->
                split.fullToDay shouldBe 9L
                split.partialEnd.shouldNotBeNull().let {
                    it.fromMs shouldBe day10Start
                    it.toMs shouldBe day10Mid
                }
            }

            // Same-day full vs partial
            splitRangeByUtcDay(day10Start, day10End).let { split ->
                split.hasFullDays shouldBe true
                split.fullFromDay shouldBe 10L
                split.fullToDay shouldBe 10L
                split.partialStart.shouldBeNull()
                split.partialEnd.shouldBeNull()
            }
            splitRangeByUtcDay(day10Mid, day10End).let { split ->
                split.hasFullDays shouldBe false
                split.partialStart.shouldNotBeNull().let {
                    it.fromMs shouldBe day10Mid
                    it.toMs shouldBe day10End
                }
            }

            // Multi-day both partial and aligned
            splitRangeByUtcDay(day10Mid, day12Mid).let { split ->
                split.partialStart.shouldNotBeNull()
                split.hasFullDays shouldBe true
                split.fullFromDay shouldBe 11L
                split.fullToDay shouldBe 11L
                split.partialEnd.shouldNotBeNull()
            }
            splitRangeByUtcDay(day10Start, day12End).let { split ->
                split.partialStart.shouldBeNull()
                split.partialEnd.shouldBeNull()
                split.fullFromDay shouldBe 10L
                split.fullToDay shouldBe 12L
            }
        }

        test("splits UTC month ranges accurately across aligned, partial, single-month, open-ended, and inverted bounds") {
            val janStart = Instant.parse("2026-01-01T00:00:00Z").toEpochMilli()
            val janMid = Instant.parse("2026-01-15T12:00:00Z").toEpochMilli()
            val janEnd = Instant.parse("2026-02-01T00:00:00Z").toEpochMilli() - 1L
            val marMid = Instant.parse("2026-03-10T08:00:00Z").toEpochMilli()
            val decEnd = Instant.parse("2027-01-01T00:00:00Z").toEpochMilli() - 1L
            val janMonth = rollupUtcMonth(janStart)

            utcMonthStartMs(janMonth) shouldBe janStart
            utcMonthEndMs(janMonth) shouldBe janEnd
            rollupUtcYear(janStart) shouldBe 2026
            rollupUtcYear(decEnd) shouldBe 2026
            rollupUtcYear(decEnd + 1L) shouldBe 2027
            splitRangeByUtcMonth(janEnd, janStart).isEmpty shouldBe true

            splitRangeByUtcMonth(null, null).let { split ->
                split.hasFullMonths shouldBe true
                split.partialStart.shouldBeNull()
                split.partialEnd.shouldBeNull()
            }
            splitRangeByUtcMonth(janStart, null).let { split ->
                split.partialStart.shouldBeNull()
                split.fullFromMonth shouldBe janMonth
            }
            splitRangeByUtcMonth(janMid, null).let { split ->
                split.partialStart.shouldNotBeNull().toMs shouldBe janEnd
                split.fullFromMonth shouldBe janMonth + 1
            }
            splitRangeByUtcMonth(null, janEnd).let { split ->
                split.partialEnd.shouldBeNull()
                split.fullToMonth shouldBe janMonth
            }
            splitRangeByUtcMonth(null, janMid).let { split ->
                split.fullToMonth shouldBe janMonth - 1
                split.partialEnd.shouldNotBeNull().fromMs shouldBe janStart
            }
            splitRangeByUtcMonth(janStart, janEnd).let { split ->
                split.hasFullMonths shouldBe true
                split.fullFromMonth shouldBe janMonth
                split.fullToMonth shouldBe janMonth
            }
            splitRangeByUtcMonth(janMid, janEnd).let { split ->
                split.hasFullMonths shouldBe false
                split.partialStart.shouldNotBeNull()
            }
            splitRangeByUtcMonth(janMid, marMid).let { split ->
                split.partialStart.shouldNotBeNull()
                split.hasFullMonths shouldBe true
                split.fullFromMonth shouldBe janMonth + 1
                split.fullToMonth shouldBe janMonth + 1
                split.partialEnd.shouldNotBeNull()
            }
            splitRangeByUtcMonth(janStart, decEnd).let { split ->
                split.partialStart.shouldBeNull()
                split.partialEnd.shouldBeNull()
                split.fullFromMonth shouldBe janMonth
                split.fullToMonth shouldBe janMonth + 11
            }
        }

        test("V25 leaves stats_rollup_state unseeded on existing databases with history so startup reconciliation rebuilds rollups") {
            val dir = Files.createTempDirectory("miru-v25-upgrade-")
            val dbPath = dir.resolve("upgrade.db").toString()
            val jdbcUrl = "jdbc:sqlite:$dbPath"
            try {
                // Migrate only up to V24 and insert existing history rows
                Flyway
                    .configure()
                    .dataSource(jdbcUrl, null, null)
                    .locations("classpath:db/migration/sqlite")
                    .target("24")
                    .load()
                    .migrate()

                DriverManager.getConnection(jdbcUrl).use { conn ->
                    conn.createStatement().use { stmt ->
                        stmt.executeUpdate(
                            "INSERT INTO media_servers (id, name, server_type, machine_id, base_url, created_at_ms, updated_at_ms) " +
                                "VALUES ('srv-up', 'Plex', 'PLEX', 'mach-up', 'http://plex.local', 1000, 1000)",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO users (id, server_id, external_user_id, username, created_at_ms, updated_at_ms) " +
                                "VALUES ('u-up', 'srv-up', '1', 'alice', 1000, 1000)",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO playback_history (" +
                                "id, server_id, user_id, rating_key, media_type, title, duration_ms, view_offset_ms, " +
                                "watched_duration_sec, completion_percent, is_watched, stream_decision, hw_transcode, " +
                                "started_at_ms, stopped_at_ms) VALUES (" +
                                "'h-up-1', 'srv-up', 'u-up', 'mov-up', 'movie', 'Upgrade Movie', 6000000, 6000000, " +
                                "5500, 100.0, 1, 'direct_play', 0, 1700000000000, 1700005500000)",
                        )
                    }
                }

                // Now upgrade through V25 & V26 via DatabaseFactory
                val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
                try {
                    handle.dataSource.connection.use { conn ->
                        conn.createStatement().use { stmt ->
                            stmt.executeQuery("SELECT COUNT(*) FROM stats_rollup_state").use { rs ->
                                rs.next() shouldBe true
                                rs.getLong(1) shouldBe 0L
                            }
                        }
                    }

                    val repo = ExposedPlaybackHistoryRepository(handle)
                    repo.reconcileStatsRollupsIfNeeded(1_700_010_000_000L).shouldBeRight() shouldBe true
                    repo.reconcileStatsRollupsIfNeeded(1_700_020_000_000L).shouldBeRight() shouldBe false

                    val daily = repo.aggregateDailyPlaybackStats().shouldBeRight()
                    daily.decisions.sumOf { it.playCount } shouldBe 1L
                    daily.decisions.sumOf { it.watchDurationSec } shouldBe 5_500L

                    val expectedTables =
                        listOf(
                            "daily_playback_rollups" to 1L,
                            "daily_decision_rollups" to 1L,
                            "daily_media_rollups" to 1L,
                            "server_daily_media_rollups" to 1L,
                            "hourly_playback_rollups" to 1L,
                            "server_hourly_playback_rollups" to 1L,
                            "monthly_stream_tech_rollups" to 1L,
                            "monthly_decision_rollups" to 1L,
                            "monthly_dimension_rollups" to 4L,
                            "monthly_media_rollups" to 1L,
                            "server_monthly_media_rollups" to 1L,
                            "yearly_media_rollups" to 1L,
                        )
                    handle.dataSource.connection.use { conn ->
                        conn.createStatement().use { stmt ->
                            for ((table, expectedCount) in expectedTables) {
                                stmt.executeQuery("SELECT COUNT(*) FROM $table").use { rs ->
                                    rs.next() shouldBe true
                                    rs.getLong(1) shouldBe expectedCount
                                }
                            }
                        }
                    }

                    // Moving the play across year/month/day boundaries via updateMergedSession cleans up zero rows in all 5 tables
                    val original = repo.findById("h-up-1").shouldBeRight().shouldNotBeNull()
                    val shiftedStoppedAt = Instant.parse("2026-01-02T03:04:05Z").toEpochMilli()
                    repo
                        .updateMergedSession(
                            original.copy(
                                watchedDurationSec = 6_000,
                                stoppedAtMs = shiftedStoppedAt,
                                streamTech = original.streamTech.copy(streamDecision = "transcode", hwTranscode = true),
                                player = original.player.copy(playerPlatform = "tvOS", playerProduct = "Infuse"),
                            ),
                        ).shouldBeRight() shouldBe true

                    handle.dataSource.connection.use { conn ->
                        conn.createStatement().use { stmt ->
                            for ((table, expectedCount) in expectedTables) {
                                stmt.executeQuery("SELECT COUNT(*) FROM $table").use { rs ->
                                    rs.next() shouldBe true
                                    rs.getLong(1) shouldBe expectedCount
                                }
                            }
                        }
                    }
                    repo.reconcileStatsRollupsIfNeeded(1_700_030_000_000L).shouldBeRight() shouldBe false
                } finally {
                    handle.close()
                }
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("buildDailyPlayStatsFromRollup handles >32 viewers per day and wide multi-decade epoch spans") {
            val users =
                (1..40).associate { i ->
                    val id = "u-$i"
                    id to
                        UserRecord(
                            id = id,
                            serverId = "srv-1",
                            externalUserId = "ext-$i",
                            username = "user${i.toString().padStart(2, '0')}",
                            displayName = "User ${i.toString().padStart(2, '0')}",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        )
                }
            val highCardinalityDay =
                (1..40).flatMap { i ->
                    listOf(
                        DailyUserRollupBucket(utcDay = 20_000L, userId = "u-$i", playCount = i.toLong(), watchDurationSec = i * 60L),
                        DailyUserRollupBucket(utcDay = 20_000L, userId = "u-$i", playCount = 1L, watchDurationSec = 30L),
                    )
                }
            val byPlays = buildDailyPlayStatsFromRollup(highCardinalityDay, users, AnalyticsMetric.PLAYS)
            byPlays.size shouldBe 1
            byPlays.single().users.size shouldBe 40
            byPlays.single().users.first().userId shouldBe "u-40"
            byPlays.single().users.first().playCount shouldBe 41L

            val byDuration = buildDailyPlayStatsFromRollup(highCardinalityDay, users, AnalyticsMetric.DURATION)
            byDuration.single().users.first().userId shouldBe "u-40"

            // Wide span (>20,000 days) falls back to TreeMap
            val sparseBuckets =
                listOf(
                    DailyUserRollupBucket(utcDay = 30_000L, userId = "u-2", playCount = 3L, watchDurationSec = 300L),
                    DailyUserRollupBucket(utcDay = 1_000L, userId = "u-1", playCount = 2L, watchDurationSec = 200L),
                )
            val sparse = buildDailyPlayStatsFromRollup(sparseBuckets, users, AnalyticsMetric.PLAYS)
            sparse.map { it.playCount } shouldBe listOf(2L, 3L)
            sparse.first().users.single().userId shouldBe "u-1"
            sparse.last().users.single().userId shouldBe "u-2"
        }

        test("rollup version bump rebuilds persisted v1 rollups retroactively resolving Flutter playerName hints") {
            val dir = Files.createTempDirectory("miru-rollup-v2-upgrade-")
            val dbPath = dir.resolve("v2.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            try {
                val repo = ExposedPlaybackHistoryRepository(handle)
                handle.dataSource.connection.use { conn ->
                    conn.createStatement().use { stmt ->
                        stmt.executeUpdate(
                            "INSERT INTO media_servers (id, name, server_type, machine_id, base_url, created_at_ms, updated_at_ms) " +
                                "VALUES ('srv-v2', 'Plex', 'PLEX', 'mach-v2', 'http://plex.local', 1000, 1000)",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO users (id, server_id, external_user_id, username, created_at_ms, updated_at_ms) " +
                                "VALUES ('u-v2', 'srv-v2', '1', 'alice', 1000, 1000)",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO history_device_dim " +
                                "(id, fingerprint, player_name, player_platform, player_product, normalized_platform) VALUES " +
                                "(1, 'fp-v2-d1', 'John''s iPhone', 'Flutter', 'Plezy', 'iOS'), " +
                                "(2, 'fp-v2-d2', 'SHIELD Android TV', 'Android', 'Plex for Android (TV)', 'Android TV'), " +
                                "(3, 'fp-v2-d3', 'Living Room', 'Apple TV', 'Plex for Apple TV', 'tvOS')",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO history_stream_profile_dim (id, fingerprint, media_type, stream_decision, hw_transcode) " +
                                "VALUES (1, 'fp-v2-p1', 'movie', 'direct_play', 0)",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO history_media_dim " +
                                "(id, server_id, fingerprint, rating_key, media_type, title, duration_ms) VALUES " +
                                "(1, 'srv-v2', 'fp-v2-m1', 'mov-v2', 'movie', 'Dune', 6000000), " +
                                "(2, 'srv-v2', 'fp-v2-m2', 'mov-v2-2', 'movie', 'Arrival', 6000000), " +
                                "(3, 'srv-v2', 'fp-v2-m3', 'mov-v2-3', 'movie', 'Akira', 6000000)",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO playback_history (" +
                                "id, server_id, user_id, rating_key, view_offset_ms, watched_duration_sec, " +
                                "completion_percent, is_watched, device_dim_id, stream_profile_dim_id, media_dim_id, " +
                                "started_at_ms, stopped_at_ms) VALUES " +
                                "('h-v2-1', 'srv-v2', 'u-v2', 'mov-v2', 6000000, 5500, 100.0, 1, 1, 1, 1, " +
                                "1736899200000, 1736904700000), " +
                                "('h-v2-2', 'srv-v2', 'u-v2', 'mov-v2-2', 6000000, 5500, 100.0, 1, 2, 1, 2, " +
                                "1736905000000, 1736910500000), " +
                                "('h-v2-3', 'srv-v2', 'u-v2', 'mov-v2-3', 6000000, 5500, 100.0, 1, 3, 1, 3, " +
                                "1736911000000, 1736916500000)",
                        )
                        // Simulate stale v3 rollup state before v4 platform normalization
                        stmt.executeUpdate(
                            "INSERT OR REPLACE INTO stats_rollup_state (" +
                                "id, rollup_version, history_row_count, history_max_stopped_at_ms, " +
                                "history_sum_watched_sec, history_sum_completion_bp, reconciled_at_ms) VALUES (" +
                                "1, 3, 3, 1736916500000, 16500, 30000, 1736916500000)",
                        )
                    }
                }

                // Version mismatch (3 -> 4) triggers rebuild and resolves Flutter->iOS, Android(TV)->Android TV, Apple TV->tvOS
                repo.reconcileStatsRollupsIfNeeded(1_736_920_000_000L).shouldBeRight() shouldBe true
                repo.reconcileStatsRollupsIfNeeded(1_736_930_000_000L).shouldBeRight() shouldBe false

                val dims = repo.aggregateDailyDimensionStats(includeClients = true, includePlayerPlatforms = true).shouldBeRight()
                dims.platforms.keys shouldBe setOf("iOS", "Android TV", "tvOS")
                dims.clients.keys shouldBe setOf("Plezy", "Plex for Android (TV)", "Plex for Apple TV")
                dims.playerPlatforms.keys shouldBe
                    setOf(
                        "Plezy" to "iOS",
                        "Plex for Android (TV)" to "Android TV",
                        "Plex for Apple TV" to "tvOS",
                    )
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("computes watchRatioToBp, effectiveCompletions, hybridSublinearWeight, and movie key normalization accurately") {
            // Normal watch ratio clamped to 0..10_000 bp
            watchRatioToBp(watchedDurationSec = 3_600, durationMs = 7_200_000L, isWatched = false) shouldBe 5_000L
            watchRatioToBp(watchedDurationSec = 10_000, durationMs = 7_200_000L, isWatched = true) shouldBe 10_000L
            // Legacy Tautulli row with missing durationMs or watchedDurationSec
            watchRatioToBp(watchedDurationSec = 0, durationMs = 0L, isWatched = true) shouldBe 10_000L
            watchRatioToBp(watchedDurationSec = 0, durationMs = 0L, isWatched = false) shouldBe 0L

            effectiveCompletionsDivisor(85) shouldBe 8_500L
            effectiveCompletionsDivisor(95) shouldBe 8_500L
            effectiveCompletionsDivisor(70) shouldBe 7_000L

            // Aborted play -> E = 0
            effectiveCompletions(completedPlays = 0L, watchRatioBp = 4_000L) shouldBe 0L
            // Two-sitting split (50% + 50%) -> E = 1
            effectiveCompletions(completedPlays = 1L, watchRatioBp = 10_000L) shouldBe 1L
            // Full watch + 3m scrub marked watched -> E = 1
            effectiveCompletions(completedPlays = 2L, watchRatioBp = 10_300L) shouldBe 1L
            // Two genuine watches -> E = 2
            effectiveCompletions(completedPlays = 2L, watchRatioBp = 17_000L) shouldBe 2L

            hybridSublinearWeight(-1.0) shouldBe 0.0
            hybridSublinearWeight(0.0) shouldBe 0.0
            hybridSublinearWeight(0.5) shouldBe 0.5
            hybridSublinearWeight(1.0) shouldBe 1.0
            hybridSublinearWeight(4.0) shouldBe 2.0

            val keyWithYear = normalizeMovieKey("  Amélie  ", 2001)
            parseMovieKey(keyWithYear) shouldBe ("amélie" to 2001)
            val keyNoYear = normalizeMovieKey("  Dune ", null)
            parseMovieKey(keyNoYear) shouldBe ("dune" to null)
            normalizeMovieKey("Dune", 0) shouldBe "dune"
        }

        test("reconcileStatsRollupsInTransaction handles chunked Exposed batch inserts, multi-flush streaming, and empty media batches") {
            val dir = Files.createTempDirectory("miru-rollup-multiflush-")
            val dbPath = dir.resolve("multiflush.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            try {
                val repo = ExposedPlaybackHistoryRepository(handle)
                val baseMs = Instant.parse("2022-01-01T12:00:00Z").toEpochMilli()
                val totalPlays = 1_100
                handle.dataSource.connection.use { conn ->
                    conn.autoCommit = false
                    conn.createStatement().use { stmt ->
                        stmt.executeUpdate(
                            "INSERT INTO media_servers (id, name, server_type, machine_id, base_url, created_at_ms, updated_at_ms) " +
                                "VALUES ('srv-mf', 'Plex', 'PLEX', 'mach-mf', 'http://plex.local', 1000, 1000)",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO users (id, server_id, external_user_id, username, created_at_ms, updated_at_ms) " +
                                "VALUES ('u-mf', 'srv-mf', '1', 'alice', 1000, 1000)",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO history_device_dim " +
                                "(id, fingerprint, player_name, player_platform, player_product, normalized_platform) VALUES " +
                                "(1, 'fp-mf-d1', 'Living Room', 'tvOS', 'Infuse', 'tvOS'), " +
                                "(2, 'fp-mf-d2', 'Living Room', 'Android', 'Plex for Android', 'Android')",
                        )
                        stmt.executeUpdate(
                            "INSERT INTO history_stream_profile_dim (id, fingerprint, media_type, stream_decision, hw_transcode) VALUES " +
                                "(1, 'fp-mf-p1', 'track', 'direct_play', 0), " +
                                "(2, 'fp-mf-p2', 'track', 'transcode', 1), " +
                                "(3, 'fp-mf-p3', 'track', 'transcode', 0), " +
                                "(4, 'fp-mf-p4', 'movie', 'direct_play', 0), " +
                                "(5, 'fp-mf-p5', 'movie', 'transcode', 1), " +
                                "(6, 'fp-mf-p6', 'movie', 'transcode', 0), " +
                                "(7, 'fp-mf-p7', 'episode', 'direct_play', 0), " +
                                "(8, 'fp-mf-p8', 'episode', 'transcode', 1), " +
                                "(9, 'fp-mf-p9', 'episode', 'transcode', 0)",
                        )
                    }
                    conn
                        .prepareStatement(
                            "INSERT INTO history_media_dim " +
                                "(id, server_id, fingerprint, rating_key, media_type, title, year, library_section_key, duration_ms) " +
                                "VALUES (?, 'srv-mf', ?, ?, ?, ?, ?, 'sec-1', 3600000)",
                        ).use { mps ->
                            for (i in 0 until totalPlays) {
                                val isTrack = i < 10
                                val isMovie = !isTrack && i % 2 == 0
                                val mediaType = if (isTrack) "track" else if (isMovie) "movie" else "episode"
                                val year = if (isMovie) 2000 + (i % 25) else null
                                mps.setLong(1, i.toLong() + 1L)
                                mps.setString(2, "fp-mf-m-$i")
                                mps.setString(3, "rk-$i")
                                mps.setString(4, mediaType)
                                mps.setString(5, "Title ${i % 120}")
                                if (year != null) mps.setInt(6, year) else mps.setNull(6, java.sql.Types.INTEGER)
                                mps.addBatch()
                            }
                            mps.executeBatch()
                        }
                    conn
                        .prepareStatement(
                            "INSERT INTO playback_history (" +
                                "id, server_id, user_id, rating_key, view_offset_ms, watched_duration_sec, " +
                                "completion_percent, is_watched, device_dim_id, stream_profile_dim_id, media_dim_id, " +
                                "started_at_ms, stopped_at_ms) VALUES " +
                                "(?, 'srv-mf', 'u-mf', ?, 3600000, ?, 100.0, 1, ?, ?, ?, ?, ?)",
                        ).use { ps ->
                            for (i in 0 until totalPlays) {
                                val stoppedAt = baseMs + i.toLong() * MILLIS_PER_UTC_DAY
                                // First 10 rows are audio (non-movie/episode) to exercise empty media rollup batch in flush 1
                                val isTrack = i < 10
                                val isMovie = !isTrack && i % 2 == 0
                                val typeBase = if (isTrack) 0 else if (isMovie) 3 else 6
                                val decisionOffset =
                                    when {
                                        i % 6 == 0 -> 2
                                        i % 3 == 0 -> 3
                                        else -> 1
                                    }
                                ps.setString(1, "h-mf-$i")
                                ps.setString(2, "rk-$i")
                                ps.setInt(3, 600 + (i % 300))
                                ps.setInt(4, if (i % 2 == 0) 1 else 2)
                                ps.setInt(5, typeBase + decisionOffset)
                                ps.setLong(6, i.toLong() + 1L)
                                ps.setLong(7, stoppedAt - 600_000L)
                                ps.setLong(8, stoppedAt)
                                ps.addBatch()
                            }
                            ps.executeBatch()
                        }
                    conn.commit()
                }

                // 1. Single-flush rebuild (>1,024 unique daily_playback_rollups rows -> exercises chunked JDBC batch flush + remainder)
                repo.reconcileStatsRollupsIfNeeded(baseMs + 2_000L * MILLIS_PER_UTC_DAY).shouldBeRight() shouldBe true
                repo.reconcileStatsRollupsIfNeeded(baseMs + 2_000L * MILLIS_PER_UTC_DAY).shouldBeRight() shouldBe false
                val singleFlushDaily = repo.aggregateDailyPlaybackStats().shouldBeRight()
                val singleFlushDims =
                    repo.aggregateDailyDimensionStats(includeClients = true, includePlayerPlatforms = true).shouldBeRight()
                val expectedWatched = (0 until totalPlays).sumOf { (600 + (it % 300)).toLong() }
                singleFlushDaily.decisions.sumOf { it.playCount } shouldBe totalPlays.toLong()
                singleFlushDaily.decisions.sumOf { it.watchDurationSec } shouldBe expectedWatched

                // 2. Multi-flush streaming rebuild (flushThreshold = 25 -> flush 1 uses JDBC insert, flushes 2+ merge via batchUpsert)
                handle.dataSource.connection.use { conn ->
                    conn.createStatement().use { stmt -> stmt.executeUpdate("DELETE FROM stats_rollup_state") }
                }
                val rebuiltMultiFlush =
                    transaction(handle.database) {
                        reconcileStatsRollupsInTransaction(nowMs = baseMs + 2_001L * MILLIS_PER_UTC_DAY, flushThreshold = 25)
                    }
                rebuiltMultiFlush shouldBe true
                repo.reconcileStatsRollupsIfNeeded(baseMs + 2_001L * MILLIS_PER_UTC_DAY).shouldBeRight() shouldBe false

                repo.aggregateDailyPlaybackStats().shouldBeRight() shouldBe singleFlushDaily
                repo.aggregateDailyDimensionStats(includeClients = true, includePlayerPlatforms = true).shouldBeRight() shouldBe
                    singleFlushDims
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("isCoveredByRebuildCursor, cross-cursor merges, and cache invalidation behave deterministically") {
            isCoveredByRebuildCursor(stoppedAtMs = 6_000L, id = "z", cursorStoppedAtMs = 5_000L, cursorId = "b") shouldBe true
            isCoveredByRebuildCursor(stoppedAtMs = 5_000L, id = "a", cursorStoppedAtMs = 5_000L, cursorId = "b") shouldBe true
            isCoveredByRebuildCursor(stoppedAtMs = 5_000L, id = "b", cursorStoppedAtMs = 5_000L, cursorId = "b") shouldBe true
            isCoveredByRebuildCursor(stoppedAtMs = 5_000L, id = "c", cursorStoppedAtMs = 5_000L, cursorId = "b") shouldBe false
            isCoveredByRebuildCursor(stoppedAtMs = 4_000L, id = "a", cursorStoppedAtMs = 5_000L, cursorId = "b") shouldBe false

            // Cache-invalidating wrapper invalidates only when chunked reconcile rebuilds
            val delegate = mockk<PlaybackHistoryRepository>()
            var invalidations = 0
            val wrapper = StatsInvalidatingPlaybackHistoryRepository(delegate) { invalidations++ }
            coEvery { delegate.reconcileStatsRollupsChunked(any(), any(), any()) } returnsMany
                listOf(
                    Either.Right(RollupReconcileSummary(rebuilt = false)),
                    Either.Right(RollupReconcileSummary(rebuilt = true, chunksProcessed = 2, rowsProcessed = 10L)),
                )
            wrapper.reconcileStatsRollupsChunked().shouldBeRight().rebuilt shouldBe false
            invalidations shouldBe 0
            wrapper.reconcileStatsRollupsChunked().shouldBeRight().rebuilt shouldBe true
            invalidations shouldBe 1

            // Cross-cursor merge during an in-progress rebuild stays exact
            val dir = Files.createTempDirectory("miru-rollup-crosscursor-")
            val dbPath = dir.resolve("crosscursor.db").toString()
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight()
            try {
                val servers = app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository(handle)
                val users = app.hononeko.miru.persistence.exposed.ExposedUserRepository(handle)
                val repo = ExposedPlaybackHistoryRepository(handle)
                servers
                    .upsert(
                        app.hononeko.miru.persistence.model.MediaServerRecord(
                            id = "srv-cc",
                            name = "Plex",
                            serverType = "PLEX",
                            machineId = "mach-cc",
                            baseUrl = "http://plex.local",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                users.upsert(UserRecord("u-cc", "srv-cc", "1", "alice", createdAtMs = 1_000L, updatedAtMs = 1_000L)).shouldBeRight()

                val baseMs = Instant.parse("2025-07-01T12:00:00Z").toEpochMilli()
                val playHigh =
                    PlaybackHistoryRecord(
                        id = "p-high",
                        serverId = "srv-cc",
                        userId = "u-cc",
                        media = MediaMetadataRecord("m-1", "movie", "High", durationMs = 1_000_000L),
                        viewOffsetMs = 500_000L,
                        watchedDurationSec = 500,
                        completionPercent = 50.0,
                        isWatched = false,
                        streamTech = StreamTechRecord("direct_play"),
                        player = PlayerRecord(playerName = "Web"),
                        startedAtMs = baseMs + 10_000L,
                        stoppedAtMs = baseMs + 20_000L,
                    )
                val playLow =
                    playHigh.copy(
                        id = "p-low",
                        media = MediaMetadataRecord("m-2", "movie", "Low", durationMs = 1_000_000L),
                        watchedDurationSec = 300,
                        startedAtMs = baseMs,
                        stoppedAtMs = baseMs + 5_000L,
                    )
                repo.insert(playHigh).shouldBeRight()
                repo.insert(playLow).shouldBeRight()

                // Start rebuild and pause after chunk 1 (covering only playHigh)
                handle.dataSource.connection.use { conn ->
                    conn.createStatement().use { stmt -> stmt.executeUpdate("DELETE FROM stats_rollup_state") }
                }
                transaction(handle.database) {
                    beginOrResumeRollupRebuildInTransaction(baseMs + 30_000L) shouldBe RebuildStartAction.StartedFresh
                    processRollupRebuildChunkInTransaction(chunkSize = 1, nowMs = baseMs + 30_000L) shouldBe
                        RebuildChunkOutcome.MoreChunks(1L)
                }

                // Merge playLow so its stoppedAtMs jumps ABOVE playHigh (crosses below -> above cursor)
                repo
                    .updateMergedSession(playLow.copy(watchedDurationSec = 400, stoppedAtMs = baseMs + 25_000L))
                    .shouldBeRight() shouldBe true
                // Merge playHigh so its stoppedAtMs drops BELOW cursor (crosses above -> below cursor)
                repo
                    .updateMergedSession(playHigh.copy(watchedDurationSec = 600, stoppedAtMs = baseMs + 2_000L))
                    .shouldBeRight() shouldBe true

                val summary = repo.reconcileStatsRollupsChunked(nowMs = baseMs + 40_000L, chunkSize = 1).shouldBeRight()
                summary.rebuilt shouldBe true
                summary.rowsProcessed shouldBe 2L
                repo.aggregateDailyPlaybackStats().shouldBeRight().decisions.sumOf { it.watchDurationSec } shouldBe 1_000L
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }

        test("buildHistoryWhereQuery emits fail-closed 1 = 0 for empty userIds and applies enum column prefixes") {
            val emptyQuery =
                buildHistoryWhereQuery(
                    scope = StatsQueryScope(serverId = "srv-1", userIds = emptySet(), fromMs = 100L, toMs = 200L),
                    prefix = SqlColumnPrefix.PH,
                )
            emptyQuery.sql shouldBe "WHERE ph.server_id = ? AND 1 = 0 AND ph.stopped_at_ms >= ? AND ph.stopped_at_ms <= ?"
            emptyQuery.params shouldBe listOf(SqlParam.Str("srv-1"), SqlParam.LongVal(100L), SqlParam.LongVal(200L))

            val multiQuery =
                buildHistoryWhereQuery(
                    scope = StatsQueryScope(serverId = null, userIds = setOf("u2", "u1"), fromMs = null, toMs = null),
                    prefix = SqlColumnPrefix.R,
                )
            multiQuery.sql shouldBe "WHERE r.user_id IN (?, ?)"
            multiQuery.params shouldBe listOf(SqlParam.Str("u1"), SqlParam.Str("u2"))
        }

        test(
            "isStatsRollupStateInSync detects monthly_dimension_rollups and media-rollup drift " +
                "without false positives across media types",
        ) {
            val dir = Files.createTempDirectory("miru-rollup-sync-drift-")
            val handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dir.resolve("sync.db").toString())).shouldBeRight()
            try {
                val servers = app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository(handle)
                val users = app.hononeko.miru.persistence.exposed.ExposedUserRepository(handle)
                val repo = ExposedPlaybackHistoryRepository(handle)
                servers
                    .upsert(
                        app.hononeko.miru.persistence.model.MediaServerRecord(
                            id = "srv-sync",
                            name = "Plex",
                            serverType = "PLEX",
                            machineId = "mach-sync",
                            baseUrl = "http://plex.local",
                            createdAtMs = 1_000L,
                            updatedAtMs = 1_000L,
                        ),
                    ).shouldBeRight()
                users.upsert(UserRecord("u-sync", "srv-sync", "1", "alice", createdAtMs = 1_000L, updatedAtMs = 1_000L)).shouldBeRight()

                val baseMs = Instant.parse("2026-04-10T12:00:00Z").toEpochMilli()
                val basePlay =
                    PlaybackHistoryRecord(
                        id = "s-movie",
                        serverId = "srv-sync",
                        userId = "u-sync",
                        media = MediaMetadataRecord("m-1", "movie", "Dune", durationMs = 7_200_000L),
                        viewOffsetMs = 7_000_000L,
                        watchedDurationSec = 7_000,
                        completionPercent = 97.0,
                        isWatched = true,
                        streamTech = StreamTechRecord("direct_play"),
                        player = PlayerRecord(playerName = "Apple TV", playerPlatform = "tvOS", playerProduct = "Infuse"),
                        startedAtMs = baseMs,
                        stoppedAtMs = baseMs + 7_000_000L,
                    )
                // Insert all media types: movie, episode, track, live_tv (with channel), live_tv (blank channel), unrolled clip
                repo.insert(basePlay).shouldBeRight()
                repo.insert(
                    basePlay.copy(
                        id = "s-ep",
                        media = MediaMetadataRecord("e-1", "episode", "Pilot", grandparentTitle = "Show A", durationMs = 3_600_000L),
                        watchedDurationSec = 3_500,
                        stoppedAtMs = baseMs + 10_000_000L,
                    ),
                ).shouldBeRight()
                repo.insert(
                    basePlay.copy(
                        id = "s-track",
                        media = MediaMetadataRecord("t-1", "track", "Song", grandparentTitle = "Artist", durationMs = 240_000L),
                        watchedDurationSec = 240,
                        isWatched = true,
                        stoppedAtMs = baseMs + 11_000_000L,
                    ),
                ).shouldBeRight()
                repo.insert(
                    basePlay.copy(
                        id = "s-ltv-named",
                        media = MediaMetadataRecord("l-1", "live_tv", "News", grandparentTitle = "BBC One", durationMs = 1_800_000L),
                        watchedDurationSec = 1_200,
                        isWatched = true,
                        stoppedAtMs = baseMs + 12_000_000L,
                    ),
                ).shouldBeRight()
                repo.insert(
                    basePlay.copy(
                        id = "s-ltv-blank",
                        media = MediaMetadataRecord("l-2", "live_tv", "   ", grandparentTitle = "  ", durationMs = 1_800_000L),
                        watchedDurationSec = 600,
                        isWatched = true,
                        stoppedAtMs = baseMs + 13_000_000L,
                    ),
                ).shouldBeRight()
                repo.insert(
                    basePlay.copy(
                        id = "s-clip",
                        media = MediaMetadataRecord("c-1", "clip", "Trailer", durationMs = 120_000L),
                        watchedDurationSec = 120,
                        isWatched = true,
                        stoppedAtMs = baseMs + 14_000_000L,
                    ),
                ).shouldBeRight()

                // Zero false positives across all 6 media categories!
                repo.reconcileStatsRollupsIfNeeded(baseMs + 20_000_000L).shouldBeRight() shouldBe false

                // 1. Corrupt monthly_dimension_rollups -> drift MUST be detected and rebuilt
                handle.dataSource.connection.use { conn ->
                    conn.createStatement().use { stmt ->
                        stmt.executeUpdate("DELETE FROM monthly_dimension_rollups WHERE dimension_type = 'platform'")
                    }
                }
                repo.reconcileStatsRollupsIfNeeded(baseMs + 21_000_000L).shouldBeRight() shouldBe true
                repo.reconcileStatsRollupsIfNeeded(baseMs + 22_000_000L).shouldBeRight() shouldBe false

                // 2. Wipe ALL THREE media rollup tables identically -> previously undetected because they matched each other!
                handle.dataSource.connection.use { conn ->
                    conn.createStatement().use { stmt ->
                        stmt.executeUpdate("DELETE FROM monthly_media_rollups")
                        stmt.executeUpdate("DELETE FROM server_monthly_media_rollups")
                        stmt.executeUpdate("DELETE FROM yearly_media_rollups")
                    }
                }
                repo.reconcileStatsRollupsIfNeeded(baseMs + 23_000_000L).shouldBeRight() shouldBe true
                repo.reconcileStatsRollupsIfNeeded(baseMs + 24_000_000L).shouldBeRight() shouldBe false

                // 3. Wipe daily_decision_rollups -> drift MUST be detected and rebuilt
                handle.dataSource.connection.use { conn ->
                    conn.createStatement().use { stmt ->
                        stmt.executeUpdate("DELETE FROM daily_decision_rollups")
                    }
                }
                repo.reconcileStatsRollupsIfNeeded(baseMs + 25_000_000L).shouldBeRight() shouldBe true
                repo.reconcileStatsRollupsIfNeeded(baseMs + 26_000_000L).shouldBeRight() shouldBe false

                // 4. Wipe daily_media_rollups and server_daily_media_rollups -> drift MUST be detected and rebuilt
                handle.dataSource.connection.use { conn ->
                    conn.createStatement().use { stmt ->
                        stmt.executeUpdate("DELETE FROM daily_media_rollups")
                    }
                }
                repo.reconcileStatsRollupsIfNeeded(baseMs + 27_000_000L).shouldBeRight() shouldBe true
                repo.reconcileStatsRollupsIfNeeded(baseMs + 28_000_000L).shouldBeRight() shouldBe false

                handle.dataSource.connection.use { conn ->
                    conn.createStatement().use { stmt ->
                        stmt.executeUpdate("DELETE FROM server_daily_media_rollups")
                    }
                }
                repo.reconcileStatsRollupsIfNeeded(baseMs + 29_000_000L).shouldBeRight() shouldBe true
                repo.reconcileStatsRollupsIfNeeded(baseMs + 30_000_000L).shouldBeRight() shouldBe false

                // Verify top media rollups were restored accurately
                val topMedia = repo.aggregateTopMediaStats().shouldBeRight()
                topMedia.topMovies.size shouldBe 1
                topMedia.topShows.size shouldBe 1
            } finally {
                handle.close()
                dir.toFile().deleteRecursively()
            }
        }
    })
