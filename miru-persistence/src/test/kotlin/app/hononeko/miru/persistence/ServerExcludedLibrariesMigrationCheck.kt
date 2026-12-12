package app.hononeko.miru.persistence

import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.persistence.repository.ExposedLibraryExclusionRepository
import app.hononeko.miru.persistence.repository.ExposedMediaServerRepository
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactlyInAnyOrder
import io.kotest.matchers.shouldBe
import org.flywaydb.core.Flyway
import org.flywaydb.database.postgresql.PostgreSQLConfigurationExtension
import java.sql.DriverManager
import java.sql.SQLException

/**
 * Migrates an empty database to V60, seeds a media server and library sections, upgrades through
 * V61 (`server_excluded_libraries`), and verifies schema constraints (`PRIMARY KEY (server_id,
 * section_key)` and `ON DELETE CASCADE`) across SQLite and PostgreSQL.
 */
internal suspend fun assertServerExcludedLibrariesUpgradeFromV60(config: DatabaseConfig) {
    val (url, user, password, location) =
        when (config) {
            is DatabaseConfig.Sqlite ->
                arrayOf("jdbc:sqlite:${config.path}", null, null, "classpath:db/migration/sqlite")

            is DatabaseConfig.Postgres ->
                arrayOf(config.url, config.user, config.password, "classpath:db/migration/postgres")
        }

    val flywayConfig =
        Flyway
            .configure()
            .dataSource(url, user, password)
            .locations(location)
            .javaMigrations(BackfillHistoryDimensionsMigration(), BackfillMediaGraphMigration())
            .target("60")
    if (config is DatabaseConfig.Postgres) {
        flywayConfig
            .getConfigurationExtension(PostgreSQLConfigurationExtension::class.java)
            ?.isTransactionalLock = false
    }
    flywayConfig.load().migrate()

    DriverManager.getConnection(url!!, user, password).use { conn ->
        conn
            .prepareStatement(
                "INSERT INTO media_servers (id, slug, name, server_type, machine_id, base_url, created_at_ms, updated_at_ms) " +
                    "VALUES ('srv-v60', 'plex-v60', 'V60 Plex', 'PLEX', 'mach-v60', 'http://plex.local:32400', 1000, 1000)",
            ).use { it.executeUpdate() }
        conn
            .prepareStatement(
                "INSERT INTO library_sections (server_id, section_key, title, section_type, item_count, updated_at_ms) " +
                    "VALUES ('srv-v60', '1', 'Movies', 'movie', 10, 1000)",
            ).use { it.executeUpdate() }
    }

    val handle = DatabaseFactory.createAndMigrate(config).shouldBeRight()
    try {
        val exclusionRepo = ExposedLibraryExclusionRepository(handle)
        val serverRepo = ExposedMediaServerRepository(handle)

        exclusionRepo.findByServer("srv-v60").shouldBeRight().shouldBeEmpty()
        exclusionRepo.replaceForServer("srv-v60", setOf("1", "2"), 2_000L).shouldBeRight() shouldContainExactlyInAnyOrder listOf("1", "2")

        // Composite PK (server_id, section_key) rejects duplicate inserts at the DB level.
        var duplicateRejected = false
        handle.dataSource.connection.use { conn ->
            conn
                .prepareStatement(
                    "INSERT INTO server_excluded_libraries (server_id, section_key, excluded_at_ms) " +
                        "VALUES ('srv-v60', '1', 3000)",
                ).use { stmt ->
                    try {
                        stmt.executeUpdate()
                    } catch (ex: SQLException) {
                        duplicateRejected = isUniqueConstraintViolation(ex)
                    }
                }
        }
        duplicateRejected shouldBe true

        // ON DELETE CASCADE clears server_excluded_libraries when the parent server is deleted.
        serverRepo.delete("srv-v60").shouldBeRight()
        exclusionRepo.findAll().shouldBeRight().shouldBeEmpty()
    } finally {
        handle.close()
    }
}
