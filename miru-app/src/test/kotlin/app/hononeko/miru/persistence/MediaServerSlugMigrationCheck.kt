package app.hononeko.miru.persistence

import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.persistence.model.MediaServerSlug
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.matchers.shouldBe
import org.flywaydb.core.Flyway
import org.flywaydb.database.postgresql.PostgreSQLConfigurationExtension
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException

private data class SlugMigrationTarget(
    val url: String,
    val user: String?,
    val password: String?,
    val migrationLocation: String,
)

private data class SeedPreSlugServer(
    val id: String,
    val name: String,
    val serverType: String,
    val machineId: String,
    val createdAtMs: Long,
)

/**
 * Migrates an empty database to V40, seeds `media_servers` rows covering duplicate names, colliding
 * pre-existing numbered names, accented and pure non-ASCII names, blank/punctuation names, reserved
 * names, and overlong names, then runs V41 and verifies identical deterministic slugs and uniqueness
 * enforcement across SQLite and PostgreSQL.
 */
internal fun assertMediaServerSlugBackfill(config: DatabaseConfig) {
    val target =
        when (config) {
            is DatabaseConfig.Sqlite ->
                SlugMigrationTarget("jdbc:sqlite:${config.path}", null, null, "classpath:db/migration/sqlite")

            is DatabaseConfig.Postgres ->
                SlugMigrationTarget(config.url, config.user, config.password, "classpath:db/migration/postgres")
        }

    val flywayConfig =
        Flyway
            .configure()
            .dataSource(target.url, target.user, target.password)
            .locations(target.migrationLocation)
            .target("40")
    if (config is DatabaseConfig.Postgres) {
        flywayConfig
            .getConfigurationExtension(PostgreSQLConfigurationExtension::class.java)
            ?.isTransactionalLock = false
    }
    flywayConfig.load().migrate()

    DriverManager.getConnection(target.url, target.user, target.password).use { conn ->
        seedPreSlugServers(conn)
    }

    val handle = DatabaseFactory.createAndMigrate(config).shouldBeRight()
    try {
        val slugsById =
            handle.dataSource.connection.use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.executeQuery("SELECT id, slug FROM media_servers ORDER BY created_at_ms ASC, id ASC").use { rs ->
                        buildMap {
                            while (rs.next()) put(rs.getString(1), rs.getString(2))
                        }
                    }
                }
            }

        slugsById shouldBe
            mapOf(
                "srv-dup-a" to "home-plex",
                "srv-pre-num" to "home-plex-2",
                "srv-dup-b" to "home-plex-3",
                "srv-dup-c" to "home-plex-4",
                "srv-accent" to "caf-media",
                "srv-cjk" to "plex",
                "srv-emoji" to "plex-2",
                "srv-punct" to "jellyfin",
                "srv-reserved-1" to "admin-server",
                "srv-reserved-2" to "default-server",
                "srv-long-1" to "a".repeat(63),
                "srv-long-2" to "${"a".repeat(61)}-2",
            )

        // Every backfilled slug must satisfy canonical MediaServerSlug validation rules.
        slugsById.values.forEach { slug ->
            MediaServerSlug.validate(slug).shouldBeRight() shouldBe slug
        }

        // Unique index on media_servers.slug must reject duplicate slug inserts at the DB level.
        var duplicateRejected = false
        handle.dataSource.connection.use { conn ->
            conn
                .prepareStatement(
                    "INSERT INTO media_servers (id, slug, name, server_type, machine_id, base_url, created_at_ms, updated_at_ms) " +
                        "VALUES ('srv-conflict', 'home-plex', 'Conflict', 'PLEX', 'm-conflict', 'http://conflict.local', 9999, 9999)",
                ).use { stmt ->
                    try {
                        stmt.executeUpdate()
                    } catch (ex: SQLException) {
                        duplicateRejected = isUniqueConstraintViolation(ex)
                    }
                }
        }
        duplicateRejected shouldBe true
    } finally {
        handle.close()
    }
}

private fun seedPreSlugServers(conn: Connection) {
    val rows =
        listOf(
            // Duplicate names + pre-existing "Home Plex 2" between them + same-timestamp tie-break on id
            SeedPreSlugServer("srv-dup-a", "Home Plex", "PLEX", "m-dup-a", 100L),
            SeedPreSlugServer("srv-pre-num", "Home Plex 2", "PLEX", "m-pre-num", 150L),
            SeedPreSlugServer("srv-dup-c", "Home Plex!!", "PLEX", "m-dup-c", 200L),
            SeedPreSlugServer("srv-dup-b", "  home  plex  ", "PLEX", "m-dup-b", 200L),
            // Accented, pure non-ASCII, emoji-only, and punctuation-only names
            SeedPreSlugServer("srv-accent", "Café Media", "JELLYFIN", "m-accent", 300L),
            SeedPreSlugServer("srv-cjk", "日本語サーバー", "PLEX", "m-cjk", 400L),
            SeedPreSlugServer("srv-emoji", "🎬🍿", "PLEX", "m-emoji", 500L),
            SeedPreSlugServer("srv-punct", "   ---   ", "JELLYFIN", "m-punct", 600L),
            // Reserved segment names
            SeedPreSlugServer("srv-reserved-1", "Admin", "PLEX", "m-res-1", 700L),
            SeedPreSlugServer("srv-reserved-2", "default", "JELLYFIN", "m-res-2", 800L),
            // Overlong (>63 chars) colliding names
            SeedPreSlugServer("srv-long-1", "a".repeat(70), "PLEX", "m-long-1", 900L),
            SeedPreSlugServer("srv-long-2", "a".repeat(70), "PLEX", "m-long-2", 1_000L),
        )

    conn
        .prepareStatement(
            "INSERT INTO media_servers (id, name, server_type, machine_id, base_url, created_at_ms, updated_at_ms) " +
                "VALUES (?, ?, ?, ?, 'http://server.local', ?, ?)",
        ).use { insert ->
            rows.forEach { row ->
                insert.setString(1, row.id)
                insert.setString(2, row.name)
                insert.setString(3, row.serverType)
                insert.setString(4, row.machineId)
                insert.setLong(5, row.createdAtMs)
                insert.setLong(6, row.createdAtMs)
                insert.executeUpdate()
            }
        }
}
