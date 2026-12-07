package app.hononeko.miru.persistence

import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.repository.ExposedLibraryRepository
import app.hononeko.miru.persistence.repository.ExposedMediaServerRepository
import app.hononeko.miru.persistence.repository.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.repository.ExposedUserRepository
import app.hononeko.miru.analytics.service.StatsOverviewService
import app.hononeko.miru.analytics.service.WrappedStatsService
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.doubles.shouldBeLessThan
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldBeSameInstanceAs
import org.postgresql.PGConnection
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.Locale
import java.util.Random

private const val BENCH_PLAY_COUNT = 100_000
private const val BENCH_COPY_CHUNK_ROWS = 5_000
private const val BENCH_DAYS_SPAN = 1_095
private const val BENCH_DAY_MS = 86_400_000L
private const val LOCAL_BENCH_LATENCY_BUDGET_MS = 25.0
private const val CI_BENCH_LATENCY_BUDGET_MS = 150.0
private const val BENCH_BUDGET_PROPERTY = "miru.bench.budgetMs"
private const val BENCH_RUNS = 5
private const val NANOS_PER_MS = 1_000_000.0
private val BENCH_NOW_MS = Instant.parse("2026-04-15T12:00:00Z").toEpochMilli()
private val BENCH_PLATFORMS = listOf("tvOS", "Android", "iOS", "Chrome", "Roku", "WebOS", "Windows", "macOS")
private val BENCH_CLIENTS =
    listOf("Plex for Apple TV", "Plex for Android", "Infuse", "Plex Web", "Plex for Roku", "Jellyfin Web", "Plex HTPC", "Swiftfin")

private fun resolveBenchLatencyBudgetMs(): Double =
    System
        .getProperty(BENCH_BUDGET_PROPERTY)
        ?.toDoubleOrNull()
        ?.takeIf { it > 0.0 }
        ?: if (System.getenv("CI").equals("true", ignoreCase = true)) {
            CI_BENCH_LATENCY_BUDGET_MS
        } else {
            LOCAL_BENCH_LATENCY_BUDGET_MS
        }

class PostgresRepositoryIntegrationTest :
    FunSpec({
        var handle: DatabaseHandle? = null

        fun requireHandle(): DatabaseHandle = checkNotNull(handle) { "Postgres handle not initialized" }

        beforeSpec {
            handle =
                DatabaseFactory
                    .createAndMigrate(SharedPostgresContainer.createDatabaseConfig("miru_test", maxPoolSize = 4))
                    .shouldBeRight()
        }

        afterSpec {
            handle?.close()
        }

        test("passes DatabaseReadinessCheck, shares single pool handle, and redacts passwords on connection errors") {
            val db = requireHandle()
            db.dialect shouldBe DatabaseDialect.POSTGRES
            db.readDataSource shouldBeSameInstanceAs db.dataSource
            db.readDatabase shouldBeSameInstanceAs db.database
            DatabaseReadinessCheck(db).check().shouldBeRight()

            val secretPassword = "super-secret-pg-password-999"
            val failed =
                DatabaseFactory
                    .createAndMigrate(
                        DatabaseConfig.Postgres(
                            url = SharedPostgresContainer.jdbcUrl,
                            user = "nonexistent_user",
                            password = secretPassword,
                            maxPoolSize = 2,
                        ),
                    ).shouldBeLeft()
            failed.message shouldNotContain secretPassword
        }

        test("V8 marks existing SSO accounts AUTO only when their links are all email matches") {
            assertMediaUserLinkModeBackfill(
                SharedPostgresContainer.createDatabaseConfig("miru_link_mode_backfill", maxPoolSize = 2),
            )
        }

        test("V16 and V17 index the plays and library items an existing database already has") {
            assertQueryIndexesBuildOverExistingRows(
                SharedPostgresContainer.createDatabaseConfig("miru_query_indexes", maxPoolSize = 2),
            )
        }

        test("V41 backfills deterministic unique slugs for existing media servers") {
            assertMediaServerSlugBackfill(
                SharedPostgresContainer.createDatabaseConfig("miru_server_slug_backfill", maxPoolSize = 2),
            )
        }

        test("V50 backfills Star Schema dimensions cleanly when upgrading from V44") {
            assertStarSchemaUpgradeFromV44(
                SharedPostgresContainer.createDatabaseConfig("miru_star_schema_upgrade", maxPoolSize = 2),
            )
        }

        test("cold overview, user, and wrapped stats complete within latency budget at 100k plays on PostgreSQL") {
            val benchHandle =
                DatabaseFactory
                    .createAndMigrate(SharedPostgresContainer.createDatabaseConfig("miru_stats_100k_bench", maxPoolSize = 4))
                    .shouldBeRight()
            try {
                val servers = ExposedMediaServerRepository(benchHandle)
                val users = ExposedUserRepository(benchHandle)
                val library = ExposedLibraryRepository(benchHandle)
                val history = ExposedPlaybackHistoryRepository(benchHandle)

                seedBenchmarkTopology(servers, users, library)
                seedBenchmarkPlaysJdbc(benchHandle)

                val rebuildStart = System.nanoTime()
                history.reconcileStatsRollupsIfNeeded(BENCH_NOW_MS).shouldBeRight() shouldBe true
                val rebuildMs = (System.nanoTime() - rebuildStart) / NANOS_PER_MS
                history.reconcileStatsRollupsIfNeeded(BENCH_NOW_MS).shouldBeRight() shouldBe false

                benchHandle.dataSource.connection.use { conn ->
                    conn.autoCommit = true
                    conn.createStatement().use { stmt ->
                        stmt.execute(
                            "VACUUM ANALYZE playback_history, daily_playback_rollups, " +
                                "monthly_decision_rollups, monthly_dimension_rollups, " +
                                "monthly_media_rollups, server_monthly_media_rollups, " +
                                "yearly_media_rollups, stats_rollup_state",
                        )
                    }
                }

                // Cold services with statsCache = null so every call hits PostgreSQL directly
                val overviewService =
                    StatsOverviewService(
                        analyticsQueryRepository = history,
                        userRepository = users,
                        clock = { BENCH_NOW_MS },
                        libraryRepository = library,
                        statsCache = null,
                    )
                val wrappedService =
                    WrappedStatsService(
                        analyticsQueryRepository = history,
                        userRepository = users,
                        clock = { BENCH_NOW_MS },
                        libraryRepository = library,
                        statsCache = null,
                    )
                val admin = MiruPrincipal(accountId = "acc-admin", username = "admin", role = MiruRole.ADMIN)
                val sampleUserId = "bench-u-0"

                val overviewAll = overviewService.getOverviewStats(admin, "all").shouldBeRight()
                overviewAll.totalPlays shouldBe BENCH_PLAY_COUNT.toLong()
                overviewAll.topMovies shouldHaveSize 10
                overviewAll.topShows shouldHaveSize 10
                overviewAll.playsPerDay.all { it.media.isEmpty() && it.users.isNotEmpty() } shouldBe true

                val overview365d = overviewService.getOverviewStats(admin, "365d").shouldBeRight()
                overview365d.totalPlays shouldBeGreaterThan 25_000L
                overview365d.topMovies shouldHaveSize 10
                overview365d.topShows shouldHaveSize 10

                val userAll = overviewService.getUserStats(admin, sampleUserId, "all").shouldBeRight()
                userAll.totalPlays shouldBeGreaterThan 8_000L
                userAll.mostRewatched.shouldNotBeEmpty()
                userAll.topPlatforms.shouldNotBeEmpty()
                userAll.libraryBreakdown.shouldNotBeEmpty()

                val user365d = overviewService.getUserStats(admin, sampleUserId, "365d").shouldBeRight()
                user365d.totalPlays shouldBeGreaterThan 2_000L

                val wrapped2025 = wrappedService.getWrappedStats(admin, "2025").shouldBeRight()
                wrapped2025.totalPlays shouldBeGreaterThan 25_000L
                wrapped2025.topMovies shouldHaveSize 10
                wrapped2025.topShows shouldHaveSize 10
                wrapped2025.mostRewatched.shouldNotBeEmpty()
                wrapped2025.topClients.shouldNotBeEmpty()

                val benchmarks =
                    listOf(
                        "getOverviewStats(admin, all)" to suspend { overviewService.getOverviewStats(admin, "all").shouldBeRight() },
                        "getOverviewStats(admin, 365d)" to suspend { overviewService.getOverviewStats(admin, "365d").shouldBeRight() },
                        "getUserStats(admin, userId, all)" to
                            suspend { overviewService.getUserStats(admin, sampleUserId, "all").shouldBeRight() },
                        "getUserStats(admin, userId, 365d)" to
                            suspend { overviewService.getUserStats(admin, sampleUserId, "365d").shouldBeRight() },
                        "getWrappedStats(admin, 2025)" to suspend { wrappedService.getWrappedStats(admin, "2025").shouldBeRight() },
                    )

                // Warm up JVM JIT across each benchmark path while statsCache stays null (every call hits PostgreSQL)
                repeat(2) {
                    for ((_, call) in benchmarks) {
                        call()
                    }
                }

                val latencyBudgetMs = resolveBenchLatencyBudgetMs()
                val formattedBudget = String.format(Locale.US, "%.1f", latencyBudgetMs)
                println(
                    String.format(
                        Locale.US,
                        "=== MRU-79 100k-Play PostgreSQL Cold Stats Benchmark (rebuild=%.1f ms, budget=%sms) ===",
                        rebuildMs,
                        formattedBudget,
                    ),
                )
                val medians = mutableListOf<Pair<String, Double>>()
                for ((label, call) in benchmarks) {
                    val samples =
                        List(BENCH_RUNS) {
                            val start = System.nanoTime()
                            call()
                            (System.nanoTime() - start) / NANOS_PER_MS
                        }.sorted()
                    val median = samples[samples.size / 2]
                    medians += label to median
                    println(
                        String.format(
                            Locale.US,
                            "  %-36s min=%5.2f ms  median=%5.2f ms  max=%5.2f ms",
                            label,
                            samples.first(),
                            median,
                            samples.last(),
                        ),
                    )
                }
                val allMedians = medians.joinToString { (k, v) -> "$k=%.2fms".format(Locale.US, v) }
                for ((label, median) in medians) {
                    withClue("$label exceeded budget=${formattedBudget}ms (all medians: $allMedians)") {
                        median shouldBeLessThan latencyBudgetMs
                    }
                }
            } finally {
                benchHandle.close()
            }
        }

        include(repositoryContractSpec { requireHandle() })
        include(referenceSnapshotContractSpec { requireHandle() })
        include(statsCacheContractSpec { requireHandle() })
        include(analyticsPushdownParitySpec { requireHandle() })
        include(limitBoundaryContractSpec { requireHandle() })
        include(transactionRunnerContractSpec { requireHandle() })
    })

private suspend fun seedBenchmarkTopology(
    servers: ExposedMediaServerRepository,
    users: ExposedUserRepository,
    library: ExposedLibraryRepository,
) {
    for (s in 1..2) {
        val serverId = "bench-srv-$s"
        servers
            .upsert(
                MediaServerRecord(
                    id = serverId,
                    name = "Bench Server $s",
                    serverType = if (s == 1) "PLEX" else "JELLYFIN",
                    machineId = "bench-mach-$s",
                    baseUrl = "http://bench-$s.local",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                ),
            ).shouldBeRight()
        library
            .upsertSection(LibrarySectionRecord(serverId, "sec-movies", "Movies", "movie", updatedAtMs = 1_000L))
            .shouldBeRight()
        library
            .upsertSection(LibrarySectionRecord(serverId, "sec-tv", "TV Shows", "show", updatedAtMs = 1_000L))
            .shouldBeRight()
    }
    for (u in 0 until 10) {
        val serverId = if (u < 5) "bench-srv-1" else "bench-srv-2"
        users
            .upsert(
                UserRecord(
                    id = "bench-u-$u",
                    serverId = serverId,
                    externalUserId = "ext-u-$u",
                    username = "user$u",
                    displayName = "User $u",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                ),
            ).shouldBeRight()
    }
}

private fun seedBenchmarkPlaysJdbc(handle: DatabaseHandle) {
    val random = Random(20260415L)
    val copySql =
        """
        COPY playback_history (
            id, server_id, user_id, rating_key, media_type, title, grandparent_title,
            thumb_path, library_section_key, duration_ms, view_offset_ms, watched_duration_sec,
            paused_duration_sec, completion_percent, is_watched, stream_decision, hw_transcode,
            player_name, player_platform, player_product, started_at_ms, stopped_at_ms
        ) FROM STDIN WITH (FORMAT text)
        """.trimIndent()

    handle.dataSource.connection.use { conn ->
        conn.autoCommit = false
        val copyIn = conn.unwrap(PGConnection::class.java).copyAPI.copyIn(copySql)
        val buffer = StringBuilder(BENCH_COPY_CHUNK_ROWS * 192)
        try {
            for (i in 1..BENCH_PLAY_COUNT) {
                appendBenchmarkPlayCopyRow(buffer, i, random)
                if (i % BENCH_COPY_CHUNK_ROWS == 0) {
                    val bytes = buffer.toString().toByteArray(StandardCharsets.UTF_8)
                    copyIn.writeToCopy(bytes, 0, bytes.size)
                    buffer.setLength(0)
                }
            }
            if (buffer.isNotEmpty()) {
                val bytes = buffer.toString().toByteArray(StandardCharsets.UTF_8)
                copyIn.writeToCopy(bytes, 0, bytes.size)
            }
            copyIn.endCopy()
            conn.commit()
        } catch (ex: Throwable) {
            runCatching { copyIn.cancelCopy() }
            runCatching { conn.rollback() }
            throw ex
        }
    }
}

private fun appendBenchmarkPlayCopyRow(
    sb: StringBuilder,
    i: Int,
    random: Random,
) {
    val userIdx = random.nextInt(10)
    val serverId = if (userIdx < 5) "bench-srv-1" else "bench-srv-2"
    val userId = "bench-u-$userIdx"
    val isMovie = random.nextInt(100) < 40
    val mediaType = if (isMovie) "movie" else "episode"
    val ratingKey: String
    val title: String
    val grandparentTitle: String
    val sectionKey: String
    val durationMs: Long
    if (isMovie) {
        val m = random.nextInt(500)
        ratingKey = "mov-$m"
        title = "Movie Title $m"
        grandparentTitle = "\\N"
        sectionKey = "sec-movies"
        durationMs = 7_200_000L
    } else {
        val s = random.nextInt(150)
        val ep = random.nextInt(10)
        ratingKey = "ep-$s-$ep"
        title = "Episode $ep"
        grandparentTitle = "Show Series $s"
        sectionKey = "sec-tv"
        durationMs = 2_700_000L
    }
    val daysAgo = random.nextInt(BENCH_DAYS_SPAN).toLong()
    val stoppedAtMs = BENCH_NOW_MS - daysAgo * BENCH_DAY_MS - random.nextInt(BENCH_DAY_MS.toInt()).toLong()
    val watchedSec = 300 + random.nextInt(if (isMovie) 6_900 else 2_400)
    val completion = ((watchedSec * 1_000.0 / durationMs) * 100.0).coerceIn(0.0, 100.0)
    val isWatched = completion >= 85.0
    val decisionRoll = random.nextInt(100)
    val decision =
        when {
            decisionRoll < 65 -> "direct_play"
            decisionRoll < 80 -> "direct_stream"
            else -> "transcode"
        }
    val hwTranscode = decision == "transcode" && random.nextInt(100) < 60
    val platformIdx = random.nextInt(BENCH_PLATFORMS.size)
    val clientIdx = random.nextInt(BENCH_CLIENTS.size)

    sb
        .append("bench-play-").append(i).append('\t')
        .append(serverId).append('\t')
        .append(userId).append('\t')
        .append(ratingKey).append('\t')
        .append(mediaType).append('\t')
        .append(title).append('\t')
        .append(grandparentTitle).append('\t')
        .append("/library/metadata/").append(ratingKey).append("/thumb\t")
        .append(sectionKey).append('\t')
        .append(durationMs).append('\t')
        .append(watchedSec * 1_000L).append('\t')
        .append(watchedSec).append("\t0\t")
        .append(completion).append('\t')
        .append(if (isWatched) 't' else 'f').append('\t')
        .append(decision).append('\t')
        .append(if (hwTranscode) 't' else 'f').append('\t')
        .append("Player ").append(clientIdx).append('\t')
        .append(BENCH_PLATFORMS[platformIdx]).append('\t')
        .append(BENCH_CLIENTS[clientIdx]).append('\t')
        .append(stoppedAtMs - watchedSec * 1_000L).append('\t')
        .append(stoppedAtMs).append('\n')
}
