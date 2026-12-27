package app.hononeko.miru.persistence

import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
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
import io.kotest.matchers.string.shouldContainIgnoringCase
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldNotBeSameInstanceAs
import org.jetbrains.exposed.v1.jdbc.insert
import org.postgresql.PGConnection
import java.nio.charset.StandardCharsets
import java.time.Instant
import java.util.Locale
import java.util.Random
import app.hononeko.miru.persistence.port.DatabaseDialect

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

        test("passes DatabaseReadinessCheck, separates write and read pools with read-only & statement_timeout, and redacts passwords") {
            val db = requireHandle()
            db.dialect shouldBe DatabaseDialect.POSTGRES
            db.readDataSource shouldNotBeSameInstanceAs db.dataSource
            db.readDatabase shouldNotBeSameInstanceAs db.database
            db.dataSource.poolName shouldBe "miru-postgres"
            db.readDataSource.poolName shouldBe "miru-postgres-reader"
            DatabaseReadinessCheck(db).check().shouldBeRight()

            val writeReadOnly =
                db.database
                    .exposedQuery("check_pg_writer_settings") {
                        exec("SHOW default_transaction_read_only") { rs ->
                            rs.next()
                            rs.getString(1)
                        }
                    }.shouldBeRight()
            writeReadOnly shouldBe "off"

            val readerReadOnly =
                db.readDatabase
                    .exposedReadQuery("check_pg_reader_settings") {
                        exec("SHOW default_transaction_read_only") { rs ->
                            rs.next()
                            rs.getString(1)
                        }
                    }.shouldBeRight()
            readerReadOnly shouldBe "on"

            val writeAppName =
                db.database
                    .exposedQuery("check_pg_writer_app_name") {
                        exec("SHOW application_name") { rs ->
                            rs.next()
                            rs.getString(1)
                        }
                    }.shouldBeRight()
            writeAppName shouldBe "miru-postgres"

            val readerAppName =
                db.readDatabase
                    .exposedReadQuery("check_pg_reader_app_name") {
                        exec("SHOW application_name") { rs ->
                            rs.next()
                            rs.getString(1)
                        }
                    }.shouldBeRight()
            readerAppName shouldBe "miru-postgres-reader"

            // Accidental writes on readDatabase must fail loudly on PostgreSQL too
            val readOnlyWriteErr =
                db.readDatabase
                    .exposedQuery("pg_accidental_write_on_reader") {
                        app.hononeko.miru.persistence.table.MediaServersTable.insert {
                            it[id] = "srv-pg-ro-fail"
                            it[name] = "ShouldFail"
                            it[serverType] = "PLEX"
                            it[machineId] = "mach-pg-ro-fail"
                            it[baseUrl] = "http://ro.local:32400"
                            it[createdAtMs] = 1_000L
                            it[updatedAtMs] = 1_000L
                        }
                    }.shouldBeLeft()
            readOnlyWriteErr.message shouldContainIgnoringCase "read-only"

            // Explicit readUrl, readMaxPoolSize, and per-pool statement_timeout are honored
            val customConfig =
                SharedPostgresContainer
                    .createDatabaseConfig("miru_read_pool_custom", maxPoolSize = 2)
                    .copy(
                        readUrl = SharedPostgresContainer.createDatabaseConfig("miru_read_pool_custom").url,
                        readMaxPoolSize = 3,
                        statementTimeoutMs = 15_000,
                        readStatementTimeoutMs = 45_000,
                    )
            DatabaseFactory.createAndMigrate(customConfig).shouldBeRight().use { customHandle ->
                customHandle.dataSource.maximumPoolSize shouldBe 2
                customHandle.readDataSource.maximumPoolSize shouldBe 3
                val writeTimeout =
                    customHandle.database
                        .exposedQuery("check_pg_write_timeout") {
                            exec("SHOW statement_timeout") { rs ->
                                rs.next()
                                rs.getString(1)
                            }
                        }.shouldBeRight()
                val readTimeout =
                    customHandle.readDatabase
                        .exposedReadQuery("check_pg_read_timeout") {
                            exec("SHOW statement_timeout") { rs ->
                                rs.next()
                                rs.getString(1)
                            }
                        }.shouldBeRight()
                writeTimeout shouldBe "15s"
                readTimeout shouldBe "45s"
            }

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

        test("V59 backfills Canonical Media Graph cleanly when upgrading from V56") {
            assertMediaGraphUpgradeFromV56(
                SharedPostgresContainer.createDatabaseConfig("miru_media_graph_upgrade", maxPoolSize = 2),
            )
        }

        test("V60 resets metadata_synced_at_ms only for unenriched episodes when upgrading from V59") {
            assertEpisodeMetadataResetUpgradeFromV59(
                SharedPostgresContainer.createDatabaseConfig("miru_episode_meta_upgrade", maxPoolSize = 2),
            )
        }

        test("V61 creates server_excluded_libraries with composite PK and cascade delete when upgrading from V60") {
            assertServerExcludedLibrariesUpgradeFromV60(
                SharedPostgresContainer.createDatabaseConfig("miru_excluded_libraries_upgrade", maxPoolSize = 2),
            )
        }

        test("V62 creates library_bundles and library_bundle_members with unique member PK and cascade delete from V61") {
            assertLibraryBundlesUpgradeFromV61(
                SharedPostgresContainer.createDatabaseConfig("miru_library_bundles_upgrade", maxPoolSize = 2),
            )
        }

        test("V63 and V64 index secondary GUIDs and merge split cross-server media entities from V62") {
            assertMediaGraphReconciliationUpgradeFromV62(
                SharedPostgresContainer.createDatabaseConfig("miru_media_graph_reconcile", maxPoolSize = 2),
            )
        }

        test("creates and drops PostgreSQL BRIN index on playback_history(stopped_at_ms) according to DATABASE_PG_BRIN_ENABLED") {
            val baseConfig =
                SharedPostgresContainer
                    .createDatabaseConfig("miru_pg_brin_opt_in", maxPoolSize = 4)
                    .copy(statementTimeoutMs = 15_000)
            val defaultHandle = DatabaseFactory.createAndMigrate(baseConfig).shouldBeRight()
            try {
                indexColumns(defaultHandle, PostgresStorageTuning.BRIN_INDEX_NAME) shouldBe emptyList()
                // Concurrent multi-replica enable race serializes cleanly via PostgreSQL advisory lock
                val startBarrier = java.util.concurrent.CountDownLatch(1)
                val pool = java.util.concurrent.Executors.newFixedThreadPool(4)
                try {
                    val futures =
                        (1..4).map {
                            pool.submit {
                                startBarrier.await()
                                PostgresStorageTuning.reconcileBrinIndex(
                                    dataSource = defaultHandle.dataSource,
                                    enabled = true,
                                    statementTimeoutMs = 15_000,
                                )
                            }
                        }
                    startBarrier.countDown()
                    futures.forEach { it.get() }
                } finally {
                    pool.shutdownNow()
                }
            } finally {
                defaultHandle.close()
            }

            val brinHandle = DatabaseFactory.createAndMigrate(baseConfig.copy(brinIndexEnabled = true)).shouldBeRight()
            try {
                brinHandle.dataSource.connection.use { conn ->
                    conn.createStatement().use { stmt ->
                        stmt
                            .executeQuery(
                                """
                                SELECT am.amname, pg_get_indexdef(c.oid, 1, true), i.indisvalid
                                FROM pg_class c
                                JOIN pg_index i ON i.indexrelid = c.oid
                                JOIN pg_am am ON am.oid = c.relam
                                WHERE c.relname = '${PostgresStorageTuning.BRIN_INDEX_NAME}'
                                """.trimIndent(),
                            ).use { rs ->
                                rs.next() shouldBe true
                                rs.getString(1) shouldBe "brin"
                                rs.getString(2) shouldBe "stopped_at_ms"
                                rs.getBoolean(3) shouldBe true
                            }
                        stmt.executeQuery("SHOW statement_timeout").use { rs ->
                            rs.next() shouldBe true
                            rs.getString(1) shouldBe "15s"
                        }
                    }
                }
                // Idempotent on subsequent startups while enabled
                PostgresStorageTuning.reconcileBrinIndex(brinHandle.dataSource, enabled = true, statementTimeoutMs = 15_000)
            } finally {
                brinHandle.close()
            }

            // Disabling DATABASE_PG_BRIN_ENABLED automatically drops the BRIN index online on startup and restores statement_timeout
            val revertedHandle = DatabaseFactory.createAndMigrate(baseConfig.copy(brinIndexEnabled = false)).shouldBeRight()
            try {
                indexColumns(revertedHandle, PostgresStorageTuning.BRIN_INDEX_NAME) shouldBe emptyList()
                revertedHandle.dataSource.connection.use { conn ->
                    conn.createStatement().use { stmt ->
                        stmt.executeQuery("SHOW statement_timeout").use { rs ->
                            rs.next() shouldBe true
                            rs.getString(1) shouldBe "15s"
                        }
                    }
                }
                // Idempotent no-op when already absent
                PostgresStorageTuning.reconcileBrinIndex(revertedHandle.dataSource, enabled = false, statementTimeoutMs = 15_000) shouldBe
                    null
                indexColumns(revertedHandle, PostgresStorageTuning.BRIN_INDEX_NAME) shouldBe emptyList()
            } finally {
                revertedHandle.close()
            }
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
                            "VACUUM ANALYZE playback_history, history_device_dim, history_stream_profile_dim, " +
                                "history_media_dim, media_entities, media_entity_keys, daily_playback_rollups, " +
                                "hourly_playback_rollups, server_hourly_playback_rollups, " +
                                "monthly_stream_tech_rollups, " +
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
                overviewAll.granularity shouldBe "month"
                overviewAll.totalPlays shouldBe BENCH_PLAY_COUNT.toLong()
                overviewAll.topMovies shouldHaveSize 10
                overviewAll.topShows shouldHaveSize 10
                overviewAll.playsPerDay.all { it.media.isEmpty() && it.users.isEmpty() && it.endDate != null } shouldBe true

                val overview365d = overviewService.getOverviewStats(admin, "365d").shouldBeRight()
                overview365d.granularity shouldBe "week"
                overview365d.totalPlays shouldBeGreaterThan 25_000L
                overview365d.topMovies shouldHaveSize 10
                overview365d.topShows shouldHaveSize 10
                overview365d.playsPerDay.all { it.media.isEmpty() && it.users.isEmpty() && it.endDate != null } shouldBe true

                val userAll = overviewService.getUserStats(admin, sampleUserId, "all").shouldBeRight()
                userAll.granularity shouldBe "month"
                userAll.totalPlays shouldBeGreaterThan 8_000L
                userAll.mostRewatched.shouldNotBeEmpty()
                userAll.topPlatforms.shouldNotBeEmpty()
                userAll.libraryBreakdown.shouldNotBeEmpty()

                val user365d = overviewService.getUserStats(admin, sampleUserId, "365d").shouldBeRight()
                user365d.granularity shouldBe "week"
                user365d.totalPlays shouldBeGreaterThan 2_000L

                val wrapped2025 = wrappedService.getWrappedStats(admin, "2025").shouldBeRight()
                wrapped2025.totalPlays shouldBeGreaterThan 25_000L
                wrapped2025.topMovies shouldHaveSize 10
                wrapped2025.topShows shouldHaveSize 10
                wrapped2025.mostRewatched.shouldNotBeEmpty()
                wrapped2025.topClients.shouldNotBeEmpty()

                val benchmarks: List<Pair<String, suspend () -> Unit>> =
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
        include(libraryExclusionContractSpec { requireHandle() })
        include(libraryBundleContractSpec { requireHandle() })
        include(referenceSnapshotContractSpec { requireHandle() })
        include(statsCacheContractSpec { requireHandle() })
        include(analyticsPushdownParitySpec { requireHandle() })
        include(limitBoundaryContractSpec { requireHandle() })
        include(transactionRunnerContractSpec { requireHandle() })
        include(mediaRequestContractSpec { requireHandle() })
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

private data class BenchDimCatalog(
    val deviceIds: Map<Pair<Int, Int>, Int>,
    val profileIds: Map<Triple<Boolean, String, Boolean>, Int>,
    val movieMediaIds: Map<Pair<String, Int>, Long>,
    val episodeMediaIds: Map<Triple<String, Int, Int>, Long>,
)

private fun seedBenchmarkEntitiesJdbc(conn: java.sql.Connection): Pair<Map<Int, Long>, Map<Int, Long>> {
    val movieEntityIds = HashMap<Int, Long>(500)
    val showEntityIds = HashMap<Int, Long>(150)
    val copyEntitiesSql =
        """
        COPY media_entities (
            id, canonical_key, media_type, title, norm_title, is_available, last_synced_at_ms
        ) FROM STDIN WITH (FORMAT text)
        """.trimIndent()
    val entitiesCopyIn = conn.unwrap(PGConnection::class.java).copyAPI.copyIn(copyEntitiesSql)
    val eb = StringBuilder(64 * 1024)
    var nextEntityId = 1L
    for (m in 0 until 500) {
        val eid = nextEntityId++
        movieEntityIds[m] = eid
        eb
            .append(eid).append('\t').append("fallback:movie:movie title ").append(m).append("::")
            .append('\t').append("movie").append('\t').append("Movie Title ").append(m)
            .append('\t').append("movie title ").append(m).append('\t').append('f').append('\t').append("1000\n")
    }
    for (show in 0 until 150) {
        val eid = nextEntityId++
        showEntityIds[show] = eid
        eb
            .append(eid).append('\t').append("fallback:show:show series ").append(show).append("::")
            .append('\t').append("show").append('\t').append("Show Series ").append(show)
            .append('\t').append("show series ").append(show).append('\t').append('f').append('\t').append("1000\n")
    }
    val entityBytes = eb.toString().toByteArray(StandardCharsets.UTF_8)
    entitiesCopyIn.writeToCopy(entityBytes, 0, entityBytes.size)
    entitiesCopyIn.endCopy()
    conn.createStatement().use { stmt ->
        stmt.execute("SELECT setval(pg_get_serial_sequence('media_entities', 'id'), $nextEntityId, false)")
    }
    return movieEntityIds to showEntityIds
}

private fun seedBenchmarkDimsJdbc(conn: java.sql.Connection): BenchDimCatalog {
    val deviceIds = HashMap<Pair<Int, Int>, Int>()
    conn
        .prepareStatement(
            "INSERT INTO history_device_dim (fingerprint, player_name, player_platform, player_product, normalized_platform) " +
                "VALUES (?, ?, ?, ?, ?) RETURNING id",
        ).use { ps ->
            for (p in BENCH_PLATFORMS.indices) {
                for (c in BENCH_CLIENTS.indices) {
                    ps.setString(1, "bench-dev-$p-$c")
                    ps.setString(2, "Player $c")
                    ps.setString(3, BENCH_PLATFORMS[p])
                    ps.setString(4, BENCH_CLIENTS[c])
                    ps.setString(5, BENCH_PLATFORMS[p])
                    ps.executeQuery().use { rs ->
                        rs.next()
                        deviceIds[p to c] = rs.getInt(1)
                    }
                }
            }
        }

    val profileIds = HashMap<Triple<Boolean, String, Boolean>, Int>()
    val profileSpecs =
        listOf(
            "direct_play" to false,
            "direct_stream" to false,
            "transcode" to false,
            "transcode" to true,
        )
    conn
        .prepareStatement(
            "INSERT INTO history_stream_profile_dim (fingerprint, media_type, stream_decision, hw_transcode) " +
                "VALUES (?, ?, ?, ?) RETURNING id",
        ).use { ps ->
            for (isMovie in listOf(true, false)) {
                val mediaType = if (isMovie) "movie" else "episode"
                for ((decision, hw) in profileSpecs) {
                    ps.setString(1, "bench-prof-$mediaType-$decision-$hw")
                    ps.setString(2, mediaType)
                    ps.setString(3, decision)
                    ps.setBoolean(4, hw)
                    ps.executeQuery().use { rs ->
                        rs.next()
                        profileIds[Triple(isMovie, decision, hw)] = rs.getInt(1)
                    }
                }
            }
        }

    val (movieEntityIds, showEntityIds) = seedBenchmarkEntitiesJdbc(conn)

    val movieMediaIds = HashMap<Pair<String, Int>, Long>(1_000)
    val episodeMediaIds = HashMap<Triple<String, Int, Int>, Long>(3_000)
    val copyMediaSql =
        """
        COPY history_media_dim (
            id, server_id, fingerprint, rating_key, media_type, title, grandparent_title,
            thumb_path, library_section_key, duration_ms, media_entity_id
        ) FROM STDIN WITH (FORMAT text)
        """.trimIndent()
    val mediaCopyIn = conn.unwrap(PGConnection::class.java).copyAPI.copyIn(copyMediaSql)
    val mb = StringBuilder(256 * 1024)
    var nextMediaId = 1L
    for (sIdx in 1..2) {
        val serverId = "bench-srv-$sIdx"
        for (m in 0 until 500) {
            val id = nextMediaId++
            movieMediaIds[serverId to m] = id
            mb
                .append(id).append('\t').append(serverId).append('\t').append("bench-m-").append(id)
                .append('\t').append("mov-").append(m).append('\t').append("movie").append('\t').append("Movie Title ").append(m)
                .append('\t').append("""\N""").append('\t').append("/library/metadata/mov-").append(m).append("/thumb")
                .append('\t').append("sec-movies").append('\t').append("7200000").append('\t')
                .append(movieEntityIds.getValue(m)).append('\n')
        }
        for (show in 0 until 150) {
            val showEid = showEntityIds.getValue(show)
            for (ep in 0 until 10) {
                val id = nextMediaId++
                episodeMediaIds[Triple(serverId, show, ep)] = id
                mb
                    .append(id).append('\t').append(serverId).append('\t').append("bench-m-").append(id)
                    .append('\t').append("ep-").append(show).append('-').append(ep)
                    .append('\t').append("episode").append('\t').append("Episode ").append(ep)
                    .append('\t').append("Show Series ").append(show)
                    .append('\t').append("/library/metadata/ep-").append(show).append('-').append(ep)
                    .append("/thumb").append('\t').append("sec-tv").append('\t').append("2700000").append('\t')
                    .append(showEid).append('\n')
            }
        }
    }
    val mediaBytes = mb.toString().toByteArray(StandardCharsets.UTF_8)
    mediaCopyIn.writeToCopy(mediaBytes, 0, mediaBytes.size)
    mediaCopyIn.endCopy()
    conn.createStatement().use { stmt ->
        stmt.execute("SELECT setval(pg_get_serial_sequence('history_media_dim', 'id'), $nextMediaId, false)")
    }
    return BenchDimCatalog(deviceIds, profileIds, movieMediaIds, episodeMediaIds)
}

private fun seedBenchmarkPlaysJdbc(handle: DatabaseHandle) {
    val random = Random(20260415L)
    val copySql =
        """
        COPY playback_history (
            id, server_id, user_id, rating_key, view_offset_ms, watched_duration_sec,
            paused_duration_sec, completion_percent, is_watched,
            device_dim_id, stream_profile_dim_id, media_dim_id,
            started_at_ms, stopped_at_ms
        ) FROM STDIN WITH (FORMAT text)
        """.trimIndent()

    handle.dataSource.connection.use { conn ->
        conn.autoCommit = false
        val catalog = seedBenchmarkDimsJdbc(conn)
        val copyIn = conn.unwrap(PGConnection::class.java).copyAPI.copyIn(copySql)
        val buffer = StringBuilder(BENCH_COPY_CHUNK_ROWS * 128)
        try {
            for (i in 1..BENCH_PLAY_COUNT) {
                appendBenchmarkPlayCopyRow(buffer, i, random, catalog)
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
            runCatching { copyIn.cancelCopy() }.fold(onSuccess = {}, onFailure = {})
            runCatching { conn.rollback() }.fold(onSuccess = {}, onFailure = {})
            throw ex
        }
    }
}

private fun appendBenchmarkPlayCopyRow(
    sb: StringBuilder,
    i: Int,
    random: Random,
    catalog: BenchDimCatalog,
) {
    val userIdx = random.nextInt(10)
    val serverId = if (userIdx < 5) "bench-srv-1" else "bench-srv-2"
    val userId = "bench-u-$userIdx"
    val isMovie = random.nextInt(100) < 40
    val ratingKey: String
    val durationMs: Long
    val mediaDimId: Long
    if (isMovie) {
        val m = random.nextInt(500)
        ratingKey = "mov-$m"
        durationMs = 7_200_000L
        mediaDimId = catalog.movieMediaIds.getValue(serverId to m)
    } else {
        val s = random.nextInt(150)
        val ep = random.nextInt(10)
        ratingKey = "ep-$s-$ep"
        durationMs = 2_700_000L
        mediaDimId = catalog.episodeMediaIds.getValue(Triple(serverId, s, ep))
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
    val deviceDimId = catalog.deviceIds.getValue(platformIdx to clientIdx)
    val profileDimId = catalog.profileIds.getValue(Triple(isMovie, decision, hwTranscode))

    sb
        .append("bench-play-").append(i).append('\t')
        .append(serverId).append('\t')
        .append(userId).append('\t')
        .append(ratingKey).append('\t')
        .append(watchedSec * 1_000L).append('\t')
        .append(watchedSec).append("\t0\t")
        .append(completion).append('\t')
        .append(if (isWatched) 't' else 'f').append('\t')
        .append(deviceDimId).append('\t')
        .append(profileDimId).append('\t')
        .append(mediaDimId).append('\t')
        .append(stoppedAtMs - watchedSec * 1_000L).append('\t')
        .append(stoppedAtMs).append('\n')
}
