package app.hononeko.miru.persistence

import app.hononeko.miru.auth.MiruPrincipal
import app.hononeko.miru.auth.MiruRole
import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.persistence.model.ActiveSessionRecord
import app.hononeko.miru.persistence.model.DuplicateRemovalSpec
import app.hononeko.miru.persistence.model.LibrarySectionRecord
import app.hononeko.miru.persistence.model.MediaMetadataRecord
import app.hononeko.miru.persistence.model.MediaServerRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryRecord
import app.hononeko.miru.persistence.model.PlaybackHistoryUpgrade
import app.hononeko.miru.persistence.model.PlayerRecord
import app.hononeko.miru.persistence.model.SessionFinalizationRequest
import app.hononeko.miru.persistence.model.StreamTechRecord
import app.hononeko.miru.persistence.model.UserRecord
import app.hononeko.miru.persistence.exposed.ExposedActiveSessionRepository
import app.hononeko.miru.persistence.exposed.ExposedLibraryRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedPlaybackHistoryRepository
import app.hononeko.miru.persistence.exposed.ExposedScheduledJobRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import io.kotest.matchers.nulls.shouldNotBeNull
import app.hononeko.miru.persistence.exposed.mergeDuplicateEntities
import app.hononeko.miru.persistence.rollup.StatsRollupDeltaBatch
import app.hononeko.miru.persistence.rollup.isStatsRollupStateInSync
import app.hononeko.miru.persistence.rollup.reconcileStatsRollupsInTransaction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.flywaydb.core.Flyway
import org.flywaydb.database.postgresql.PostgreSQLConfigurationExtension
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import org.jetbrains.exposed.v1.jdbc.transactions.transaction
import java.sql.Connection
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import app.hononeko.miru.analytics.service.StatsOverviewService
import app.hononeko.miru.analytics.service.WrappedStatsService
import app.hononeko.miru.domain.logging.LogField
import app.hononeko.miru.health.NamedReadinessCheck
import app.hononeko.miru.health.ReadinessService
import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.withClue
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.doubles.shouldBeLessThan
import io.kotest.matchers.longs.shouldBeGreaterThan
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldContainIgnoringCase
import io.kotest.matchers.string.shouldNotContain
import io.kotest.matchers.types.shouldNotBeSameInstanceAs
import org.jetbrains.exposed.v1.jdbc.insert
import org.postgresql.PGConnection
import org.slf4j.LoggerFactory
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

        test("V83 hot and partial indexes eliminate sequential scans on PostgreSQL query plans") {
            assertHotIndexQueryPlans(
                SharedPostgresContainer.createDatabaseConfig("miru_pg_hot_plans", maxPoolSize = 2),
            )
        }

        test("V83 upgrades cleanly from V82 to latest without leaving stale _v83 indexes") {
            assertPostgresV83CleanUpgrade()
        }

        test("concurrent PG rollup deltas shifting keys in opposite directions stay deadlock-free") {
            assertConcurrentOppositeDirectionRollupShiftsDeadlockFree()
        }

        test("concurrent PG MediaGraphMerger repoints interleaved rollup PKs without deadlocking") {
            assertConcurrentEntityMergeAndRollupWritesDeadlockFree()
        }

        test("surfaces missing pg_trgm index and extension via startup WARN log and readiness detail without failing readiness") {
            val cfg = SharedPostgresContainer.createDatabaseConfig("miru_pg_trgm_diagnostics", maxPoolSize = 2)
            DatabaseFactory.createAndMigrate(cfg).shouldBeRight().use { initial ->
                initial.historySearchTrgmStatus shouldBe HistorySearchTrgmStatus.INDEX_PRESENT
                DatabaseReadinessCheck(initial).healthyDetail() shouldBe null
                initial.dataSource.connection.use { conn ->
                    conn.createStatement().use { stmt ->
                        stmt.execute("DROP INDEX IF EXISTS ${PostgresStorageTuning.SEARCH_TRGM_INDEX_NAME}")
                    }
                }
            }

            val logger = LoggerFactory.getLogger(PostgresStorageTuning::class.java) as Logger
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(appender)
            try {
                DatabaseFactory.createAndMigrate(cfg).shouldBeRight().use { missingIdx ->
                    missingIdx.historySearchTrgmStatus shouldBe HistorySearchTrgmStatus.INDEX_MISSING
                    val (ready, readiness) =
                        ReadinessService(listOf(NamedReadinessCheck("database", DatabaseReadinessCheck(missingIdx)))).evaluate()
                    ready shouldBe true
                    readiness.checks["database"]?.status shouldBe "healthy"
                    readiness.checks["database"]?.detail!! shouldContain PostgresStorageTuning.SEARCH_TRGM_INDEX_NAME
                    appender.list.last().let { event ->
                        event.level shouldBe Level.WARN
                        event.formattedMessage shouldContain "CREATE INDEX CONCURRENTLY IF NOT EXISTS"
                        event.argumentArray.filterIsInstance<LogField>() shouldContain LogField("pg_trgm_index_present", false)
                        event.argumentArray.filterIsInstance<LogField>() shouldContain LogField("pg_trgm_extension", true)
                    }
                    missingIdx.dataSource.connection.use { conn ->
                        conn.createStatement().use { stmt ->
                            stmt.execute("DROP EXTENSION IF EXISTS pg_trgm")
                        }
                    }
                }

                DatabaseFactory.createAndMigrate(cfg).shouldBeRight().use { missingExt ->
                    missingExt.historySearchTrgmStatus shouldBe HistorySearchTrgmStatus.EXTENSION_MISSING
                    val (ready, readiness) =
                        ReadinessService(listOf(NamedReadinessCheck("database", DatabaseReadinessCheck(missingExt)))).evaluate()
                    ready shouldBe true
                    readiness.checks["database"]?.status shouldBe "healthy"
                    readiness.checks["database"]?.detail!! shouldContain "pg_trgm extension missing"
                    appender.list.last().let { event ->
                        event.level shouldBe Level.WARN
                        event.formattedMessage shouldContain "CREATE EXTENSION IF NOT EXISTS pg_trgm"
                        event.argumentArray.filterIsInstance<LogField>() shouldContain LogField("pg_trgm_extension", false)
                    }
                }
            } finally {
                logger.detachAppender(appender)
            }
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

        test("V84 normalizes transcode_causes and section_keys_json and maintains has_enriched_metadata from V83") {
            assertSchemaNormalizationUpgradeFromV83(
                SharedPostgresContainer.createDatabaseConfig("miru_schema_normalization_v84", maxPoolSize = 2),
            )
        }

        test("V94 and V95 backfill link_source and server_id non-destructively and enforce partial unique index from V93") {
            assertSelfServiceAccountLinkingUpgradeFromV93(
                SharedPostgresContainer.createDatabaseConfig("miru_self_link_upgrade_v94", maxPoolSize = 2),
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
                                "daily_decision_rollups, daily_media_rollups, server_daily_media_rollups, " +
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

        test(
            "concurrent PG live inserts, batch imports, sparse upgrades, max-timestamp deletes, " +
                "server delete, and chunked rebuild stay deadlock-free and in sync",
        ) {
            val stressHandle =
                DatabaseFactory
                    .createAndMigrate(SharedPostgresContainer.createDatabaseConfig("miru_rollup_concurrency_stress", maxPoolSize = 8))
                    .shouldBeRight()
            try {
                val servers = ExposedMediaServerRepository(stressHandle)
                val users = ExposedUserRepository(stressHandle)
                val sessions = ExposedActiveSessionRepository(stressHandle)
                val history = ExposedPlaybackHistoryRepository(stressHandle)

                val serverIds = listOf("stress-srv-1", "stress-srv-2", "stress-srv-3", "stress-srv-delete")
                for ((idx, srvId) in serverIds.withIndex()) {
                    servers
                        .upsert(
                            MediaServerRecord(
                                id = srvId,
                                name = "Stress Server $idx",
                                serverType = if (idx % 2 == 0) "PLEX" else "JELLYFIN",
                                machineId = "stress-mach-$idx",
                                baseUrl = "http://stress-$idx.local:32400",
                                createdAtMs = 1_000L,
                                updatedAtMs = 1_000L,
                            ),
                        ).shouldBeRight()
                    for (u in 1..2) {
                        users
                            .upsert(
                                UserRecord(
                                    id = "$srvId-u$u",
                                    serverId = srvId,
                                    externalUserId = "ext-$srvId-u$u",
                                    username = "user-$srvId-$u",
                                    displayName = "User $u",
                                    createdAtMs = 1_000L,
                                    updatedAtMs = 1_000L,
                                ),
                            ).shouldBeRight()
                    }
                }

                val baseMs = Instant.parse("2026-05-01T12:00:00Z").toEpochMilli()
                val keeperPlay =
                    PlaybackHistoryRecord(
                        id = "stress-keeper-1",
                        serverId = "stress-srv-1",
                        userId = "stress-srv-1-u1",
                        externalImportKey = "tautulli:stress:keeper",
                        media =
                            MediaMetadataRecord(
                                ratingKey = "rk-shared-1",
                                mediaType = "movie",
                                title = "Shared Stress Movie",
                                year = 2024,
                                durationMs = 7_200_000L,
                                librarySectionKey = "1",
                            ),
                        viewOffsetMs = 6_500_000L,
                        watchedDurationSec = 6_500,
                        completionPercent = 90.2,
                        isWatched = true,
                        streamTech = StreamTechRecord(streamDecision = "direct_play"),
                        player = PlayerRecord(playerName = "Apple TV", playerPlatform = "tvOS", playerMachineId = "dev-shared"),
                        startedAtMs = baseMs - 6_500_000L,
                        stoppedAtMs = baseMs,
                    )
                history.insert(keeperPlay).shouldBeRight()

                // Seed rows on stress-srv-delete + sparse upgrade targets + deletable max-timestamp duplicates
                val sparseTargets =
                    (1..20).map { i ->
                        keeperPlay.copy(
                            id = "stress-sparse-$i",
                            serverId = if (i % 2 == 0) "stress-srv-1" else "stress-srv-2",
                            userId = if (i % 2 == 0) "stress-srv-1-u1" else "stress-srv-2-u1",
                            externalImportKey = if (i % 2 == 0) "jellyfin-native:stress:$i" else "plex-native:stress:$i",
                            watchedDurationSec = 600 + i * 10,
                            startedAtMs = baseMs + i * 1_000L - 600_000L,
                            stoppedAtMs = baseMs + i * 1_000L,
                        )
                    }
                val serverDeleteSeed =
                    (1..15).map { i ->
                        keeperPlay.copy(
                            id = "stress-del-srv-$i",
                            serverId = "stress-srv-delete",
                            userId = "stress-srv-delete-u1",
                            externalImportKey = "tautulli:stress-del:$i",
                            startedAtMs = baseMs + i * 500L - 300_000L,
                            stoppedAtMs = baseMs + i * 500L,
                        )
                    }
                history.insertBatchIfAbsentByImportKey(sparseTargets + serverDeleteSeed).shouldBeRight() shouldBe 35

                val startGate = CountDownLatch(1)
                val idCounter = AtomicInteger(0)

                // Phase 1: Heavy multi-threaded concurrent writes across servers (zero upfront FOR UPDATE lock!)
                coroutineScope {
                    val liveFinalizers =
                        (1..4).map { worker ->
                            async(Dispatchers.IO) {
                                startGate.await()
                                val srvId = if (worker <= 3) "stress-srv-$worker" else "stress-srv-delete"
                                val userId = "$srvId-u${(worker % 2) + 1}"
                                repeat(18) { iter ->
                                    val stopMs = baseMs + 500_000L + iter * 10_000L + worker * 100L
                                    val sessionKey = "sess-w$worker-$iter"
                                    val active =
                                        ActiveSessionRecord(
                                            serverId = srvId,
                                            sessionKey = sessionKey,
                                            userId = userId,
                                            media = keeperPlay.media.copy(ratingKey = "rk-shared-${iter % 3}"),
                                            viewOffsetMs = 1_200_000L,
                                            state = "playing",
                                            streamTech =
                                                StreamTechRecord(
                                                    streamDecision = if (iter % 2 == 0) "direct_play" else "transcode",
                                                    hwTranscode = iter % 2 == 1,
                                                ),
                                            player = keeperPlay.player.copy(playerMachineId = "dev-w$worker-${iter % 2}"),
                                            startedAtMs = stopMs - 1_200_000L,
                                            lastSeenAtMs = stopMs,
                                        )
                                    val upsertRes = sessions.upsert(active)
                                    if (srvId != "stress-srv-delete") {
                                        upsertRes.shouldBeRight()
                                    }
                                    if (upsertRes.isRight()) {
                                        val finalizeRes =
                                            history.finalizeActiveSession(
                                                request =
                                                    SessionFinalizationRequest(
                                                        session = active,
                                                        watchedDurationSec = 1_200,
                                                        pausedDurationSec = 0,
                                                        completionPercent = 50.0,
                                                        isWatched = false,
                                                        peakStreamTech = active.streamTech,
                                                        stoppedAtMs = stopMs,
                                                        minPlayDurationSeconds = 10,
                                                        resumeMergeWindowSeconds = 60,
                                                        watchedThresholdPercent = 85,
                                                    ),
                                                historyIdGenerator = { "stress-live-${idCounter.incrementAndGet()}" },
                                            )
                                        if (srvId != "stress-srv-delete") {
                                            finalizeRes.shouldBeRight()
                                        } else {
                                            // Either succeeded before server delete or saw AlreadyFinalized after cascade delete
                                            finalizeRes.shouldBeRight()
                                        }
                                    }
                                }
                            }
                        }

                    val directInserters =
                        (1..3).map { worker ->
                            async(Dispatchers.IO) {
                                startGate.await()
                                val srvId = "stress-srv-$worker"
                                repeat(25) { iter ->
                                    val stopMs = baseMs + 1_000_000L + iter * 20_000L + worker * 50L
                                    history
                                        .insert(
                                            keeperPlay.copy(
                                                id = "stress-ins-$worker-$iter",
                                                serverId = srvId,
                                                userId = "$srvId-u1",
                                                externalImportKey = null,
                                                watchedDurationSec = 900 + iter * 5,
                                                startedAtMs = stopMs - 900_000L,
                                                stoppedAtMs = stopMs,
                                            ),
                                        ).shouldBeRight()
                                }
                            }
                        }

                    val batchImporters =
                        (1..2).map { worker ->
                            async(Dispatchers.IO) {
                                startGate.await()
                                repeat(6) { batchIdx ->
                                    val rows =
                                        (1..10).map { j ->
                                            val srvId = "stress-srv-${((batchIdx + j) % 3) + 1}"
                                            val stopMs = baseMs + 200_000L + (batchIdx * 10 + j) * 7_500L + worker
                                            keeperPlay.copy(
                                                id = "stress-imp-$worker-$batchIdx-$j",
                                                serverId = srvId,
                                                userId = "$srvId-u2",
                                                externalImportKey = "tautulli:imp:$worker:$batchIdx:$j",
                                                media = keeperPlay.media.copy(ratingKey = "rk-shared-${j % 3}"),
                                                watchedDurationSec = 1_500 + j * 10,
                                                startedAtMs = stopMs - 1_500_000L,
                                                stoppedAtMs = stopMs,
                                            )
                                        }
                                    history.insertBatchIfAbsentByImportKey(rows).shouldBeRight() shouldBe 10
                                }
                            }
                        }

                    // Max-timestamp deleter racing directly against concurrent live inserts on READ COMMITTED
                    val maxTimestampDeleter =
                        async(Dispatchers.IO) {
                            startGate.await()
                            repeat(20) { iter ->
                                val peakStopMs = baseMs + 5_000_000L + iter * 50_000L
                                val peakId = "stress-peak-$iter"
                                history
                                    .insert(
                                        keeperPlay.copy(
                                            id = peakId,
                                            serverId = "stress-srv-1",
                                            userId = "stress-srv-1-u1",
                                            externalImportKey = "tautulli:peak:$iter",
                                            watchedDurationSec = 1_800,
                                            startedAtMs = peakStopMs - 1_800_000L,
                                            stoppedAtMs = peakStopMs,
                                        ),
                                    ).shouldBeRight()
                                history
                                    .deleteDuplicatesBatch(listOf(DuplicateRemovalSpec(loserId = peakId, keeperId = keeperPlay.id)))
                                    .shouldBeRight() shouldBe 1
                            }
                        }

                    val sparseUpgrader =
                        async(Dispatchers.IO) {
                            startGate.await()
                            for (chunk in sparseTargets.chunked(5)) {
                                val upgrades =
                                    chunk.reversed().mapIndexed { idx, row ->
                                        PlaybackHistoryUpgrade(
                                            targetId = row.id,
                                            upgradedRecord =
                                                row.copy(
                                                    externalImportKey = "tautulli:upgraded:${row.id}",
                                                    watchedDurationSec = row.watchedDurationSec + 500,
                                                    completionPercent = 92.0,
                                                    isWatched = true,
                                                    stoppedAtMs = if (idx % 2 == 0) row.stoppedAtMs + 5_000L else row.stoppedAtMs - 500L,
                                                ),
                                        )
                                    }
                                history.upgradeSparseBatch(upgrades).shouldBeRight() shouldBe chunk.size
                            }
                        }

                    val serverDeleter =
                        async(Dispatchers.IO) {
                            startGate.await()
                            kotlinx.coroutines.delay(15)
                            servers.delete("stress-srv-delete").shouldBeRight() shouldBe true
                        }

                    startGate.countDown()
                    val allJobs =
                        liveFinalizers + directInserters + batchImporters + listOf(maxTimestampDeleter, sparseUpgrader, serverDeleter)
                    allJobs.awaitAll()
                }

                // Exact invariant check after Phase 1 concurrent storm
                withClue("stats_rollup_state must remain strictly in sync after concurrent PG writes, max deletes, and server delete") {
                    transaction(stressHandle.database) { isStatsRollupStateInSync() } shouldBe true
                }

                // Phase 2: Concurrent writes racing against an active chunked rebuild (exclusive vs shared advisory lock!)
                stressHandle.dataSource.connection.use { conn ->
                    conn.createStatement().use { st ->
                        st.executeUpdate("UPDATE stats_rollup_state SET rollup_version = 0 WHERE id = 1")
                    }
                }
                val phase2Gate = CountDownLatch(1)
                coroutineScope {
                    val rebuildJob =
                        async(Dispatchers.IO) {
                            phase2Gate.await()
                            history.reconcileStatsRollupsChunked(nowMs = baseMs + 10_000_000L, chunkSize = 15).shouldBeRight()
                        }
                    val writers =
                        (1..3).map { worker ->
                            async(Dispatchers.IO) {
                                phase2Gate.await()
                                repeat(10) { iter ->
                                    val stopMs = baseMs + 8_000_000L + iter * 5_000L + worker
                                    history
                                        .insert(
                                            keeperPlay.copy(
                                                id = "stress-p2-$worker-$iter",
                                                serverId = "stress-srv-$worker",
                                                userId = "stress-srv-$worker-u1",
                                                externalImportKey = null,
                                                watchedDurationSec = 700,
                                                startedAtMs = stopMs - 700_000L,
                                                stoppedAtMs = stopMs,
                                            ),
                                        ).shouldBeRight()
                                }
                            }
                        }
                    phase2Gate.countDown()
                    (writers + rebuildJob).awaitAll()
                }

                withClue("stats_rollup_state must be strictly in sync after concurrent writes during chunked PG rebuild") {
                    transaction(stressHandle.database) { isStatsRollupStateInSync() } shouldBe true
                }
                // Verify zero drift by ensuring full reconcile is a no-op
                transaction(stressHandle.database) {
                    reconcileStatsRollupsInTransaction(nowMs = baseMs + 11_000_000L)
                } shouldBe false
            } finally {
                stressHandle.close()
            }
        }

        test("V88 migration succeeds on PostgreSQL even when scheduled_jobs lacks a PK constraint on job_id") {
            val v88Config = SharedPostgresContainer.createDatabaseConfig(prefix = "miru_pg_v88")
            Flyway
                .configure()
                .dataSource(v88Config.url, v88Config.user, v88Config.password)
                .locations("classpath:db/migration/postgres")
                .javaMigrations(
                    BackfillHistoryDimensionsMigration(),
                    BackfillMediaGraphMigration(),
                    ReconcileMediaGraphMigration(),
                ).also { cfg ->
                    cfg
                        .getConfigurationExtension(
                            PostgreSQLConfigurationExtension::class.java,
                        )?.isTransactionalLock = false
                }.target("87")
                .load()
                .migrate()

            java.sql.DriverManager.getConnection(v88Config.url, v88Config.user, v88Config.password).use { conn ->
                conn.createStatement().use { st ->
                    // Simulate a migrated/restored PostgreSQL table lacking its PK/unique constraint on job_id
                    // (which previously caused V88 ON CONFLICT (job_id) DO NOTHING to fail with SQLState 42P10).
                    st.executeUpdate("ALTER TABLE scheduled_jobs DROP CONSTRAINT scheduled_jobs_pkey CASCADE")
                    st.executeUpdate(
                        """
                        INSERT INTO scheduled_jobs (
                            job_id, enabled, cron_expression, run_on_startup,
                            last_run_at_ms, last_status, last_duration_ms, last_summary,
                            last_error, next_run_at_ms, updated_at_ms
                        ) VALUES
                        ('seerr_requests_sync', false, '*/30 * * * *', true, 1000, 'SUCCESS', 250, 'Older', NULL, 2000, 3000),
                        ('seerr_requests_sync', false, '*/45 * * * *', true, 1500, 'SUCCESS', 300, 'Latest', NULL, 2500, 4000)
                        """.trimIndent(),
                    )
                }
            }

            DatabaseFactory.createAndMigrate(v88Config).shouldBeRight().use { upgraded ->
                val jobRepo = ExposedScheduledJobRepository(upgraded)
                val migrated = jobRepo.findJobById("media_requests_sync").shouldBeRight().shouldNotBeNull()
                migrated.enabled shouldBe false
                migrated.cronExpression shouldBe "*/45 * * * *"
                migrated.runOnStartup shouldBe true
                migrated.lastSummary shouldBe "Latest"
                jobRepo.findAllJobs().shouldBeRight().count { it.jobId == "media_requests_sync" } shouldBe 1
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
        include(reportedIssueContractSpec { requireHandle() })
        include(notificationPolicyContractSpec { requireHandle() })
        include(inboundWebhookContractSpec { requireHandle() })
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

private fun assertPostgresV83CleanUpgrade() {
    val cfg = SharedPostgresContainer.createDatabaseConfig("miru_pg_v83_upgrade", maxPoolSize = 2)
    val flywayConfig =
        Flyway
            .configure()
            .dataSource(cfg.url, cfg.user, cfg.password)
            .locations("classpath:db/migration/postgres")
            .javaMigrations(
                BackfillHistoryDimensionsMigration(),
                BackfillMediaGraphMigration(),
                ReconcileMediaGraphMigration(),
            )
            .validateMigrationNaming(true)
            .target("82")
    flywayConfig
        .getConfigurationExtension(PostgreSQLConfigurationExtension::class.java)
        ?.isTransactionalLock = false
    flywayConfig.load().migrate()

    DatabaseFactory.createAndMigrate(cfg).shouldBeRight().use { migrated ->
        indexColumns(migrated, "idx_playback_history_stopped_dims") shouldBe
            listOf(
                "stopped_at_ms ASC",
                "server_id ASC",
                "user_id ASC",
                "device_dim_id ASC",
                "stream_profile_dim_id ASC",
                "watched_duration_sec ASC",
            )
        migrated.dataSource.connection.use { conn ->
            conn.createStatement().use { stmt ->
                stmt
                    .executeQuery(
                        "SELECT COUNT(*) FROM pg_class c " +
                            "JOIN pg_index i ON i.indexrelid = c.oid " +
                            "JOIN pg_class t ON t.oid = i.indrelid " +
                            "WHERE pg_table_is_visible(t.oid) " +
                            "AND (c.relname LIKE '%\\_v83' ESCAPE '\\' " +
                            "OR (c.relname = 'idx_playback_history_stopped_dims' AND NOT i.indisvalid))",
                    ).use { rs ->
                        rs.next() shouldBe true
                        rs.getInt(1) shouldBe 0
                    }
            }
        }
    }
}

private suspend fun runOppositeShiftWorkers(
    dlHandle: DatabaseHandle,
    recK1: PlaybackHistoryRecord,
    recK2: PlaybackHistoryRecord,
    iterations: Int,
) {
    val startGate = CountDownLatch(1)
    coroutineScope {
        val workers =
            (0 until 8).map { worker ->
                async(Dispatchers.IO) {
                    startGate.await()
                    val forward = worker % 2 == 0
                    repeat(iterations) {
                        transaction(dlHandle.database) {
                            val batch = StatsRollupDeltaBatch()
                            if (forward) {
                                batch.addRecord(recK1, sign = -1)
                                batch.addRecord(recK2, sign = 1)
                            } else {
                                batch.addRecord(recK2, sign = -1)
                                batch.addRecord(recK1, sign = 1)
                            }
                            batch.applyToDatabase(insertOnly = false)
                        }
                    }
                }
            }
        startGate.countDown()
        workers.awaitAll()
    }
}

private suspend fun assertConcurrentOppositeDirectionRollupShiftsDeadlockFree() {
    val cfg = SharedPostgresContainer.createDatabaseConfig("miru_pg_rollup_abba_deadlock", maxPoolSize = 8)
    DatabaseFactory.createAndMigrate(cfg).shouldBeRight().use { dlHandle ->
        val servers = ExposedMediaServerRepository(dlHandle)
        val users = ExposedUserRepository(dlHandle)
        servers
            .upsert(
                MediaServerRecord(
                    id = "dl-srv",
                    name = "Deadlock Test",
                    serverType = "PLEX",
                    machineId = "dl-mach",
                    baseUrl = "http://dl.local:32400",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                ),
            ).shouldBeRight()
        users
            .upsert(
                UserRecord(
                    id = "dl-u1",
                    serverId = "dl-srv",
                    externalUserId = "ext-dl-1",
                    username = "dluser",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                ),
            ).shouldBeRight()

        val k1Time = Instant.parse("2026-08-01T23:55:00Z").toEpochMilli()
        val k2Time = Instant.parse("2026-08-02T00:05:00Z").toEpochMilli()
        val recK1 =
            PlaybackHistoryRecord(
                id = "dl-play-1",
                serverId = "dl-srv",
                userId = "dl-u1",
                media =
                    MediaMetadataRecord(
                        ratingKey = "dl-rk",
                        mediaType = "movie",
                        title = "Shift Movie",
                        year = 2025,
                        durationMs = 3_600_000L,
                    ),
                viewOffsetMs = 1_800_000L,
                watchedDurationSec = 1_800,
                completionPercent = 50.0,
                isWatched = false,
                streamTech = StreamTechRecord(streamDecision = "direct_play", hwTranscode = false),
                player = PlayerRecord(playerName = "Apple TV", playerPlatform = "tvOS"),
                startedAtMs = k1Time - 1_800_000L,
                stoppedAtMs = k1Time,
            )
        val recK2 =
            recK1.copy(
                id = "dl-play-2",
                streamTech = StreamTechRecord(streamDecision = "transcode", hwTranscode = true),
                startedAtMs = k2Time - 1_800_000L,
                stoppedAtMs = k2Time,
            )

        // Phase 1: Seed 200 per key (> 4 workers * 40 shifts) so no key hits zero -> assert exact sum invariant + zero 40P01.
        transaction(dlHandle.database) {
            val seed = StatsRollupDeltaBatch()
            repeat(200) {
                seed.addRecord(recK1, sign = 1)
                seed.addRecord(recK2, sign = 1)
            }
            seed.applyToDatabase(insertOnly = false)
        }
        runOppositeShiftWorkers(dlHandle, recK1, recK2, iterations = 40)
        val totalPlays =
            dlHandle.dataSource.connection.use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.executeQuery("SELECT COALESCE(SUM(play_count), 0) FROM daily_playback_rollups").use { rs ->
                        rs.next() shouldBe true
                        rs.getLong(1)
                    }
                }
            }
        totalPlays shouldBe 400L

        // Phase 2: Reset to low counts (2 per key) so concurrent zero-delete cleanup and re-insert races also assert zero 40P01.
        dlHandle.dataSource.connection.use { conn ->
            conn.createStatement().use { stmt ->
                stmt.executeUpdate("UPDATE daily_playback_rollups SET play_count = 2")
                stmt.executeUpdate("UPDATE daily_decision_rollups SET play_count = 2")
                stmt.executeUpdate("UPDATE daily_media_rollups SET play_count = 2")
                stmt.executeUpdate("UPDATE server_daily_media_rollups SET play_count = 2")
                stmt.executeUpdate("UPDATE hourly_playback_rollups SET play_count = 2")
                stmt.executeUpdate("UPDATE server_hourly_playback_rollups SET play_count = 2")
                stmt.executeUpdate("UPDATE monthly_decision_rollups SET play_count = 2")
                stmt.executeUpdate("UPDATE monthly_dimension_rollups SET play_count = 2")
                stmt.executeUpdate("UPDATE monthly_media_rollups SET play_count = 2")
                stmt.executeUpdate("UPDATE server_monthly_media_rollups SET play_count = 2")
                stmt.executeUpdate("UPDATE yearly_media_rollups SET play_count = 2")
            }
        }
        runOppositeShiftWorkers(dlHandle, recK1, recK2, iterations = 15)
    }
}

private suspend fun runConcurrentMergerRace(
    mergeHandle: DatabaseHandle,
    k1: PlaybackHistoryRecord,
    k2: PlaybackHistoryRecord,
    k3: PlaybackHistoryRecord,
    k4: PlaybackHistoryRecord,
) {
    val startGate = CountDownLatch(1)
    coroutineScope {
        val writers =
            (0 until 4).map { worker ->
                async(Dispatchers.IO) {
                    startGate.await()
                    repeat(25) {
                        transaction(mergeHandle.database) {
                            val batch = StatsRollupDeltaBatch()
                            if (worker % 2 == 0) {
                                batch.addRecord(k4, sign = 1, mediaEntityId = 10L)
                                batch.addRecord(k2, sign = 1, mediaEntityId = 30L)
                                batch.addRecord(k1, sign = 1, mediaEntityId = 10L)
                                batch.addRecord(k3, sign = 1, mediaEntityId = 30L)
                            } else {
                                batch.addRecord(k1, sign = 1, mediaEntityId = 10L)
                                batch.addRecord(k3, sign = 1, mediaEntityId = 30L)
                                batch.addRecord(k4.copy(watchedDurationSec = 1_900), sign = 1, mediaEntityId = 10L)
                                batch.addRecord(k4, sign = -1)
                            }
                            batch.applyToDatabase(insertOnly = false)
                        }
                    }
                }
            }
        val merger =
            async(Dispatchers.IO) {
                startGate.await()
                transaction(mergeHandle.database) {
                    val conn = TransactionManager.current().connection.connection as Connection
                    mergeDuplicateEntities(
                        conn = conn,
                        dialect = SqlDialectOps.POSTGRES,
                        hasGuidsTable = true,
                        rawMergeMap = mapOf(20L to 10L, 40L to 30L),
                        nowMs = 2_000L,
                        hasMediaRequestsTable = true,
                    ) shouldBe setOf(10L, 30L)
                }
            }
        startGate.countDown()
        (writers + merger).awaitAll()
    }
}

private suspend fun assertConcurrentEntityMergeAndRollupWritesDeadlockFree() {
    val cfg = SharedPostgresContainer.createDatabaseConfig("miru_pg_merger_deadlock", maxPoolSize = 8)
    DatabaseFactory.createAndMigrate(cfg).shouldBeRight().use { mergeHandle ->
        val servers = ExposedMediaServerRepository(mergeHandle)
        val users = ExposedUserRepository(mergeHandle)
        servers
            .upsert(
                MediaServerRecord(
                    id = "mg-srv",
                    name = "Merger Test",
                    serverType = "PLEX",
                    machineId = "mg-mach",
                    baseUrl = "http://mg.local:32400",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                ),
            ).shouldBeRight()
        users
            .upsert(
                UserRecord(
                    id = "mg-u1",
                    serverId = "mg-srv",
                    externalUserId = "ext-mg-1",
                    username = "mguser",
                    createdAtMs = 1_000L,
                    updatedAtMs = 1_000L,
                ),
            ).shouldBeRight()

        mergeHandle.dataSource.connection.use { conn ->
            conn.createStatement().use { st ->
                st.execute(
                    """
                    INSERT INTO media_entities
                      (id, media_type, provider_guid, canonical_key, title, norm_title, year, last_synced_at_ms)
                    VALUES
                      (10, 'movie', 'tmdb://1001', 'mov:10', 'Alpha', 'alpha', 2024, 100),
                      (20, 'movie', 'imdb://tt1001', 'mov:20', 'Alpha', 'alpha', 2024, 100),
                      (30, 'movie', 'tmdb://1002', 'mov:30', 'Beta', 'beta', 2024, 100),
                      (40, 'movie', 'imdb://tt1002', 'mov:40', 'Beta', 'beta', 2024, 100)
                    """.trimIndent(),
                )
            }
        }

        val basePlay =
            PlaybackHistoryRecord(
                id = "mg-play",
                serverId = "mg-srv",
                userId = "mg-u1",
                media =
                    MediaMetadataRecord(
                        ratingKey = "mg-rk-a",
                        mediaType = "movie",
                        title = "Alpha",
                        year = 2024,
                        durationMs = 3_600_000L,
                    ),
                viewOffsetMs = 1_800_000L,
                watchedDurationSec = 1_800,
                completionPercent = 50.0,
                isWatched = false,
                streamTech = StreamTechRecord(streamDecision = "direct_play"),
                player = PlayerRecord(playerName = "Apple TV", playerPlatform = "tvOS"),
                startedAtMs = 0L,
                stoppedAtMs = 0L,
            )
        // Interleaved composite PKs: entity 20 holds K1 (Jun) & K4 (Sep); entity 40 holds K2 (Jul) & K3 (Aug).
        val k1 = basePlay.copy(stoppedAtMs = Instant.parse("2026-06-15T12:00:00Z").toEpochMilli())
        val k2 =
            basePlay.copy(
                media = basePlay.media.copy(ratingKey = "mg-rk-b", title = "Beta"),
                stoppedAtMs = Instant.parse("2026-07-15T12:00:00Z").toEpochMilli(),
            )
        val k3 = k2.copy(stoppedAtMs = Instant.parse("2026-08-15T12:00:00Z").toEpochMilli())
        val k4 = k1.copy(stoppedAtMs = Instant.parse("2026-09-15T12:00:00Z").toEpochMilli())

        transaction(mergeHandle.database) {
            val seed = StatsRollupDeltaBatch()
            seed.addRecord(k1, sign = 1, mediaEntityId = 20L)
            seed.addRecord(k2, sign = 1, mediaEntityId = 40L)
            seed.addRecord(k3, sign = 1, mediaEntityId = 40L)
            seed.addRecord(k4, sign = 1, mediaEntityId = 20L)
            seed.applyToDatabase(insertOnly = false)
        }

        runConcurrentMergerRace(mergeHandle, k1, k2, k3, k4)
        assertNoStaleMergedEntityRollupRefs(mergeHandle)
    }
}

private fun assertNoStaleMergedEntityRollupRefs(mergeHandle: DatabaseHandle) {
    mergeHandle.dataSource.connection.use { conn ->
        conn.createStatement().use { stmt ->
            for (tbl in listOf("monthly_media_rollups", "server_monthly_media_rollups", "yearly_media_rollups")) {
                stmt.executeQuery("SELECT COUNT(*) FROM $tbl WHERE media_entity_id IN (20, 40)").use { rs ->
                    rs.next() shouldBe true
                    rs.getInt(1) shouldBe 0
                }
            }
        }
    }
}
