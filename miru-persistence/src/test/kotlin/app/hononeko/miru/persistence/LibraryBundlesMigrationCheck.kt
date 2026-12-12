package app.hononeko.miru.persistence

import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.persistence.model.LibraryBundleMemberRefRecord
import app.hononeko.miru.persistence.repository.ExposedLibraryBundleRepository
import app.hononeko.miru.persistence.repository.ExposedMediaServerRepository
import io.kotest.assertions.arrow.core.shouldBeLeft
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import org.flywaydb.core.Flyway
import org.flywaydb.database.postgresql.PostgreSQLConfigurationExtension
import java.sql.DriverManager

/**
 * Migrates an empty database to V61, seeds two media servers, upgrades through V62
 * (`library_bundles` + `library_bundle_members`), and verifies unique member membership
 * (`PRIMARY KEY (server_id, section_key)`) and `ON DELETE CASCADE` on SQLite & PostgreSQL.
 */
internal suspend fun assertLibraryBundlesUpgradeFromV61(config: DatabaseConfig) {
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
            .target("61")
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
                    "VALUES ('srv-v61-a', 'plex-v61', 'V61 Plex', 'PLEX', 'mach-v61-a', 'http://plex.local:32400', 1000, 1000)",
            ).use { it.executeUpdate() }
        conn
            .prepareStatement(
                "INSERT INTO media_servers (id, slug, name, server_type, machine_id, base_url, created_at_ms, updated_at_ms) " +
                    "VALUES ('srv-v61-b', 'jf-v61', 'V61 Jellyfin', 'JELLYFIN', 'mach-v61-b', 'http://jf.local:8096', 1000, 1000)",
            ).use { it.executeUpdate() }
    }

    val handle = DatabaseFactory.createAndMigrate(config).shouldBeRight()
    try {
        val bundleRepo = ExposedLibraryBundleRepository(handle)
        val serverRepo = ExposedMediaServerRepository(handle)

        bundleRepo.findAll().shouldBeRight().shouldBeEmpty()
        bundleRepo
            .create(
                id = "b-v62-1",
                name = "Movies",
                sectionType = "movie",
                members =
                    listOf(
                        LibraryBundleMemberRefRecord("srv-v61-a", "1"),
                        LibraryBundleMemberRefRecord("srv-v61-b", "movies-jf"),
                    ),
                nowMs = 2_000L,
            ).shouldBeRight()

        // Duplicate (server_id, section_key) in another bundle must be rejected as Conflict.
        bundleRepo
            .create(
                id = "b-v62-dup",
                name = "Dup",
                sectionType = "movie",
                members = listOf(LibraryBundleMemberRefRecord("srv-v61-a", "1")),
                nowMs = 2_500L,
            ).shouldBeLeft()

        // Deleting a parent server cascades its library_bundle_members row cleanly.
        serverRepo.delete("srv-v61-b").shouldBeRight()
        bundleRepo.findById("b-v62-1").shouldBeRight()!!.members shouldHaveSize 1

        // Deleting the bundle removes remaining member rows cleanly.
        bundleRepo.delete("b-v62-1").shouldBeRight() shouldBe true
        bundleRepo.findAll().shouldBeRight().shouldBeEmpty()
    } finally {
        handle.close()
    }
}
