package app.hononeko.miru.persistence

import app.hononeko.miru.config.DatabaseConfig
import io.kotest.assertions.arrow.core.shouldBeRight
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import org.flywaydb.core.Flyway
import org.flywaydb.database.postgresql.PostgreSQLConfigurationExtension
import java.sql.Connection
import java.sql.DriverManager
import java.sql.SQLException

/**
 * Migrates an empty database to V93, seeds AUTO and MANUAL accounts including a legacy same-server
 * duplicate link on a single account, runs V94 + V95 via [DatabaseFactory.createAndMigrate], and
 * verifies:
 * - `media_servers.allow_self_linking` and `auth_accounts.self_link_locked` default to false.
 * - `link_source` backfills to `AUTO_EMAIL` for `AUTO` accounts and `ADMIN_MANUAL` otherwise.
 * - `server_id` backfills non-destructively on the earliest row per `(account_id, users.server_id)`
 *   so legacy duplicate rows keep `server_id IS NULL` without losing data or failing V95.
 * - V95 partial unique index blocks subsequent duplicate `(account_id, server_id)` rows where
 *   `server_id IS NOT NULL`.
 */
internal fun assertSelfServiceAccountLinkingUpgradeFromV93(config: DatabaseConfig) {
    val (url, user, password, location) =
        when (config) {
            is DatabaseConfig.Sqlite ->
                listOf("jdbc:sqlite:${config.path}", null, null, "classpath:db/migration/sqlite")
            is DatabaseConfig.Postgres ->
                listOf(config.url, config.user, config.password, "classpath:db/migration/postgres")
        }

    val isPostgres = config is DatabaseConfig.Postgres
    val flywayConfig =
        Flyway
            .configure()
            .dataSource(url, user, password)
            .locations(location)
            .javaMigrations(
                BackfillHistoryDimensionsMigration(),
                BackfillMediaGraphMigration(),
                ReconcileMediaGraphMigration(),
            ).target("93")
    if (isPostgres) {
        flywayConfig
            .getConfigurationExtension(PostgreSQLConfigurationExtension::class.java)
            ?.isTransactionalLock = false
    }
    flywayConfig.load().migrate()

    DriverManager.getConnection(url!!, user, password).use { conn ->
        seedPreV94SelfLinkData(conn)
    }

    val handle = DatabaseFactory.createAndMigrate(config).shouldBeRight()
    try {
        handle.dataSource.connection.use { conn ->
            verifyMigratedSelfLinkSchema(conn)
        }
    } finally {
        handle.close()
    }
}

private fun verifyMigratedSelfLinkSchema(conn: Connection) {
    conn.createStatement().use { stmt ->
        stmt.executeQuery("SELECT id, allow_self_linking FROM media_servers ORDER BY id").use { rs ->
            val flags = linkedMapOf<String, Boolean>()
            while (rs.next()) flags[rs.getString(1)] = rs.getBoolean(2)
            flags shouldBe mapOf("srv-jf" to false, "srv-plex" to false)
        }

        stmt.executeQuery("SELECT id, self_link_locked FROM auth_accounts ORDER BY id").use { rs ->
            val locked = linkedMapOf<String, Boolean>()
            while (rs.next()) locked[rs.getString(1)] = rs.getBoolean(2)
            locked shouldBe mapOf("acc-auto" to false, "acc-manual" to false)
        }

        stmt
            .executeQuery(
                "SELECT account_id, media_user_id, server_id, link_source " +
                    "FROM auth_account_media_users ORDER BY account_id, media_user_id",
            ).use { rs ->
                val rows = mutableListOf<List<String?>>()
                while (rs.next()) {
                    rows += listOf(rs.getString(1), rs.getString(2), rs.getString(3), rs.getString(4))
                }
                rows shouldBe
                    listOf(
                        listOf("acc-auto", "mu-plex-1", "srv-plex", "AUTO_EMAIL"),
                        listOf("acc-auto", "mu-plex-2", null, "AUTO_EMAIL"),
                        listOf("acc-manual", "mu-jf-1", "srv-jf", "ADMIN_MANUAL"),
                    )
            }
    }

    // V95 partial unique index blocks inserting a second non-null (account_id, server_id) row
    shouldThrow<SQLException> {
        conn
            .prepareStatement(
                "INSERT INTO auth_account_media_users (account_id, media_user_id, server_id, link_source, created_at_ms) " +
                    "VALUES ('acc-manual', 'mu-jf-2', 'srv-jf', 'SELF_VERIFIED', 5000)",
            ).use { it.executeUpdate() }
    }
}

private fun seedPreV94SelfLinkData(conn: Connection) {
    conn.createStatement().use { stmt ->
        stmt.executeUpdate(
            "INSERT INTO media_servers (id, slug, name, server_type, machine_id, base_url, created_at_ms, updated_at_ms) " +
                "VALUES ('srv-plex', 'plex', 'Plex', 'PLEX', 'mach-v93-plex', 'http://plex.local:32400', 100, 100)",
        )
        stmt.executeUpdate(
            "INSERT INTO media_servers (id, slug, name, server_type, machine_id, base_url, created_at_ms, updated_at_ms) " +
                "VALUES ('srv-jf', 'jf', 'Jellyfin', 'JELLYFIN', 'mach-v93-jf', 'http://jf.local:8096', 100, 100)",
        )
    }
    conn
        .prepareStatement(
            "INSERT INTO users (id, server_id, external_user_id, username, created_at_ms, updated_at_ms) " +
                "VALUES (?, ?, ?, ?, 100, 100)",
        ).use { ps ->
            listOf(
                Triple("mu-plex-1", "srv-plex", "101"),
                Triple("mu-plex-2", "srv-plex", "102"),
                Triple("mu-jf-1", "srv-jf", "jf-1"),
                Triple("mu-jf-2", "srv-jf", "jf-2"),
            ).forEach { (id, serverId, extId) ->
                ps.setString(1, id)
                ps.setString(2, serverId)
                ps.setString(3, extId)
                ps.setString(4, id)
                ps.executeUpdate()
            }
        }
    conn
        .prepareStatement(
            "INSERT INTO auth_accounts (id, username, username_normalized, password_hash, role, auth_provider, " +
                "media_user_link_mode, created_at_ms, updated_at_ms) VALUES (?, ?, ?, '', 'USER', ?, ?, 100, 100)",
        ).use { ps ->
            listOf(
                Triple("acc-auto", "OIDC", "AUTO"),
                Triple("acc-manual", "LOCAL", "MANUAL"),
            ).forEach { (id, provider, mode) ->
                ps.setString(1, id)
                ps.setString(2, id)
                ps.setString(3, id)
                ps.setString(4, provider)
                ps.setString(5, mode)
                ps.executeUpdate()
            }
        }
    conn
        .prepareStatement(
            "INSERT INTO auth_account_media_users (account_id, media_user_id, created_at_ms) VALUES (?, ?, ?)",
        ).use { ps ->
            listOf(
                Triple("acc-auto", "mu-plex-1", 1_000L),
                Triple("acc-auto", "mu-plex-2", 2_000L),
                Triple("acc-manual", "mu-jf-1", 1_500L),
            ).forEach { (accountId, mediaUserId, createdAt) ->
                ps.setString(1, accountId)
                ps.setString(2, mediaUserId)
                ps.setLong(3, createdAt)
                ps.executeUpdate()
            }
        }
}
