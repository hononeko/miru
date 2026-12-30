package app.hononeko.miru.persistence

import app.hononeko.miru.config.DatabaseConfig
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.core.spec.style.FunSpec
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import java.nio.file.Files
import java.nio.file.Path

class SqliteCoreContractTest :
    FunSpec({
        var tempDir: Path? = null
        var handle: DatabaseHandle? = null

        fun requireHandle(): DatabaseHandle = checkNotNull(handle) { "SQLite handle not initialized" }

        beforeSpec {
            val dir = Files.createTempDirectory("miru-sqlite-core-test-")
            tempDir = dir
            val dbPath = dir.resolve("miru.db")
            handle = DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath.toString())).shouldBeRight()
        }

        afterSpec {
            handle?.close()
            tempDir?.toFile()?.deleteRecursively()
        }

        include(repositoryCoreContractSpec { requireHandle() })

        test("V88 migration preserves 2.11.0 seerr_requests_sync overrides into media_requests_sync") {
            val dir = Files.createTempDirectory("miru-v88-upgrade-test-")
            try {
                val dbPath = dir.resolve("upgrade.db").toString()
                val jdbcUrl = "jdbc:sqlite:$dbPath"
                org.flywaydb.core.Flyway
                    .configure()
                    .dataSource(jdbcUrl, null, null)
                    .locations("classpath:db/migration/sqlite")
                    .javaMigrations(
                        BackfillHistoryDimensionsMigration(),
                        BackfillMediaGraphMigration(),
                        ReconcileMediaGraphMigration(),
                    )
                    .target("87")
                    .load()
                    .migrate()

                java.sql.DriverManager.getConnection(jdbcUrl).use { conn ->
                    conn.createStatement().use { st ->
                        st.executeUpdate(
                            """
                            INSERT INTO scheduled_jobs (
                                job_id, enabled, cron_expression, run_on_startup,
                                last_run_at_ms, last_status, last_duration_ms, last_summary,
                                last_error, next_run_at_ms, updated_at_ms
                            ) VALUES (
                                'seerr_requests_sync', 0, '*/30 * * * *', 1,
                                1000, 'SUCCESS', 250, 'Synced 4',
                                NULL, 2000, 3000
                            )
                            """.trimIndent(),
                        )
                    }
                }

                DatabaseFactory.createAndMigrate(DatabaseConfig.Sqlite(dbPath)).shouldBeRight().use { upgraded ->
                    val jobRepo = app.hononeko.miru.persistence.exposed.ExposedScheduledJobRepository(upgraded)
                    val migrated = jobRepo.findJobById("media_requests_sync").shouldBeRight().shouldNotBeNull()
                    migrated.enabled shouldBe false
                    migrated.cronExpression shouldBe "*/30 * * * *"
                    migrated.runOnStartup shouldBe true
                    migrated.lastSummary shouldBe "Synced 4"
                    // Legacy row stays intact for expand/contract rolling-update safety
                    jobRepo.findJobById("seerr_requests_sync").shouldBeRight().shouldNotBeNull()
                }
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("populated 2.11.0 (V76) database upgrades cleanly to HEAD on SQLite") {
            val dir = Files.createTempDirectory("miru-sqlite-upg-211-")
            try {
                assertPopulatedUpgradeFrom211(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString()))
            } finally {
                dir.toFile().deleteRecursively()
            }
        }

        test("V88 does not overwrite an existing media_requests_sync row on SQLite") {
            val dir = Files.createTempDirectory("miru-sqlite-v88-existing-")
            try {
                assertV88DoesNotOverwriteExistingMediaRequestsSync(DatabaseConfig.Sqlite(dir.resolve("miru.db").toString()))
            } finally {
                dir.toFile().deleteRecursively()
            }
        }
    })
