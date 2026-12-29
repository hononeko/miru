package app.hononeko.miru.service

import app.hononeko.miru.backup.BackupDownloadHandle
import app.hononeko.miru.backup.BackupLocation
import app.hononeko.miru.backup.BackupMetadataSidecar
import app.hononeko.miru.backup.BackupRecord
import app.hononeko.miru.backup.BackupRetentionPolicy
import app.hononeko.miru.backup.BackupTrigger
import app.hononeko.miru.backup.BackupVerificationResult
import app.hononeko.miru.backup.DatabaseBackupSnapshotPort
import app.hononeko.miru.domain.MiruJson
import app.hononeko.miru.domain.error.MiruError
import arrow.core.Either
import arrow.core.raise.either
import arrow.core.raise.ensure
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.PosixFilePermissions
import java.security.DigestInputStream
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale
import java.util.UUID
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

private const val STREAM_BUFFER_SIZE_BYTES = 64 * 1024
private const val DISK_HEADROOM_BYTES = 32L * 1024L * 1024L
private const val UNCOMPRESSED_ESTIMATE_MULTIPLIER = 5L
private const val NANOS_PER_MILLI = 1_000_000L
private const val MILLIS_PER_DAY = 86_400_000L
private const val SHORT_ID_LENGTH = 8
private const val DISK_RETRY_AFTER_SECONDS = 60L
internal const val BACKUP_ARCHIVE_SUFFIX = ".db.gz"
internal const val BACKUP_ENCRYPTED_ARCHIVE_SUFFIX = ".db.gz.enc"
private const val SIDECAR_SUFFIX = ".meta.json"
internal const val BACKUP_TEMP_PREFIX = ".tmp-"

private val BACKUP_ID_REGEX = Regex("^[a-zA-Z0-9._-]+$")
private val UTC_COMPACT_FORMATTER: DateTimeFormatter =
    DateTimeFormatter.ofPattern("yyyyMMdd'T'HHmmss'Z'").withZone(ZoneOffset.UTC)
private val OWNER_ONLY_FILE_PERMS = PosixFilePermissions.fromString("rw-------")

/**
 * Manages local filesystem storage for compressed SQLite backup archives (`.db.gz`) and
 * atomic JSON metadata sidecars (`.meta.json`), including path containment validation,
 * gzip/SHA-256 streaming, integrity verification, and scheduled retention pruning.
 */
@Suppress("TooManyFunctions")
class LocalBackupArchiveStore(
    private val snapshotPort: DatabaseBackupSnapshotPort,
    private val backupDir: Path?,
    private val unsupportedReason: String? = snapshotPort.unsupportedReason,
    private val appVersion: String = "dev",
    private val clock: () -> Long = System::currentTimeMillis,
    private val nanoClock: () -> Long = System::nanoTime,
    private val usableSpaceProvider: (Path) -> Long = { dir -> Files.getFileStore(dir).usableSpace },
    private val idGenerator: () -> String = { UUID.randomUUID().toString().replace("-", "").take(SHORT_ID_LENGTH) },
) {
    private val logger = LoggerFactory.getLogger(LocalBackupArchiveStore::class.java)

    val isSupported: Boolean
        get() = snapshotPort.supported && backupDir != null

    val effectiveUnsupportedReason: String
        get() =
            unsupportedReason
                ?: snapshotPort.unsupportedReason
                ?: "Built-in database backups are not available for this configuration."

    val directory: Path?
        get() = backupDir

    fun requireSupportedDir(): Either<MiruError, Path> =
        either {
            val dir = backupDir
            ensure(isSupported && dir != null) {
                MiruError.Conflict(effectiveUnsupportedReason)
            }
            dir
        }

    fun cleanupOrphanTempFiles(dir: Path) {
        if (!Files.isDirectory(dir)) return
        Either
            .catch {
                Files.list(dir).use { stream ->
                    stream
                        .filter { path ->
                            val name = path.fileName?.toString().orEmpty()
                            name.startsWith(BACKUP_TEMP_PREFIX) && !Files.isSymbolicLink(path) && Files.isRegularFile(path)
                        }.forEach { orphan ->
                            val deleted = Files.deleteIfExists(orphan)
                            if (deleted) {
                                logger.info("Removed orphaned backup temp file '{}'", orphan.fileName)
                            }
                        }
                }
            }.fold(
                ifLeft = { ex ->
                    logger.warn("Failed to sweep orphan backup temp files in '{}': {}", dir, ex.message)
                },
                ifRight = {},
            )
    }

    fun measureStoredInventory(): Pair<Int, Long>? {
        val dir = backupDir ?: return null
        if (!isSupported || !Files.isDirectory(dir)) return null
        return Either
            .catch {
                val canonicalDir = dir.toRealPath()
                var count = 0
                var totalBytes = 0L
                Files.list(dir).use { stream ->
                    stream
                        .filter { path ->
                            val name = path.fileName?.toString().orEmpty()
                            name.endsWith(BACKUP_ARCHIVE_SUFFIX) &&
                                !name.startsWith(BACKUP_TEMP_PREFIX) &&
                                !Files.isSymbolicLink(path) &&
                                Files.isRegularFile(path) &&
                                path.toRealPath().parent == canonicalDir
                        }.forEach { path ->
                            count += 1
                            totalBytes += Files.size(path)
                        }
                }
                count to totalBytes
            }.getOrNull()
    }

    fun readUsableSpace(dir: Path): Either<MiruError, Long> =
        Either
            .catch { usableSpaceProvider(dir) }
            .mapLeft { ex -> ioError("backup_disk_space", ex) }

    fun ensureDiskSpace(
        dir: Path,
        requiredBytes: Long,
    ): Either<MiruError, Unit> =
        either {
            val usable = readUsableSpace(dir).bind()
            ensure(usable >= requiredBytes) {
                MiruError.ServiceUnavailable(
                    message =
                        "Insufficient disk space in backup directory: need at least ${formatBackupBytes(requiredBytes)} free, " +
                            "only ${formatBackupBytes(usable)} available.",
                    retryAfterSeconds = DISK_RETRY_AFTER_SECONDS,
                )
            }
        }

    suspend fun createCompressedBackup(
        dir: Path,
        trigger: BackupTrigger,
        note: String?,
    ): Either<MiruError, BackupRecord> =
        either {
            val sourceBytes = snapshotPort.measureDatabaseBytes().bind()
            val requiredBytes = requiredDiskBytesForBackup(sourceBytes)
            ensureDiskSpace(dir, requiredBytes).bind()

            val createdAtMs = clock()
            val timestampPart = UTC_COMPACT_FORMATTER.format(Instant.ofEpochMilli(createdAtMs))
            val backupId = "miru-backup-$timestampPart-${trigger.wireValue}-${idGenerator()}"
            val filename = "$backupId$BACKUP_ARCHIVE_SUFFIX"

            val tmpDb = dir.resolve("$BACKUP_TEMP_PREFIX$backupId.db")
            val tmpGz = dir.resolve("$BACKUP_TEMP_PREFIX$backupId$BACKUP_ARCHIVE_SUFFIX")
            val tmpMeta = dir.resolve("$BACKUP_TEMP_PREFIX$backupId$SIDECAR_SUFFIX")
            val finalGz = dir.resolve(filename)
            val finalMeta = dir.resolve("$backupId$SIDECAR_SUFFIX")

            var published = false
            try {
                val snapshotMeta = snapshotPort.createSnapshot(tmpDb).bind()
                val compressed = gzipSnapshotFile(tmpDb, tmpGz).bind()
                val sidecar =
                    BackupMetadataSidecar(
                        id = backupId,
                        filename = filename,
                        trigger = trigger,
                        createdAtMs = createdAtMs,
                        compressedSizeBytes = compressed.compressedSizeBytes,
                        uncompressedSizeBytes = snapshotMeta.uncompressedSizeBytes,
                        sha256 = compressed.compressedSha256,
                        uncompressedSha256 = compressed.uncompressedSha256,
                        schemaVersion = snapshotMeta.schemaVersion,
                        appVersion = appVersion,
                        verified = snapshotMeta.quickCheckOk,
                        verifiedAtMs = createdAtMs,
                        note = note,
                    )
                writeTextOwnerOnly(tmpMeta, MiruJson.encodeToString(BackupMetadataSidecar.serializer(), sidecar)).bind()
                atomicMove(tmpGz, finalGz).bind()
                atomicMove(tmpMeta, finalMeta).bind()
                published = true

                sidecar.toBackupRecord()
            } finally {
                deleteQuietly(tmpDb)
                if (!published) {
                    deleteQuietly(tmpGz)
                    deleteQuietly(tmpMeta)
                }
            }
        }

    suspend fun verifyBackup(
        dir: Path,
        id: String,
    ): Either<MiruError, BackupVerificationResult> =
        either {
            val archivePath = resolveArchivePath(dir, id).bind()
            ensure(Files.isRegularFile(archivePath)) {
                MiruError.NotFound(resource = "Backup", id = id)
            }
            val sidecarPath = resolveSidecarPath(dir, id).bind()
            val existingSidecar = readSidecarOrNull(sidecarPath)
            val compressedSize =
                Either
                    .catch { Files.size(archivePath) }
                    .mapLeft { ex -> ioError("backup_stat", ex) }
                    .bind()

            val estimatedUncompressed =
                existingSidecar?.uncompressedSizeBytes
                    ?: (compressedSize.coerceAtLeast(1L) * UNCOMPRESSED_ESTIMATE_MULTIPLIER)
            ensureDiskSpace(dir, estimatedUncompressed).bind()

            val startNanos = nanoClock()
            val tempDb = dir.resolve("${BACKUP_TEMP_PREFIX}verify-${idGenerator()}.db")
            try {
                val (computedSha256, uncompressedSha256) = gunzipToTempFile(archivePath, tempDb).bind()
                val snapshotCheck = snapshotPort.verifySnapshot(tempDb).bind()
                val checksumMatched = existingSidecar?.sha256?.let { it.equals(computedSha256, ignoreCase = true) }
                val valid = (checksumMatched != false) && snapshotCheck.quickCheckOk
                val verifiedAtMs = clock()
                val durationMs = ((nanoClock() - startNanos).coerceAtLeast(0L)) / NANOS_PER_MILLI

                val updatedSidecar =
                    BackupMetadataSidecar(
                        id = id,
                        filename = "$id$BACKUP_ARCHIVE_SUFFIX",
                        trigger = existingSidecar?.trigger ?: BackupTrigger.fromFilenameMarker("$id$BACKUP_ARCHIVE_SUFFIX"),
                        createdAtMs = existingSidecar?.createdAtMs ?: readLastModifiedMs(archivePath, verifiedAtMs),
                        compressedSizeBytes = compressedSize,
                        uncompressedSizeBytes = snapshotCheck.uncompressedSizeBytes,
                        sha256 = existingSidecar?.sha256 ?: computedSha256,
                        uncompressedSha256 = existingSidecar?.uncompressedSha256 ?: uncompressedSha256,
                        schemaVersion = snapshotCheck.schemaVersion ?: existingSidecar?.schemaVersion,
                        appVersion = existingSidecar?.appVersion,
                        verified = valid,
                        verifiedAtMs = verifiedAtMs,
                        note = existingSidecar?.note,
                        encrypted = existingSidecar?.encrypted ?: false,
                        s3Key = existingSidecar?.s3Key,
                        s3Error = existingSidecar?.s3Error,
                    )
                writeSidecarAtomically(dir, id, updatedSidecar).bind()

                BackupVerificationResult(
                    id = id,
                    filename = "$id$BACKUP_ARCHIVE_SUFFIX",
                    valid = valid,
                    checksumMatched = checksumMatched,
                    computedSha256 = computedSha256,
                    uncompressedSha256 = uncompressedSha256,
                    quickCheckOk = snapshotCheck.quickCheckOk,
                    quickCheckMessage = snapshotCheck.quickCheckMessage,
                    schemaVersion = snapshotCheck.schemaVersion ?: existingSidecar?.schemaVersion,
                    verifiedAtMs = verifiedAtMs,
                    durationMs = durationMs,
                )
            } finally {
                deleteQuietly(tempDb)
            }
        }

    suspend fun prepareLocalDownload(
        dir: Path,
        id: String,
    ): Either<MiruError, BackupDownloadHandle.LocalFile> =
        either {
            val archivePath = resolveArchivePath(dir, id).bind()
            val hasLocal = withContext(Dispatchers.IO) { Files.isRegularFile(archivePath) }
            ensure(hasLocal) {
                MiruError.NotFound(resource = "Backup", id = id)
            }
            val sidecarPath = resolveSidecarPath(dir, id).bind()
            val sidecar = withContext(Dispatchers.IO) { readSidecarOrNull(sidecarPath) }
            val sizeBytes =
                withContext(Dispatchers.IO) {
                    Either
                        .catch { Files.size(archivePath) }
                        .mapLeft { ex -> ioError("backup_download_stat", ex) }
                }.bind()
            BackupDownloadHandle.LocalFile(
                id = id,
                filename = "$id$BACKUP_ARCHIVE_SUFFIX",
                path = archivePath,
                sizeBytes = sizeBytes,
                sha256 = sidecar?.sha256,
            )
        }

    suspend fun hasLocalArchive(
        dir: Path,
        id: String,
    ): Either<MiruError, Boolean> =
        either {
            val archivePath = resolveArchivePath(dir, id).bind()
            withContext(Dispatchers.IO) { Files.isRegularFile(archivePath) }
        }

    suspend fun deleteLocalBackup(
        dir: Path,
        id: String,
    ): Either<MiruError, Boolean> =
        either {
            val archivePath = resolveArchivePath(dir, id).bind()
            val sidecarPath = resolveSidecarPath(dir, id).bind()
            withContext(Dispatchers.IO) {
                val hasLocal = Files.isRegularFile(archivePath)
                if (!hasLocal) {
                    return@withContext Either.Right(false)
                }
                Either
                    .catch {
                        Files.deleteIfExists(archivePath)
                        if (!Files.isSymbolicLink(sidecarPath)) {
                            Files.deleteIfExists(sidecarPath)
                        }
                        true
                    }.mapLeft { ex -> ioError("backup_delete", ex) }
            }.bind()
        }

    suspend fun deleteBackupBestEffort(
        dir: Path,
        id: String,
    ): Boolean =
        withContext(Dispatchers.IO) {
            val archivePath = resolveArchivePath(dir, id).getOrNull() ?: return@withContext false
            val sidecarPath = resolveSidecarPath(dir, id).getOrNull()
            Either
                .catch {
                    val deleted = Files.deleteIfExists(archivePath)
                    if (sidecarPath != null && !Files.isSymbolicLink(sidecarPath)) {
                        Files.deleteIfExists(sidecarPath)
                    }
                    deleted
                }.onLeft { ex ->
                    logger.warn("Failed to prune old scheduled backup '{}': {}", id, ex.message)
                }.getOrNull() == true
        }

    suspend fun listBackups(dir: Path): Either<MiruError, List<BackupRecord>> =
        withContext(Dispatchers.IO) {
            Either
                .catch {
                    if (!Files.isDirectory(dir)) {
                        return@catch emptyList()
                    }
                    val canonicalDir = dir.toRealPath()
                    Files.list(dir).use { stream ->
                        stream
                            .filter { path ->
                                val name = path.fileName?.toString().orEmpty()
                                name.endsWith(BACKUP_ARCHIVE_SUFFIX) &&
                                    !name.startsWith(BACKUP_TEMP_PREFIX) &&
                                    !Files.isSymbolicLink(path) &&
                                    Files.isRegularFile(path) &&
                                    path.toRealPath().parent == canonicalDir
                            }.map { archivePath ->
                                hydrateBackupRecord(dir, archivePath)
                            }.toList()
                            .filterNotNull()
                            .sortedWith(compareByDescending<BackupRecord> { it.createdAtMs }.thenByDescending { it.id })
                    }
                }.mapLeft { ex -> ioError("backup_list", ex) }
        }

    suspend fun pruneScheduledBackups(
        dir: Path,
        nowMs: Long,
        policy: BackupRetentionPolicy,
    ): Int {
        if (policy.retentionCount <= 0 && policy.retentionDays <= 0) return 0
        val backups = listBackups(dir).getOrNull() ?: return 0
        val scheduledNewestFirst = backups.filter { it.trigger == BackupTrigger.SCHEDULED }
        if (scheduledNewestFirst.size <= 1) return 0

        val maxAgeMs =
            if (policy.retentionDays > 0) {
                policy.retentionDays.toLong() * MILLIS_PER_DAY
            } else {
                null
            }

        var pruned = 0
        // Index 0 is ALWAYS preserved as the safety floor (newest successful scheduled backup).
        for (idx in 1 until scheduledNewestFirst.size) {
            val candidate = scheduledNewestFirst[idx]
            val exceedsCount = policy.retentionCount > 0 && idx >= policy.retentionCount
            val exceedsAge = maxAgeMs != null && (nowMs - candidate.createdAtMs) > maxAgeMs
            if (!exceedsCount && !exceedsAge) continue

            if (deleteBackupBestEffort(dir, candidate.id)) {
                pruned++
            }
        }
        return pruned
    }

    fun hydrateBackupRecord(
        dir: Path,
        archivePath: Path,
    ): BackupRecord? {
        val filename = archivePath.fileName?.toString() ?: return null
        val id = filename.removeSuffix(BACKUP_ARCHIVE_SUFFIX)
        if (!isValidBackupId(id)) return null
        val compressedSize = Either.catch { Files.size(archivePath) }.getOrNull() ?: return null
        val fallbackCreatedMs = readLastModifiedMs(archivePath, clock())
        val sidecarPath = dir.resolve("$id$SIDECAR_SUFFIX")
        val sidecar = if (!Files.isSymbolicLink(sidecarPath)) readSidecarOrNull(sidecarPath) else null
        return if (sidecar != null) {
            sidecar.toBackupRecord().copy(
                id = id,
                filename = filename,
                compressedSizeBytes = compressedSize,
            )
        } else {
            BackupRecord(
                id = id,
                filename = filename,
                trigger = BackupTrigger.fromFilenameMarker(filename),
                createdAtMs = fallbackCreatedMs,
                compressedSizeBytes = compressedSize,
                verified = false,
            )
        }
    }

    suspend fun readSidecarForIdOrNull(
        dir: Path,
        id: String,
    ): BackupMetadataSidecar? {
        val sidecarPath = resolveSidecarPath(dir, id).getOrNull() ?: return null
        return withContext(Dispatchers.IO) { readSidecarOrNull(sidecarPath) }
    }

    fun readSidecarOrNull(sidecarPath: Path): BackupMetadataSidecar? {
        if (!Files.isRegularFile(sidecarPath) || Files.isSymbolicLink(sidecarPath)) return null
        return Either
            .catch {
                val raw = Files.readString(sidecarPath, StandardCharsets.UTF_8)
                MiruJson.decodeFromString(BackupMetadataSidecar.serializer(), raw)
            }.onLeft { ex ->
                logger.warn("Ignoring malformed backup sidecar '{}': {}", sidecarPath.fileName, ex.message)
            }.getOrNull()
    }

    suspend fun writeSidecarAtomically(
        dir: Path,
        id: String,
        sidecar: BackupMetadataSidecar,
    ): Either<MiruError, Unit> =
        either {
            val tmpMeta = dir.resolve("${BACKUP_TEMP_PREFIX}meta-${idGenerator()}$SIDECAR_SUFFIX")
            val finalMeta = dir.resolve("$id$SIDECAR_SUFFIX")
            try {
                writeTextOwnerOnly(tmpMeta, MiruJson.encodeToString(BackupMetadataSidecar.serializer(), sidecar)).bind()
                atomicMove(tmpMeta, finalMeta).bind()
            } finally {
                deleteQuietly(tmpMeta)
            }
        }

    suspend fun recordS3ErrorOnSidecar(
        dir: Path,
        record: BackupRecord,
        sanitizedError: String,
    ): BackupRecord {
        val updatedSidecar =
            BackupMetadataSidecar(
                id = record.id,
                filename = record.filename,
                trigger = record.trigger,
                createdAtMs = record.createdAtMs,
                compressedSizeBytes = record.compressedSizeBytes,
                uncompressedSizeBytes = record.uncompressedSizeBytes,
                sha256 = record.sha256,
                uncompressedSha256 = record.uncompressedSha256,
                schemaVersion = record.schemaVersion,
                appVersion = record.appVersion,
                verified = record.verified,
                verifiedAtMs = record.verifiedAtMs,
                note = record.note,
                encrypted = record.encrypted,
                s3Key = record.s3Key,
                s3Error = sanitizedError,
            )
        writeSidecarAtomically(dir, record.id, updatedSidecar).fold(
            ifLeft = { err ->
                logger.warn("Failed to record S3 error on local sidecar for '{}': {}", record.id, err.message)
            },
            ifRight = {},
        )
        return record.copy(s3Error = sanitizedError)
    }

    suspend fun clearS3KeyFromSidecar(
        dir: Path,
        id: String,
    ) {
        val existing = readSidecarForIdOrNull(dir, id) ?: return
        writeSidecarAtomically(
            dir,
            id,
            existing.copy(s3Key = null, encrypted = false, s3Error = null),
        ).fold(ifLeft = {}, ifRight = {})
    }

    fun resolveArchivePath(
        dir: Path,
        id: String,
    ): Either<MiruError, Path> = resolveContainedPath(dir, id, BACKUP_ARCHIVE_SUFFIX)

    fun resolveSidecarPath(
        dir: Path,
        id: String,
    ): Either<MiruError, Path> = resolveContainedPath(dir, id, SIDECAR_SUFFIX)

    internal fun nextTempId(): String = idGenerator()

    internal fun deleteQuietly(path: Path) {
        Either
            .catch {
                Files.deleteIfExists(path)
            }.fold(ifLeft = {}, ifRight = {})
    }

    private suspend fun gzipSnapshotFile(
        sourceDb: Path,
        targetGz: Path,
    ): Either<MiruError, CompressedArtifactStats> =
        withContext(Dispatchers.IO) {
            Either
                .catch {
                    val uncompressedDigest = MessageDigest.getInstance("SHA-256")
                    val compressedDigest = MessageDigest.getInstance("SHA-256")
                    val buffer = ByteArray(STREAM_BUFFER_SIZE_BYTES)

                    Files.newInputStream(sourceDb, StandardOpenOption.READ).use { rawIn ->
                        DigestInputStream(BufferedInputStream(rawIn, STREAM_BUFFER_SIZE_BYTES), uncompressedDigest).use { digIn ->
                            Files
                                .newOutputStream(
                                    targetGz,
                                    StandardOpenOption.CREATE_NEW,
                                    StandardOpenOption.WRITE,
                                ).use { rawOut ->
                                    DigestOutputStream(
                                        BufferedOutputStream(rawOut, STREAM_BUFFER_SIZE_BYTES),
                                        compressedDigest,
                                    ).use { digOut ->
                                        GZIPOutputStream(digOut, STREAM_BUFFER_SIZE_BYTES).use { gzOut ->
                                            while (true) {
                                                currentCoroutineContext().ensureActive()
                                                val read = digIn.read(buffer)
                                                if (read < 0) break
                                                gzOut.write(buffer, 0, read)
                                            }
                                            gzOut.finish()
                                        }
                                        digOut.flush()
                                    }
                                }
                        }
                    }
                    applyOwnerOnlyPermissions(targetGz)
                    CompressedArtifactStats(
                        compressedSizeBytes = Files.size(targetGz),
                        compressedSha256 = compressedDigest.digest().toHexString(),
                        uncompressedSha256 = uncompressedDigest.digest().toHexString(),
                    )
                }.mapLeft { ex -> ioError("backup_compress", ex) }
        }

    private suspend fun gunzipToTempFile(
        archivePath: Path,
        targetDb: Path,
    ): Either<MiruError, Pair<String, String>> =
        withContext(Dispatchers.IO) {
            Either
                .catch {
                    val compressedDigest = MessageDigest.getInstance("SHA-256")
                    val uncompressedDigest = MessageDigest.getInstance("SHA-256")
                    val buffer = ByteArray(STREAM_BUFFER_SIZE_BYTES)

                    Files.newInputStream(archivePath, StandardOpenOption.READ).use { rawIn ->
                        DigestInputStream(BufferedInputStream(rawIn, STREAM_BUFFER_SIZE_BYTES), compressedDigest).use { compIn ->
                            GZIPInputStream(NonClosingInputStream(compIn), STREAM_BUFFER_SIZE_BYTES).use { gzIn ->
                                Files
                                    .newOutputStream(
                                        targetDb,
                                        StandardOpenOption.CREATE_NEW,
                                        StandardOpenOption.WRITE,
                                    ).use { rawOut ->
                                        DigestOutputStream(
                                            BufferedOutputStream(rawOut, STREAM_BUFFER_SIZE_BYTES),
                                            uncompressedDigest,
                                        ).use { uncompOut ->
                                            while (true) {
                                                currentCoroutineContext().ensureActive()
                                                val read = gzIn.read(buffer)
                                                if (read < 0) break
                                                uncompOut.write(buffer, 0, read)
                                            }
                                            uncompOut.flush()
                                        }
                                    }
                            }
                            // Drain any trailing bytes so compressedDigest covers the entire file.
                            while (compIn.read(buffer) >= 0) {
                                currentCoroutineContext().ensureActive()
                            }
                        }
                    }
                    applyOwnerOnlyPermissions(targetDb)
                    compressedDigest.digest().toHexString() to uncompressedDigest.digest().toHexString()
                }.mapLeft { ex ->
                    MiruError.ValidationError(
                        message = "Backup archive could not be decompressed: ${ex.message ?: ex.javaClass.simpleName}",
                    )
                }
        }

    private suspend fun writeTextOwnerOnly(
        path: Path,
        content: String,
    ): Either<MiruError, Unit> =
        withContext(Dispatchers.IO) {
            Either
                .catch {
                    Files.writeString(
                        path,
                        content,
                        StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE,
                        StandardOpenOption.TRUNCATE_EXISTING,
                        StandardOpenOption.WRITE,
                    )
                    applyOwnerOnlyPermissions(path)
                    Unit
                }.mapLeft { ex -> ioError("backup_write_metadata", ex) }
        }

    private suspend fun atomicMove(
        source: Path,
        target: Path,
    ): Either<MiruError, Unit> =
        withContext(Dispatchers.IO) {
            Either
                .catch {
                    try {
                        Files.move(source, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                    } catch (_: AtomicMoveNotSupportedException) {
                        Files.move(source, target, StandardCopyOption.REPLACE_EXISTING)
                    }
                    Unit
                }.mapLeft { ex -> ioError("backup_publish", ex) }
        }

    private fun resolveContainedPath(
        dir: Path,
        id: String,
        suffix: String,
    ): Either<MiruError, Path> =
        either {
            ensure(isValidBackupId(id)) {
                MiruError.ValidationError(
                    message = "Invalid backup ID",
                    fieldErrors = mapOf("id" to "must match ^[a-zA-Z0-9._-]+$ without leading dots or path traversal"),
                )
            }
            val normalizedDir = dir.toAbsolutePath().normalize()
            val candidate = normalizedDir.resolve("$id$suffix").normalize()
            ensure(candidate.parent == normalizedDir) {
                MiruError.ValidationError(
                    message = "Invalid backup ID",
                    fieldErrors = mapOf("id" to "resolves outside backup directory"),
                )
            }
            ensure(!Files.isSymbolicLink(candidate)) {
                MiruError.ValidationError(
                    message = "Refusing to access symbolic link inside backup directory",
                    fieldErrors = mapOf("id" to "symbolic links are not permitted"),
                )
            }
            if (Files.exists(candidate)) {
                val realDir =
                    Either
                        .catch { normalizedDir.toRealPath() }
                        .mapLeft { ex -> ioError("backup_realpath_dir", ex) }
                        .bind()
                val realCandidate =
                    Either
                        .catch { candidate.toRealPath() }
                        .mapLeft { ex -> ioError("backup_realpath", ex) }
                        .bind()
                ensure(realCandidate.parent == realDir) {
                    MiruError.ValidationError(
                        message = "Backup path resolves outside canonical backup directory",
                        fieldErrors = mapOf("id" to "resolves outside backup directory"),
                    )
                }
            }
            candidate
        }

    private fun applyOwnerOnlyPermissions(path: Path) {
        Either
            .catch {
                Files.setPosixFilePermissions(path, OWNER_ONLY_FILE_PERMS)
            }.fold(ifLeft = {}, ifRight = {})
    }

    private fun readLastModifiedMs(
        path: Path,
        fallbackMs: Long,
    ): Long = Either.catch { Files.getLastModifiedTime(path).toMillis() }.getOrNull() ?: fallbackMs

    private fun ioError(
        operation: String,
        ex: Throwable,
    ): MiruError.PersistenceError =
        MiruError.PersistenceError(
            operation = operation,
            message = "Backup filesystem operation failed: ${ex.message ?: ex.javaClass.simpleName}",
            cause = ex,
        )

    private data class CompressedArtifactStats(
        val compressedSizeBytes: Long,
        val compressedSha256: String,
        val uncompressedSha256: String,
    )

    companion object {
        fun requiredDiskBytesForBackup(sourceBytes: Long): Long =
            ((sourceBytes.coerceAtLeast(0L) * 3L) / 2L) + DISK_HEADROOM_BYTES

        fun isValidBackupId(id: String): Boolean =
            id.isNotEmpty() &&
                !id.startsWith('.') &&
                !id.contains("..") &&
                BACKUP_ID_REGEX.matches(id)
    }
}

internal fun BackupMetadataSidecar.toBackupRecord(): BackupRecord =
    BackupRecord(
        id = id,
        filename = filename,
        trigger = trigger,
        createdAtMs = createdAtMs,
        compressedSizeBytes = compressedSizeBytes,
        uncompressedSizeBytes = uncompressedSizeBytes,
        sha256 = sha256,
        uncompressedSha256 = uncompressedSha256,
        schemaVersion = schemaVersion,
        appVersion = appVersion,
        verified = verified,
        verifiedAtMs = verifiedAtMs,
        note = note,
        location = if (!s3Key.isNullOrBlank()) BackupLocation.BOTH else BackupLocation.LOCAL,
        encrypted = encrypted,
        s3Key = s3Key,
        s3Error = s3Error,
    )

private class NonClosingInputStream(
    delegate: InputStream,
) : FilterInputStream(delegate) {
    override fun close() = Unit
}

private fun ByteArray.toHexString(): String = joinToString(separator = "") { byte -> String.format(Locale.US, "%02x", byte) }

internal fun formatBackupBytes(bytes: Long): String {
    val mib = bytes.toDouble() / (1024.0 * 1024.0)
    return if (mib >= 1024.0) {
        String.format(Locale.US, "%.1f GiB", mib / 1024.0)
    } else {
        String.format(Locale.US, "%.1f MiB", mib)
    }
}
