package app.hononeko.miru.persistence

import app.hononeko.miru.backup.DatabaseBackupSnapshotPort
import app.hononeko.miru.backup.SnapshotMetadata
import app.hononeko.miru.backup.SnapshotVerification
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.raise.either
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.sqlite.SQLiteConfig
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.sql.DriverManager
import java.sql.SQLException
import app.hononeko.miru.persistence.port.DatabaseDialect
import app.hononeko.miru.persistence.port.SqliteWritePriorityGate
import app.hononeko.miru.persistence.port.WritePriority

private const val SQLITE_BACKUP_BUSY_TIMEOUT_MS = 5_000
private const val SQLITE_BACKUP_CACHE_SIZE_KIB = -16_000
private val OWNER_ONLY_FILE_PERMS = PosixFilePermissions.fromString("rw-------")

/**
 * SQLite implementation of [DatabaseBackupSnapshotPort] using native `VACUUM INTO` over a
 * dedicated short-lived WAL connection so live `WritePriority.HIGH` writes continue uninterrupted.
 */
class SqliteDatabaseBackupSnapshotPort(
    sqlitePath: Path,
    private val writeGate: SqliteWritePriorityGate? = null,
) : DatabaseBackupSnapshotPort {
    override val dialect: DatabaseDialect = DatabaseDialect.SQLITE
    override val supported: Boolean = true
    override val unsupportedReason: String? = null

    private val normalizedSqlitePath: Path = sqlitePath.toAbsolutePath().normalize()

    override suspend fun createSnapshot(targetPath: Path): Either<MiruError, SnapshotMetadata> =
        either {
            val normalizedTarget = targetPath.toAbsolutePath().normalize()
            val vacuumResult = runVacuumInto(normalizedTarget)
            val finalVacuum =
                when (vacuumResult) {
                    is Either.Right -> vacuumResult
                    is Either.Left -> {
                        if (isBusyOrLockedError(vacuumResult.value.cause) && writeGate != null) {
                            Files.deleteIfExists(normalizedTarget)
                            writeGate.withPermit(WritePriority.BACKGROUND) {
                                runVacuumInto(normalizedTarget)
                            }
                        } else {
                            vacuumResult
                        }
                    }
                }
            finalVacuum.bind()
            applyOwnerOnlyPermissions(normalizedTarget)

            val verification = verifySnapshot(normalizedTarget).bind()
            if (!verification.quickCheckOk) {
                raise(
                    MiruError.PersistenceError(
                        operation = "sqlite_backup_quick_check",
                        message = "SQLite backup integrity check failed: ${verification.quickCheckMessage}",
                    ),
                )
            }
            SnapshotMetadata(
                uncompressedSizeBytes = verification.uncompressedSizeBytes,
                schemaVersion = verification.schemaVersion,
                quickCheckOk = verification.quickCheckOk,
                quickCheckMessage = verification.quickCheckMessage,
            )
        }

    override suspend fun verifySnapshot(snapshotPath: Path): Either<MiruError, SnapshotVerification> =
        withContext(Dispatchers.IO) {
            val normalized = snapshotPath.toAbsolutePath().normalize()
            Either
                .catch {
                    val sizeBytes = Files.size(normalized)
                    val config =
                        SQLiteConfig().apply {
                            setReadOnly(true)
                            setTempStore(SQLiteConfig.TempStore.FILE)
                            setBusyTimeout(SQLITE_BACKUP_BUSY_TIMEOUT_MS)
                            setCacheSize(SQLITE_BACKUP_CACHE_SIZE_KIB)
                        }
                    val jdbcUrl = "jdbc:sqlite:$normalized"
                    DriverManager.getConnection(jdbcUrl, config.toProperties()).use { conn ->
                        val quickCheckRows = mutableListOf<String>()
                        conn.createStatement().use { stmt ->
                            stmt.executeQuery("PRAGMA quick_check").use { rs ->
                                while (rs.next()) {
                                    quickCheckRows += rs.getString(1).orEmpty()
                                }
                            }
                        }
                        val ok = quickCheckRows.size == 1 && quickCheckRows.first().equals("ok", ignoreCase = true)
                        val message =
                            if (quickCheckRows.isEmpty()) {
                                "PRAGMA quick_check returned no rows"
                            } else {
                                quickCheckRows.joinToString("; ")
                            }
                        val schemaVersion = readFlywaySchemaVersion(conn)
                        SnapshotVerification(
                            quickCheckOk = ok,
                            quickCheckMessage = message,
                            schemaVersion = schemaVersion,
                            uncompressedSizeBytes = sizeBytes,
                        )
                    }
                }.mapLeft { ex ->
                    MiruError.PersistenceError(
                        operation = "sqlite_backup_verify",
                        message = "Failed to verify SQLite snapshot: ${ex.message ?: ex.javaClass.simpleName}",
                        cause = ex,
                    )
                }
        }

    override suspend fun measureDatabaseBytes(): Either<MiruError, Long> =
        withContext(Dispatchers.IO) {
            Either
                .catch {
                    val base = normalizedSqlitePath.toString()
                    val candidates =
                        listOf(
                            normalizedSqlitePath,
                            Path.of("$base-wal"),
                            Path.of("$base-shm"),
                        )
                    candidates.sumOf { file ->
                        if (Files.isRegularFile(file)) Files.size(file) else 0L
                    }
                }.mapLeft { ex ->
                    MiruError.PersistenceError(
                        operation = "sqlite_backup_measure",
                        message = "Failed to measure SQLite database size: ${ex.message ?: ex.javaClass.simpleName}",
                        cause = ex,
                    )
                }
        }

    private suspend fun runVacuumInto(targetPath: Path): Either<MiruError.PersistenceError, Unit> =
        withContext(Dispatchers.IO) {
            Either
                .catch {
                    val config =
                        SQLiteConfig().apply {
                            setTempStore(SQLiteConfig.TempStore.FILE)
                            setBusyTimeout(SQLITE_BACKUP_BUSY_TIMEOUT_MS)
                            setCacheSize(SQLITE_BACKUP_CACHE_SIZE_KIB)
                        }
                    val jdbcUrl = "jdbc:sqlite:$normalizedSqlitePath"
                    DriverManager.getConnection(jdbcUrl, config.toProperties()).use { conn ->
                        conn.prepareStatement("VACUUM INTO ?").use { stmt ->
                            stmt.setString(1, targetPath.toString())
                            stmt.execute()
                        }
                    }
                    Unit
                }.mapLeft { ex ->
                    MiruError.PersistenceError(
                        operation = "sqlite_vacuum_into",
                        message = "Failed to create SQLite snapshot: ${ex.message ?: ex.javaClass.simpleName}",
                        cause = ex,
                    )
                }
        }

    private fun readFlywaySchemaVersion(conn: java.sql.Connection): String? =
        Either
            .catch {
                conn.createStatement().use { stmt ->
                    stmt
                        .executeQuery(
                            "SELECT version FROM flyway_schema_history WHERE success = 1 ORDER BY installed_rank DESC LIMIT 1",
                        ).use { rs ->
                            if (rs.next()) rs.getString(1)?.trim()?.takeIf { it.isNotEmpty() } else null
                        }
                }
            }.getOrNull()

    private fun applyOwnerOnlyPermissions(path: Path) {
        Either
            .catch {
                Files.setPosixFilePermissions(path, OWNER_ONLY_FILE_PERMS)
            }.fold(ifLeft = {}, ifRight = {})
    }

    private fun isBusyOrLockedError(cause: Throwable?): Boolean {
        var current = cause
        while (current != null) {
            val msg = current.message.orEmpty()
            if (
                current is SQLException &&
                (msg.contains("SQLITE_BUSY", ignoreCase = true) || msg.contains("database is locked", ignoreCase = true))
            ) {
                return true
            }
            current = current.cause
        }
        return false
    }
}
