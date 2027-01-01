package app.hononeko.miru.persistence

import app.hononeko.miru.config.DatabaseConfig
import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.rollup.STATS_ROLLUP_VERSION
import arrow.core.Either
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.flywaydb.core.Flyway
import org.flywaydb.database.postgresql.PostgreSQLConfigurationExtension
import org.jetbrains.exposed.v1.jdbc.Database
import org.slf4j.LoggerFactory
import java.nio.channels.FileChannel
import java.nio.file.FileSystemException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import app.hononeko.miru.persistence.port.DatabaseDialect
import app.hononeko.miru.persistence.port.DatabaseTelemetry
import app.hononeko.miru.persistence.port.DatabaseTelemetryListener
import app.hononeko.miru.persistence.port.SqliteWritePriorityGate
import app.hononeko.miru.persistence.port.WritePriority

private const val SQLITE_ANALYSIS_LIMIT = 1000

class DatabaseHandle(
    val dataSource: HikariDataSource,
    val database: Database,
    val dialect: DatabaseDialect,
    val readDataSource: HikariDataSource = dataSource,
    val readDatabase: Database = database,
    val writeGate: SqliteWritePriorityGate? = if (dialect == DatabaseDialect.SQLITE) SqliteWritePriorityGate() else null,
    val slowQueryThresholdMs: Long = DatabaseConfig.DEFAULT_SLOW_QUERY_MS,
    telemetryListener: DatabaseTelemetryListener? = null,
    val historySearchTrgmStatus: HistorySearchTrgmStatus? = null,
) : AutoCloseable {
    val telemetry: DatabaseTelemetry =
        DatabaseTelemetry(
            slowQueryThresholdMs = slowQueryThresholdMs,
            listener = telemetryListener,
        )

    init {
        if (writeGate != null) {
            writeGate.onWaitRecorded = { priority, waitNanos -> telemetry.recordWriteWait(priority, waitNanos) }
            SqliteWriteGateRegistry.register(database, writeGate)
        }
        DatabaseTelemetryRegistry.register(database, telemetry)
        if (readDatabase !== database) {
            DatabaseTelemetryRegistry.register(readDatabase, telemetry)
        }
    }

    fun attachTelemetryListener(listener: DatabaseTelemetryListener?) {
        telemetry.attachListener(listener)
    }

    /** Borrows a JDBC connection from the write pool without exposing HikariCP types to callers. */
    fun openWriteConnection(): java.sql.Connection = dataSource.connection

    /** Borrows a JDBC connection from the read pool without exposing HikariCP types to callers. */
    fun openReadConnection(): java.sql.Connection = readDataSource.connection

    /**
     * Runs SQLite's bounded `PRAGMA optimize(0x10002)` on the write connection so `sqlite_stat1`
     * stays accurate after startup/migrations or bulk imports. No-op for PostgreSQL.
     */
    suspend fun optimizeQueryPlanner(): Either<MiruError.PersistenceError, Unit> {
        if (dialect != DatabaseDialect.SQLITE) return Either.Right(Unit)
        val runOptimize: suspend () -> Either<MiruError.PersistenceError, Unit> = {
            withContext(Dispatchers.IO) {
                Either
                    .catch {
                        dataSource.connection.use { conn ->
                            conn.createStatement().use { stmt ->
                                stmt.execute("PRAGMA analysis_limit = $SQLITE_ANALYSIS_LIMIT")
                                stmt.execute("PRAGMA optimize(0x10002)")
                            }
                        }
                        Unit
                    }.mapLeft { ex ->
                        MiruError.PersistenceError(
                            operation = "sqlite_optimize_planner",
                            message = "Failed to optimize SQLite query planner: ${ex.message ?: ex.javaClass.simpleName}",
                            cause = ex,
                        )
                    }
            }
        }
        return writeGate?.withPermit(WritePriority.BACKGROUND) { runOptimize() } ?: runOptimize()
    }

    private enum class WalCheckpointMode(
        val sql: String,
    ) {
        PASSIVE("PASSIVE"),
        TRUNCATE("TRUNCATE"),
    }

    /**
     * Runs a non-blocking `PRAGMA wal_checkpoint(PASSIVE)` on the SQLite write connection to keep
     * WAL file size bounded during chunked rollup rebuilds and bulk imports. No-op for PostgreSQL.
     */
    suspend fun checkpointWalPassive(): Either<MiruError.PersistenceError, Unit> = checkpointWal(WalCheckpointMode.PASSIVE)

    /**
     * Runs `PRAGMA wal_checkpoint(TRUNCATE)` on the SQLite write connection after bulk imports so
     * committed WAL frames are folded back into the main database file and `-wal` is truncated to
     * zero bytes instead of remaining pinned in OS page cache. No-op for PostgreSQL.
     */
    suspend fun checkpointWalTruncate(): Either<MiruError.PersistenceError, Unit> = checkpointWal(WalCheckpointMode.TRUNCATE)

    private suspend fun checkpointWal(mode: WalCheckpointMode): Either<MiruError.PersistenceError, Unit> {
        if (dialect != DatabaseDialect.SQLITE) return Either.Right(Unit)
        val runCheckpoint: suspend () -> Either<MiruError.PersistenceError, Unit> = {
            withContext(Dispatchers.IO) {
                Either
                    .catch {
                        dataSource.connection.use { conn ->
                            conn.createStatement().use { stmt ->
                                stmt.execute("PRAGMA wal_checkpoint(${mode.sql})")
                            }
                        }
                        Unit
                    }.mapLeft { ex ->
                        MiruError.PersistenceError(
                            operation = "sqlite_wal_checkpoint",
                            message = "Failed to checkpoint SQLite WAL (${mode.sql}): ${ex.message ?: ex.javaClass.simpleName}",
                            cause = ex,
                        )
                    }
            }
        }
        return writeGate?.withPermit(WritePriority.BACKGROUND) { runCheckpoint() } ?: runCheckpoint()
    }

    override fun close() {
        SqliteWriteGateRegistry.unregister(database)
        DatabaseTelemetryRegistry.unregister(database)
        if (readDatabase !== database) {
            DatabaseTelemetryRegistry.unregister(readDatabase)
        }
        var firstError: Throwable? = null
        if (readDataSource !== dataSource) {
            try {
                readDataSource.close()
            } catch (ex: Throwable) {
                firstError = ex
            }
        }
        try {
            dataSource.close()
        } catch (ex: Throwable) {
            if (firstError == null) {
                firstError = ex
            } else {
                firstError.addSuppressed(ex)
            }
        }
        if (firstError != null) {
            throw firstError
        }
    }
}

object DatabaseFactory {
    private val logger = LoggerFactory.getLogger(DatabaseFactory::class.java)

    private const val SQLITE_LOCATION = "classpath:db/migration/sqlite"
    private const val POSTGRES_LOCATION = "classpath:db/migration/postgres"
    // Kept at 16 MiB per connection (5 pooled connections = <=80 MiB private native heap) so 512 MiB
    // containers do not OOM under concurrent heavy queries; shared 256 MiB mmap covers read caching.
    private const val SQLITE_CACHE_SIZE_KIB = "-16000"
    private const val SQLITE_MMAP_SIZE_BYTES = "268435456"
    private const val SQLITE_INIT_SQL = "PRAGMA foreign_keys = ON;"
    private const val SQLITE_READ_INIT_SQL = "PRAGMA query_only = ON;"
    private const val POSTGRES_MIN_IDLE = 2
    private const val POSTGRES_KEEPALIVE_TIME_MS = 300_000L
    private const val POSTGRES_CONNECT_TIMEOUT_SECONDS = "10"

    fun createAndMigrate(
        config: DatabaseConfig,
        telemetryListener: DatabaseTelemetryListener? = null,
    ): Either<MiruError.PersistenceError, DatabaseHandle> {
        var dataSource: HikariDataSource? = null
        var readDataSource: HikariDataSource? = null
        return try {
            val dialect =
                when (config) {
                    is DatabaseConfig.Sqlite -> {
                        if (config.path.isNotBlank()) {
                            when (val preflight = ensureSqlitePathWritable(config.path)) {
                                is Either.Left -> return preflight
                                is Either.Right -> Unit
                            }
                        }
                        DatabaseDialect.SQLITE
                    }

                    is DatabaseConfig.Postgres -> DatabaseDialect.POSTGRES
                }

            val hikariConfig = buildHikariConfig(config)
            dataSource = HikariDataSource(hikariConfig)

            val migrationLocation =
                when (dialect) {
                    DatabaseDialect.SQLITE -> SQLITE_LOCATION
                    DatabaseDialect.POSTGRES -> POSTGRES_LOCATION
                }

            val flywayConfig =
                Flyway
                    .configure()
                    .dataSource(dataSource)
                    .locations(migrationLocation)
                    .javaMigrations(
                        BackfillHistoryDimensionsMigration(),
                        BackfillMediaGraphMigration(),
                        ReconcileMediaGraphMigration(),
                    )
                    .validateMigrationNaming(true)
            if (dialect == DatabaseDialect.POSTGRES) {
                // Session-level advisory lock avoids holding an open transaction on Flyway's metadata
                // connection, which otherwise deadlocks with CREATE INDEX CONCURRENTLY migrations.
                flywayConfig
                    .getConfigurationExtension(PostgreSQLConfigurationExtension::class.java)
                    ?.isTransactionalLock = false
            }
            val result = flywayConfig.load().migrate()
            alignEmptyStatsRollupVersion(dataSource)

            val database = Database.connect(datasource = dataSource)
            val resolvedReadDataSource: HikariDataSource
            val resolvedReadDatabase: Database
            var historySearchTrgmStatus: HistorySearchTrgmStatus? = null
            when (config) {
                is DatabaseConfig.Sqlite -> {
                    if (!isInMemorySqlite(config.path)) {
                        val reader = HikariDataSource(buildSqliteReadHikariConfig(config))
                        readDataSource = reader
                        resolvedReadDataSource = reader
                        resolvedReadDatabase = Database.connect(datasource = reader)
                    } else {
                        resolvedReadDataSource = dataSource
                        resolvedReadDatabase = database
                    }
                }

                is DatabaseConfig.Postgres -> {
                    PostgresStorageTuning.reconcileBrinIndex(
                        dataSource = dataSource,
                        enabled = config.brinIndexEnabled,
                        statementTimeoutMs = config.statementTimeoutMs,
                    )
                    historySearchTrgmStatus = PostgresStorageTuning.checkHistorySearchTrgmIndex(dataSource = dataSource)
                    val reader = HikariDataSource(buildPostgresReadHikariConfig(config))
                    readDataSource = reader
                    resolvedReadDataSource = reader
                    resolvedReadDatabase = Database.connect(datasource = reader)
                }
            }

            logger.info(
                "Database initialized (dialect={}, migrationsExecuted={}, writePoolSize={}, readPoolSize={}, separateReadPool={})",
                dialect,
                result.migrationsExecuted,
                dataSource.maximumPoolSize,
                resolvedReadDataSource.maximumPoolSize,
                resolvedReadDataSource !== dataSource,
            )

            Either.Right(
                DatabaseHandle(
                    dataSource = dataSource,
                    database = database,
                    dialect = dialect,
                    readDataSource = resolvedReadDataSource,
                    readDatabase = resolvedReadDatabase,
                    slowQueryThresholdMs = config.slowQueryMs,
                    telemetryListener = telemetryListener,
                    historySearchTrgmStatus = historySearchTrgmStatus,
                ),
            )
        } catch (ex: Exception) {
            if (readDataSource != null && readDataSource !== dataSource) {
                Either.catch { readDataSource.close() }.fold(ifLeft = {}, ifRight = {})
            }
            Either.catch { dataSource?.close() }.fold(ifLeft = {}, ifRight = {})
            val secretToRedact = (config as? DatabaseConfig.Postgres)?.password
            val sanitizedMessage = sanitizeErrorMessage(ex.message, secretToRedact)
            Either.Left(
                MiruError.PersistenceError(
                    operation = "database_migrate",
                    message = "Failed to initialize or migrate database: $sanitizedMessage",
                    cause = ex,
                ),
            )
        }
    }

    fun buildHikariConfig(config: DatabaseConfig): HikariConfig =
        when (config) {
            is DatabaseConfig.Sqlite -> {
                require(config.path.isNotBlank()) { "SQLite path must not be blank" }
                require(config.readPoolSize >= 1) { "SQLite read pool size must be >= 1" }
                ensureSqliteParentDirectory(config.path)
                HikariConfig().apply {
                    poolName = "miru-sqlite"
                    driverClassName = "org.sqlite.JDBC"
                    jdbcUrl = "jdbc:sqlite:${config.path}"
                    maximumPoolSize = 1
                    connectionInitSql = SQLITE_INIT_SQL
                    addDataSourceProperty("journal_mode", "WAL")
                    addDataSourceProperty("busy_timeout", "5000")
                    addDataSourceProperty("foreign_keys", "true")
                    addDataSourceProperty("synchronous", "NORMAL")
                    addDataSourceProperty("transaction_mode", "IMMEDIATE")
                    // FILE keeps small temp B-trees in SQLite's bounded 16 MiB page cache and spills
                    // large ad-hoc sorts to /tmp instead of unbounded native heap (prevents 512 MiB OOM).
                    addDataSourceProperty("temp_store", "FILE")
                    addDataSourceProperty("cache_size", SQLITE_CACHE_SIZE_KIB)
                    addDataSourceProperty("mmap_size", SQLITE_MMAP_SIZE_BYTES)
                }
            }

            is DatabaseConfig.Postgres -> {
                require(config.maxPoolSize >= 1) { "PostgreSQL max pool size must be >= 1" }
                require(config.statementTimeoutMs >= 0) { "PostgreSQL statement timeout must be >= 0" }
                HikariConfig().apply {
                    poolName = "miru-postgres"
                    driverClassName = "org.postgresql.Driver"
                    jdbcUrl = config.url
                    username = config.user
                    password = config.password
                    maximumPoolSize = config.maxPoolSize
                    minimumIdle = minOf(POSTGRES_MIN_IDLE, config.maxPoolSize)
                    keepaliveTime = POSTGRES_KEEPALIVE_TIME_MS
                    if (config.statementTimeoutMs > 0) {
                        connectionInitSql = "SET statement_timeout = ${config.statementTimeoutMs}"
                    }
                    addDataSourceProperty("ApplicationName", "miru-postgres")
                    addDataSourceProperty("tcpKeepAlive", "true")
                    addDataSourceProperty("connectTimeout", POSTGRES_CONNECT_TIMEOUT_SECONDS)
                    addDataSourceProperty("reWriteBatchedInserts", "true")
                }
            }
        }

    internal fun buildPostgresReadHikariConfig(config: DatabaseConfig.Postgres): HikariConfig {
        require(config.readMaxPoolSize >= 1) { "PostgreSQL read max pool size must be >= 1" }
        require(config.readStatementTimeoutMs >= 0) { "PostgreSQL read statement timeout must be >= 0" }
        val targetReadUrl = config.readUrl?.trim()?.takeIf { it.isNotEmpty() } ?: config.url
        return HikariConfig().apply {
            poolName = "miru-postgres-reader"
            driverClassName = "org.postgresql.Driver"
            jdbcUrl = targetReadUrl
            username = config.user
            password = config.password
            maximumPoolSize = config.readMaxPoolSize
            minimumIdle = minOf(POSTGRES_MIN_IDLE, config.readMaxPoolSize)
            keepaliveTime = POSTGRES_KEEPALIVE_TIME_MS
            isReadOnly = true
            connectionInitSql =
                if (config.readStatementTimeoutMs > 0) {
                    "SET default_transaction_read_only = on; SET statement_timeout = ${config.readStatementTimeoutMs}"
                } else {
                    "SET default_transaction_read_only = on"
                }
            addDataSourceProperty("ApplicationName", "miru-postgres-reader")
            addDataSourceProperty("tcpKeepAlive", "true")
            addDataSourceProperty("connectTimeout", POSTGRES_CONNECT_TIMEOUT_SECONDS)
            addDataSourceProperty("reWriteBatchedInserts", "true")
        }
    }

    private fun buildSqliteReadHikariConfig(config: DatabaseConfig.Sqlite): HikariConfig =
        HikariConfig().apply {
            poolName = "miru-sqlite-reader"
            driverClassName = "org.sqlite.JDBC"
            jdbcUrl = "jdbc:sqlite:${config.path}"
            maximumPoolSize = config.readPoolSize
            connectionInitSql = SQLITE_READ_INIT_SQL
            addDataSourceProperty("busy_timeout", "5000")
            addDataSourceProperty("foreign_keys", "true")
            addDataSourceProperty("temp_store", "FILE")
            addDataSourceProperty("cache_size", SQLITE_CACHE_SIZE_KIB)
            addDataSourceProperty("mmap_size", SQLITE_MMAP_SIZE_BYTES)
        }

    internal fun isInMemorySqlite(path: String): Boolean = DatabaseConfig.Sqlite.isInMemoryPath(path)

    internal fun ensureSqlitePathWritable(path: String): Either<MiruError.PersistenceError, Unit> {
        val trimmed = path.trim()
        if (trimmed.isEmpty() || isInMemorySqlite(trimmed) || trimmed.lowercase().startsWith("file:")) {
            return Either.Right(Unit)
        }

        val dbPath = Path.of(trimmed).toAbsolutePath().normalize()
        val parent = dbPath.parent
        if (parent != null) {
            when (val parentResult = ensureSqliteDirectoryWritable(parent, dbPath)) {
                is Either.Left -> return parentResult
                is Either.Right -> Unit
            }
        }

        if (!Files.exists(dbPath)) {
            return Either.Right(Unit)
        }
        if (Files.isDirectory(dbPath)) {
            return Either.Left(
                MiruError.PersistenceError(
                    operation = "database_migrate",
                    message =
                        "SQLite database path '$dbPath' is a directory, not a file. " +
                            "Mount a writable parent directory (for example '/data') instead of bind-mounting a file path.",
                ),
            )
        }

        val filesToCheck =
            listOf(dbPath, Path.of("$dbPath-wal"), Path.of("$dbPath-shm"))
                .filter { Files.exists(it) && !Files.isDirectory(it) }
        for (file in filesToCheck) {
            when (val fileResult = verifySqliteFileReadWrite(file, parent)) {
                is Either.Left -> return fileResult
                is Either.Right -> Unit
            }
        }

        return Either.Right(Unit)
    }

    private fun ensureSqliteDirectoryWritable(
        parent: Path,
        dbPath: Path,
    ): Either<MiruError.PersistenceError, Unit> {
        if (!Files.exists(parent)) {
            val createResult = Either.catch { Files.createDirectories(parent) }
            if (createResult is Either.Left) {
                val targetPath = findNearestExistingPath(parent) ?: parent
                val message =
                    if (Files.exists(targetPath) && !Files.isDirectory(targetPath)) {
                        "SQLite parent path '$targetPath' is not a directory (database path: '$dbPath')."
                    } else {
                        buildUnwritableDirectoryMessage(targetPath, dbPath, createResult.value)
                    }
                return Either.Left(
                    MiruError.PersistenceError(
                        operation = "database_migrate",
                        message = message,
                        cause = createResult.value,
                    ),
                )
            }
        }

        if (!Files.isDirectory(parent)) {
            return Either.Left(
                MiruError.PersistenceError(
                    operation = "database_migrate",
                    message = "SQLite parent path '$parent' is not a directory (database path: '$dbPath').",
                ),
            )
        }

        return Either
            .catch {
                var probe: Path? = null
                try {
                    probe = Files.createTempFile(parent, ".miru-write-check-", ".tmp")
                } finally {
                    probe?.let { Files.deleteIfExists(it) }
                }
            }.mapLeft { ex ->
                MiruError.PersistenceError(
                    operation = "database_migrate",
                    message = buildUnwritableDirectoryMessage(parent, dbPath, ex),
                    cause = ex,
                )
            }
    }

    private fun verifySqliteFileReadWrite(
        file: Path,
        parent: Path?,
    ): Either<MiruError.PersistenceError, Unit> =
        Either
            .catch {
                FileChannel.open(file, StandardOpenOption.READ, StandardOpenOption.WRITE).use {}
            }.mapLeft { ex ->
                MiruError.PersistenceError(
                    operation = "database_migrate",
                    message = buildUnwritableFileMessage(file, parent, ex),
                    cause = ex,
                )
            }

    private tailrec fun findNearestExistingPath(path: Path): Path? {
        if (Files.exists(path)) return path
        val parent = path.parent ?: return null
        return findNearestExistingPath(parent)
    }

    private fun buildUnwritableDirectoryMessage(
        directory: Path,
        dbPath: Path,
        cause: Throwable,
    ): String {
        val reason = formatFileSystemError(cause)
        return "SQLite data directory '$directory' is not writable by the current user (database path: '$dbPath', reason: $reason). " +
            "Ensure the host directory is mounted read-write and owned by the Miru container user " +
            "(for example: 'chown -R 10001:10001 $directory', or 'chown -R 99:100 $directory' on Unraid)."
    }

    private fun buildUnwritableFileMessage(
        file: Path,
        parent: Path?,
        cause: Throwable,
    ): String {
        val reason = formatFileSystemError(cause)
        val chownTarget = parent ?: file
        return "SQLite database file '$file' is not readable and writable by the current user (reason: $reason). " +
            "Fix ownership or permissions so the Miru container user can read and write it " +
            "(for example: 'chown -R 10001:10001 $chownTarget', or 'chown -R 99:100 $chownTarget' on Unraid)."
    }

    private fun formatFileSystemError(cause: Throwable): String =
        when (cause) {
            is FileSystemException -> cause.reason?.takeIf { it.isNotBlank() } ?: cause.javaClass.simpleName
            else -> cause.message?.takeIf { it.isNotBlank() } ?: cause.javaClass.simpleName
        }

    private fun ensureSqliteParentDirectory(path: String) {
        val trimmed = path.trim()
        if (!isInMemorySqlite(trimmed) && !trimmed.lowercase().startsWith("file:")) {
            Path
                .of(trimmed)
                .toAbsolutePath()
                .normalize()
                .parent
                ?.let { Files.createDirectories(it) }
        }
    }

    private fun alignEmptyStatsRollupVersion(dataSource: HikariDataSource) {
        dataSource.connection.use { conn ->
            conn
                .prepareStatement(
                    "UPDATE stats_rollup_state SET rollup_version = ? " +
                        "WHERE id = 1 AND rollup_version < ? AND history_row_count = 0 " +
                        "AND NOT EXISTS (SELECT 1 FROM playback_history)",
                ).use { stmt ->
                    stmt.setInt(1, STATS_ROLLUP_VERSION)
                    stmt.setInt(2, STATS_ROLLUP_VERSION)
                    stmt.executeUpdate()
                }
        }
    }

    private fun sanitizeErrorMessage(
        message: String?,
        password: String?,
    ): String {
        var sanitized = message ?: "Unexpected database error"
        if (!password.isNullOrEmpty()) {
            sanitized = sanitized.replace(password, "***")
        }
        return sanitized.replace(Regex("""(?i)(password=)[^&\s;]+"""), "$1***")
    }
}
