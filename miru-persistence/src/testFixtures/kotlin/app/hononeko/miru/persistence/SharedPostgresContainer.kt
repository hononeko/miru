package app.hononeko.miru.persistence

import app.hononeko.miru.config.DatabaseConfig
import org.testcontainers.postgresql.PostgreSQLContainer
import java.sql.DriverManager
import java.util.concurrent.atomic.AtomicInteger

/**
 * Process-wide PostgreSQL Testcontainer shared across all integration test specs in a Gradle
 * `integrationTest` fork. Each spec/test gets its own freshly created database via
 * [createDatabaseConfig], giving full schema/migration isolation without paying the container
 * pull/startup cost per spec.
 */
object SharedPostgresContainer {
    private val dbCounter = AtomicInteger(0)

    private val container: PostgreSQLContainer by lazy {
        PostgreSQLContainer("postgres:16-alpine")
            .withDatabaseName("miru_root")
            .withUsername("miru")
            .withPassword("miru_test_password")
            .withCommand(
                "postgres",
                "-c",
                "fsync=off",
                "-c",
                "synchronous_commit=off",
                "-c",
                "full_page_writes=off",
                "-c",
                "shared_buffers=256MB",
                "-c",
                "work_mem=64MB",
                "-c",
                "maintenance_work_mem=256MB",
            )
            .also { pg ->
                pg.start()
                Runtime.getRuntime().addShutdownHook(
                    Thread {
                        if (pg.isRunning) {
                            pg.stop()
                        }
                    },
                )
            }
    }

    val jdbcUrl: String
        get() = container.jdbcUrl

    val username: String
        get() = container.username

    val password: String
        get() = container.password

    fun createDatabaseConfig(
        prefix: String,
        maxPoolSize: Int = 4,
    ): DatabaseConfig.Postgres {
        val sanitized = prefix.lowercase().replace(Regex("[^a-z0-9_]"), "_")
        val databaseName = "${sanitized}_${dbCounter.incrementAndGet()}"
        val pg = container
        synchronized(this) {
            DriverManager.getConnection(pg.jdbcUrl, pg.username, pg.password).use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.executeUpdate("CREATE DATABASE $databaseName")
                }
            }
        }
        return DatabaseConfig.Postgres(
            url = pg.jdbcUrl.replace("/${pg.databaseName}", "/$databaseName"),
            user = pg.username,
            password = pg.password,
            maxPoolSize = maxPoolSize,
        )
    }
}
