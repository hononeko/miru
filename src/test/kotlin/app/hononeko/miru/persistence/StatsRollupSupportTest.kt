package app.hononeko.miru.persistence

import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.persistence.repository.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.MILLIS_PER_UTC_DAY
import app.hononeko.miru.persistence.repository.averageCompletionPercentFromBp
import app.hononeko.miru.persistence.repository.completionPercentToBp
import app.hononeko.miru.persistence.repository.normalizeClientKey
import app.hononeko.miru.persistence.repository.normalizeLibrarySectionKey
import app.hononeko.miru.persistence.repository.normalizePlatformKey
import app.hononeko.miru.persistence.repository.normalizeShowKey
import app.hononeko.miru.persistence.repository.normalizeShowTitle
import app.hononeko.miru.persistence.repository.rollupUtcMonth
import app.hononeko.miru.persistence.repository.splitRangeByUtcDay
import app.hononeko.miru.persistence.repository.splitRangeByUtcMonth
import app.hononeko.miru.persistence.repository.utcMonthEndMs
import app.hononeko.miru.persistence.repository.utcMonthStartMs
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.flywaydb.core.Flyway
import java.nio.file.Files
import java.sql.DriverManager
import java.time.Instant

class StatsRollupSupportTest :
    FunSpec({
        test("normalizes show titles, platforms, clients, library keys, and completion basis points deterministically") {
            completionPercentToBp(97.225) shouldBe 9723L
            averageCompletionPercentFromBp(0L, 0L) shouldBe 0.0
            averageCompletionPercentFromBp(19_445L, 2L) shouldBe 97.23

            normalizeShowTitle("  Über Show  ", "Pilot") shouldBe "Über Show"
            normalizeShowTitle("   ", "  Standalone  ") shouldBe "Standalone"
            normalizeShowTitle(null, "  Episode Title  ") shouldBe "Episode Title"
            normalizeShowKey("  ÜBER SHOW ", "Pilot") shouldBe "über show"

            normalizePlatformKey("  tvOS ", "Plex") shouldBe "tvOS"
            normalizePlatformKey("   ", " Infuse ") shouldBe "Infuse"
            normalizePlatformKey(null, "  ") shouldBe "Unknown"

            normalizeClientKey("  Plex Web ", "Chrome") shouldBe "Plex Web"
            normalizeClientKey("  ", " Living Room ") shouldBe "Living Room"
            normalizeClientKey(null, null) shouldBe "Unknown"

            normalizeLibrarySectionKey("sec-1") shouldBe "sec-1"
            normalizeLibrarySectionKey("   ") shouldBe ""
            normalizeLibrarySectionKey(null) shouldBe ""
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
                } finally {
                    handle.close()
                }
            } finally {
                dir.toFile().deleteRecursively()
            }
        }
    })
