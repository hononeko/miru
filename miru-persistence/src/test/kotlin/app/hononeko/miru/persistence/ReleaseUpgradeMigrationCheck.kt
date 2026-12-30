package app.hononeko.miru.persistence

import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.persistence.exposed.ExposedAuthAccountRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaRequestRepository
import app.hononeko.miru.persistence.exposed.ExposedMediaServerRepository
import app.hononeko.miru.persistence.exposed.ExposedScheduledJobRepository
import app.hononeko.miru.persistence.exposed.ExposedUserRepository
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.matchers.collections.shouldContain
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.flywaydb.core.Flyway
import org.flywaydb.database.postgresql.PostgreSQLConfigurationExtension
import java.sql.Connection
import java.sql.DriverManager

private data class UpgradeTarget(
    val url: String,
    val user: String?,
    val password: String?,
    val migrationLocation: String,
    val isPostgres: Boolean,
)

private fun DatabaseConfig.toUpgradeTarget(): UpgradeTarget =
    when (this) {
        is DatabaseConfig.Sqlite ->
            UpgradeTarget(
                url = "jdbc:sqlite:$path",
                user = null,
                password = null,
                migrationLocation = "classpath:db/migration/sqlite",
                isPostgres = false,
            )

        is DatabaseConfig.Postgres ->
            UpgradeTarget(
                url = url,
                user = user,
                password = password,
                migrationLocation = "classpath:db/migration/postgres",
                isPostgres = true,
            )
    }

private fun migrateToTargetVersion(
    target: UpgradeTarget,
    version: String,
) {
    val flywayConfig =
        Flyway
            .configure()
            .dataSource(target.url, target.user, target.password)
            .locations(target.migrationLocation)
            .javaMigrations(
                BackfillHistoryDimensionsMigration(),
                BackfillMediaGraphMigration(),
                ReconcileMediaGraphMigration(),
            ).target(version)
    if (target.isPostgres) {
        flywayConfig
            .getConfigurationExtension(PostgreSQLConfigurationExtension::class.java)
            ?.isTransactionalLock = false
    }
    flywayConfig.load().migrate()
}

/**
 * Simulates a real production upgrade from Miru `2.11.0` (`V76`) to `HEAD` on a populated database:
 * seeds media servers, users, accounts, customized `seerr_requests_sync` job overrides, Seerr
 * external integration, and `seerr_requests_cache` rows before running `DatabaseFactory.createAndMigrate`.
 */
internal suspend fun assertPopulatedUpgradeFrom211(config: DatabaseConfig) {
    val target = config.toUpgradeTarget()
    migrateToTargetVersion(target, "76")

    val boolFalse = if (target.isPostgres) "FALSE" else "0"
    val boolTrue = if (target.isPostgres) "TRUE" else "1"
    DriverManager.getConnection(target.url, target.user, target.password).use { conn ->
        conn.createStatement().use { st ->
            st.executeUpdate(
                """
                INSERT INTO media_servers (
                    id, name, server_type, machine_id, base_url, slug, created_at_ms, updated_at_ms
                ) VALUES (
                    'upg-srv-1', 'Upgrade Plex', 'PLEX', 'upg-mach-1', 'http://plex.local:32400', 'upgrade-plex', 1000, 1000
                )
                """.trimIndent(),
            )
            st.executeUpdate(
                """
                INSERT INTO users (
                    id, server_id, external_user_id, username, display_name, created_at_ms, updated_at_ms
                ) VALUES (
                    'upg-user-1', 'upg-srv-1', 'ext-1', 'alice', 'Alice', 1000, 1000
                )
                """.trimIndent(),
            )
            st.executeUpdate(
                """
                INSERT INTO auth_accounts (
                    id, username, username_normalized, password_hash, role, disabled, created_at_ms, updated_at_ms
                ) VALUES (
                    'upg-acc-1', 'alice', 'alice', 'test-hash', 'ADMIN', $boolFalse, 1000, 1000
                )
                """.trimIndent(),
            )
            st.executeUpdate(
                """
                INSERT INTO external_integrations (
                    id, integration_type, base_url, encrypted_secret, config_json, enabled, created_at_ms, updated_at_ms
                ) VALUES (
                    'upg-seerr-1', 'seerr', 'http://seerr.local:5055', NULL, '{}', $boolTrue, 1000, 1000
                )
                """.trimIndent(),
            )
            st.executeUpdate(
                """
                INSERT INTO seerr_requests_cache (
                    request_id, request_status, media_status, is_4k, media_type, tmdb_id,
                    miru_user_id, miru_account_id, requester_display_name, requested_at_ms, available_at_ms, synced_at_ms
                ) VALUES (
                    501, 'approved', 'available', $boolFalse, 'movie', 603,
                    'upg-user-1', 'upg-acc-1', 'Alice', 1500, 2000, 2500
                )
                """.trimIndent(),
            )
            st.executeUpdate(
                """
                INSERT INTO scheduled_jobs (
                    job_id, enabled, cron_expression, run_on_startup,
                    last_run_at_ms, last_status, last_duration_ms, last_summary,
                    last_error, next_run_at_ms, updated_at_ms
                ) VALUES (
                    'seerr_requests_sync', $boolFalse, '*/25 * * * *', $boolTrue,
                    1000, 'SUCCESS', 120, 'Synced 1',
                    NULL, 2000, 3000
                )
                """.trimIndent(),
            )
        }
    }

    DatabaseFactory.createAndMigrate(config).shouldBeRight().use { upgraded ->
        ExposedMediaServerRepository(upgraded).findById("upg-srv-1").shouldBeRight().shouldNotBeNull()
        ExposedUserRepository(upgraded).findById("upg-user-1").shouldBeRight().shouldNotBeNull()
        ExposedAuthAccountRepository(upgraded).findById("upg-acc-1").shouldBeRight().shouldNotBeNull()

        // V80 carried Seerr requests into media_requests_cache
        val reqRepo = ExposedMediaRequestRepository(upgraded)
        val migratedRequests = reqRepo.findAll().shouldBeRight()
        migratedRequests.map { it.externalRequestId } shouldContain "501"

        // V88 carried seerr_requests_sync overrides into media_requests_sync while keeping legacy row
        val jobRepo = ExposedScheduledJobRepository(upgraded)
        val migratedJob = jobRepo.findJobById("media_requests_sync").shouldBeRight().shouldNotBeNull()
        migratedJob.enabled shouldBe false
        migratedJob.cronExpression shouldBe "*/25 * * * *"
        migratedJob.runOnStartup shouldBe true
        jobRepo.findJobById("seerr_requests_sync").shouldBeRight().shouldNotBeNull()
    }

    // Re-running createAndMigrate on the upgraded DB must be an idempotent no-op
    DatabaseFactory.createAndMigrate(config).shouldBeRight().close()
}

/**
 * Verifies `V88` does not overwrite or duplicate an existing `media_requests_sync` row when
 * upgrading from `V87` (e.g., RC deployments that already have both rows).
 */
internal suspend fun assertV88DoesNotOverwriteExistingMediaRequestsSync(config: DatabaseConfig) {
    val target = config.toUpgradeTarget()
    migrateToTargetVersion(target, "87")

    val boolFalse = if (target.isPostgres) "FALSE" else "0"
    val boolTrue = if (target.isPostgres) "TRUE" else "1"
    DriverManager.getConnection(target.url, target.user, target.password).use { conn ->
        conn.createStatement().use { st ->
            st.executeUpdate(
                """
                INSERT INTO scheduled_jobs (
                    job_id, enabled, cron_expression, run_on_startup,
                    last_run_at_ms, last_status, last_duration_ms, last_summary,
                    last_error, next_run_at_ms, updated_at_ms
                ) VALUES
                ('seerr_requests_sync', $boolFalse, '*/30 * * * *', $boolFalse, 1000, 'SUCCESS', 100, 'Old', NULL, 2000, 3000),
                ('media_requests_sync', $boolTrue, '*/5 * * * *', $boolTrue, 4000, 'SUCCESS', 90, 'Current', NULL, 5000, 6000)
                """.trimIndent(),
            )
        }
    }

    DatabaseFactory.createAndMigrate(config).shouldBeRight().use { upgraded ->
        val jobRepo = ExposedScheduledJobRepository(upgraded)
        val current = jobRepo.findJobById("media_requests_sync").shouldBeRight().shouldNotBeNull()
        current.enabled shouldBe true
        current.cronExpression shouldBe "*/5 * * * *"
        current.lastSummary shouldBe "Current"
        jobRepo.findAllJobs().shouldBeRight().count { it.jobId == "media_requests_sync" } shouldBe 1
    }
}

internal fun readSqliteTableColumns(conn: Connection): Map<String, Set<String>> {
    val tables = mutableListOf<String>()
    conn.createStatement().use { st ->
        st.executeQuery(
            """
            SELECT name FROM sqlite_master
            WHERE type = 'table'
              AND name NOT LIKE 'sqlite_%'
              AND name NOT LIKE '%_fts%'
              AND name <> 'flyway_schema_history'
            ORDER BY name
            """.trimIndent(),
        ).use { rs ->
            while (rs.next()) {
                tables += rs.getString(1).lowercase()
            }
        }
    }
    return tables.associateWith { table ->
        val cols = mutableSetOf<String>()
        conn.createStatement().use { st ->
            st.executeQuery("PRAGMA table_info(\"$table\")").use { rs ->
                while (rs.next()) {
                    cols += rs.getString("name").lowercase()
                }
            }
        }
        cols
    }
}

internal fun readPostgresTableColumns(conn: Connection): Map<String, Set<String>> {
    val result = linkedMapOf<String, MutableSet<String>>()
    conn.createStatement().use { st ->
        st.executeQuery(
            """
            SELECT table_name, column_name
            FROM information_schema.columns
            WHERE table_schema = 'public'
              AND table_name <> 'flyway_schema_history'
            ORDER BY table_name, ordinal_position
            """.trimIndent(),
        ).use { rs ->
            while (rs.next()) {
                val table = rs.getString(1).lowercase()
                val col = rs.getString(2).lowercase()
                result.getOrPut(table) { linkedSetOf() } += col
            }
        }
    }
    return result
}

internal fun findPostgresTablesWithoutPrimaryKey(conn: Connection): List<String> {
    val missing = mutableListOf<String>()
    conn.createStatement().use { st ->
        st.executeQuery(
            """
            SELECT t.table_name
            FROM information_schema.tables t
            WHERE t.table_schema = 'public'
              AND t.table_type = 'BASE TABLE'
              AND t.table_name <> 'flyway_schema_history'
              AND NOT EXISTS (
                  SELECT 1
                  FROM information_schema.table_constraints tc
                  WHERE tc.table_schema = t.table_schema
                    AND tc.table_name = t.table_name
                    AND tc.constraint_type = 'PRIMARY KEY'
              )
            ORDER BY t.table_name
            """.trimIndent(),
        ).use { rs ->
            while (rs.next()) {
                missing += rs.getString(1).lowercase()
            }
        }
    }
    return missing
}
