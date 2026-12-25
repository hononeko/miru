package app.hononeko.miru.config

import arrow.core.Either
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions

private val stagingDirLogger = LoggerFactory.getLogger("app.hononeko.miru.config.TautulliImportStaging")
private val artworkCacheDirLogger = LoggerFactory.getLogger("app.hononeko.miru.config.ArtworkDiskCacheDir")
private val backupDirLogger = LoggerFactory.getLogger("app.hononeko.miru.config.BackupDir")

private const val TMPFS_FILESYSTEM_TYPE = "tmpfs"
private val OWNER_ONLY_DIR_ATTR = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------"))
private val OWNER_ONLY_FILE_ATTR = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))

/**
 * Resolves the staging directory for chunked Tautulli database uploads.
 *
 * Explicit `TAUTULLI_IMPORT_TMP_DIR` wins; otherwise file-backed SQLite deployments stage under
 * `<sqliteParent>/.miru-import-tmp` (typically the persistent `/data` PVC rather than Kubernetes's
 * 512 MiB `/tmp` emptyDir), falling back to `<java.io.tmpdir>/miru-import-tmp` if unavailable or
 * when running against PostgreSQL or an in-memory SQLite database.
 */
fun resolveTautulliImportStagingDir(config: AppConfig): Path {
    val configured = config.tautulliImport.tmpDir?.trim()?.takeIf { it.isNotEmpty() }
    if (configured != null) {
        return Path.of(configured)
    }

    val fallback = Path.of(System.getProperty("java.io.tmpdir")).resolve("miru-import-tmp")
    val sqliteDb = config.database as? DatabaseConfig.Sqlite ?: return fallback
    val trimmedPath = sqliteDb.path.trim()
    if (DatabaseConfig.Sqlite.isInMemoryPath(trimmedPath) || trimmedPath.lowercase().startsWith("file:")) {
        return fallback
    }

    val parent = Path.of(trimmedPath).toAbsolutePath().normalize().parent ?: return fallback
    val candidate = parent.resolve(".miru-import-tmp")
    return Either
        .catch {
            Files.createDirectories(candidate)
            check(Files.isDirectory(candidate) && Files.isWritable(candidate)) {
                "Staging directory is not writable: $candidate"
            }
            val probe = Files.createTempFile(candidate, ".write-probe-", ".tmp")
            Files.deleteIfExists(probe)
            candidate
        }.fold(
            ifLeft = { ex ->
                stagingDirLogger.warn(
                    "Unable to use SQLite staging directory '{}', falling back to '{}': {}",
                    candidate,
                    fallback,
                    ex.message ?: ex::class.simpleName,
                )
                fallback
            },
            ifRight = { it },
        )
}

/**
 * Resolves the directory used for Miru's L2 bounded disk artwork cache.
 *
 * Returns `null` when `ARTWORK_CACHE_DISK_MAX_MB == 0` or when no writable non-`tmpfs` directory
 * can be found (preventing unreclaimable `shmem` cgroup OOMs on Docker Compose PostgreSQL setups
 * with `read_only: true` and `tmpfs: /tmp`, and avoiding shared system temp directories).
 */
fun resolveArtworkDiskCacheDir(
    config: AppConfig,
    fileStoreTypeResolver: (Path) -> String? = ::defaultFileStoreType,
    defaultDataDir: Path = Path.of("/data"),
): Path? {
    if (config.artworkCache.diskMaxMegabytes <= 0) {
        return null
    }

    val explicit = config.artworkCache.diskDir?.trim()?.takeIf { it.isNotEmpty() }
    if (explicit != null) {
        val explicitPath = Path.of(explicit).toAbsolutePath().normalize()
        if (isTmpfsMount(explicitPath, fileStoreTypeResolver)) {
            artworkCacheDirLogger.warn(
                "ARTWORK_CACHE_DISK_DIR '{}' is mounted on tmpfs (RAM-backed shmem); " +
                    "cached artwork will count toward container memory limits",
                explicitPath,
            )
        }
        return explicitPath
    }

    val sqliteDb = config.database as? DatabaseConfig.Sqlite
    if (sqliteDb != null) {
        val trimmed = sqliteDb.path.trim()
        if (!DatabaseConfig.Sqlite.isInMemoryPath(trimmed) && !trimmed.lowercase().startsWith("file:")) {
            val parent = Path.of(trimmed).toAbsolutePath().normalize().parent
            if (parent != null) {
                val sqliteCacheDir = parent.resolve("cache").resolve("artwork")
                if (canUseNonTmpfsCacheDir(sqliteCacheDir, fileStoreTypeResolver)) {
                    return sqliteCacheDir
                }
            }
        }
    }

    // PostgreSQL (or in-memory SQLite): prefer K8s disk-backed /data emptyDir so /tmp stays free
    // for Tautulli DB staging; never auto-default to tmpfs or the shared system temp directory.
    val defaultDataCandidate = defaultDataDir.toAbsolutePath().normalize().resolve("cache").resolve("artwork")
    if (canUseNonTmpfsCacheDir(defaultDataCandidate, fileStoreTypeResolver)) {
        return defaultDataCandidate
    }

    artworkCacheDirLogger.info(
        "Artwork disk cache disabled: no writable non-tmpfs directory found (set ARTWORK_CACHE_DISK_DIR to enable)",
    )
    return null
}

sealed interface BackupDirResolution {
    data class Available(
        val directory: Path,
        val sqlitePath: Path,
    ) : BackupDirResolution

    data class Unsupported(
        val dialect: String,
        val reason: String,
    ) : BackupDirResolution

    data class Unavailable(
        val dialect: String,
        val reason: String,
    ) : BackupDirResolution
}

/**
 * Resolves and validates the local storage directory for SQLite hot backups.
 *
 * Returns [BackupDirResolution.Unsupported] on PostgreSQL and in-memory / URI SQLite databases.
 * On file-backed SQLite, defaults to `<sqliteParent>/backups` (overridable via `BACKUP_DIR`),
 * enforces the non-`tmpfs` safeguard (preventing container `shmem` cgroup OOM kills on
 * `read_only: true` deployments), creates the directory with POSIX `0700`, and probes writability
 * with POSIX `0600`.
 */
fun resolveBackupDir(
    config: AppConfig,
    fileStoreTypeResolver: (Path) -> String? = ::defaultFileStoreType,
): BackupDirResolution {
    val sqliteDb =
        config.database as? DatabaseConfig.Sqlite
            ?: return BackupDirResolution.Unsupported(
                dialect = "postgres",
                reason =
                    "Built-in backups are only available for file-backed SQLite databases. " +
                        "For PostgreSQL, use pg_dump --format=custom, CloudNativePG Backup/ScheduledBackup, " +
                        "or managed database snapshots.",
            )

    val trimmedSqlitePath = sqliteDb.path.trim()
    if (DatabaseConfig.Sqlite.isInMemoryPath(trimmedSqlitePath) || trimmedSqlitePath.lowercase().startsWith("file:")) {
        return BackupDirResolution.Unsupported(
            dialect = "sqlite",
            reason = "Built-in backups require a file-backed SQLite database path (in-memory and URI databases are not supported).",
        )
    }

    val sqlitePath = Path.of(trimmedSqlitePath).toAbsolutePath().normalize()
    val explicit = config.backup.dir?.trim()?.takeIf { it.isNotEmpty() }
    val candidate =
        if (explicit != null) {
            Path.of(explicit).toAbsolutePath().normalize()
        } else {
            val parent =
                sqlitePath.parent
                    ?: return BackupDirResolution.Unavailable(
                        dialect = "sqlite",
                        reason = "Unable to resolve parent directory for SQLite database path.",
                    )
            parent.resolve("backups")
        }

    if (isTmpfsMount(candidate, fileStoreTypeResolver)) {
        val reason =
            "Backup directory '$candidate' is mounted on tmpfs (RAM-backed shmem). " +
                "Configure BACKUP_DIR on persistent disk storage to avoid container OOM kills and backup loss."
        backupDirLogger.warn(reason)
        return BackupDirResolution.Unavailable(dialect = "sqlite", reason = reason)
    }

    return probeWritableBackupDir(candidate, sqlitePath, fileStoreTypeResolver)
}

private fun probeWritableBackupDir(
    candidate: Path,
    sqlitePath: Path,
    fileStoreTypeResolver: (Path) -> String?,
): BackupDirResolution =
    Either
        .catch {
            createOwnerOnlyDirectories(candidate)
            if (!Files.isDirectory(candidate) || !Files.isWritable(candidate)) {
                return BackupDirResolution.Unavailable(
                    dialect = "sqlite",
                    reason = "Backup directory '$candidate' is not writable.",
                )
            }
            if (isTmpfsMount(candidate, fileStoreTypeResolver)) {
                return BackupDirResolution.Unavailable(
                    dialect = "sqlite",
                    reason =
                        "Backup directory '$candidate' is mounted on tmpfs (RAM-backed shmem). " +
                            "Configure BACKUP_DIR on persistent disk storage.",
                )
            }
            val probe = createOwnerOnlyTempProbe(candidate)
            Files.deleteIfExists(probe)
            BackupDirResolution.Available(directory = candidate, sqlitePath = sqlitePath)
        }.fold(
            ifLeft = { ex ->
                val detail = ex.message ?: ex::class.simpleName ?: "unexpected error"
                backupDirLogger.warn("Backup directory '{}' is unavailable: {}", candidate, detail)
                BackupDirResolution.Unavailable(
                    dialect = "sqlite",
                    reason = "Backup directory '$candidate' is not writable: $detail",
                )
            },
            ifRight = { it },
        )

private fun defaultFileStoreType(path: Path): String? =
    try {
        val probe = nearestExistingAncestor(path) ?: return null
        Files.getFileStore(probe).type()
    } catch (_: Exception) {
        null
    }

private fun nearestExistingAncestor(path: Path): Path? {
    var current: Path? = path.toAbsolutePath().normalize()
    while (current != null && !Files.exists(current)) {
        current = current.parent
    }
    return current
}

private fun isTmpfsMount(
    path: Path,
    fileStoreTypeResolver: (Path) -> String?,
): Boolean = fileStoreTypeResolver(path)?.equals(TMPFS_FILESYSTEM_TYPE, ignoreCase = true) == true

private fun canUseNonTmpfsCacheDir(
    candidate: Path,
    fileStoreTypeResolver: (Path) -> String?,
): Boolean {
    if (isTmpfsMount(candidate, fileStoreTypeResolver)) {
        return false
    }
    return try {
        createOwnerOnlyDirectories(candidate)
        if (!Files.isDirectory(candidate) || !Files.isWritable(candidate)) {
            return false
        }
        if (isTmpfsMount(candidate, fileStoreTypeResolver)) {
            return false
        }
        val probe = createOwnerOnlyTempProbe(candidate)
        Files.deleteIfExists(probe)
        true
    } catch (_: Exception) {
        false
    }
}

private fun createOwnerOnlyDirectories(candidate: Path) {
    try {
        Files.createDirectories(candidate, OWNER_ONLY_DIR_ATTR)
    } catch (_: UnsupportedOperationException) {
        Files.createDirectories(candidate)
    }
}

private fun createOwnerOnlyTempProbe(candidate: Path): Path =
    try {
        Files.createTempFile(candidate, ".write-probe-", ".tmp", OWNER_ONLY_FILE_ATTR)
    } catch (_: UnsupportedOperationException) {
        Files.createTempFile(candidate, ".write-probe-", ".tmp")
    }
