package app.hononeko.miru.backup

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.port.DatabaseDialect
import arrow.core.Either
import java.nio.file.Path

data class SnapshotMetadata(
    val uncompressedSizeBytes: Long,
    val schemaVersion: String?,
    val quickCheckOk: Boolean,
    val quickCheckMessage: String,
)

data class SnapshotVerification(
    val quickCheckOk: Boolean,
    val quickCheckMessage: String,
    val schemaVersion: String?,
    val uncompressedSizeBytes: Long,
)

/**
 * Hexagonal port abstracting database-engine-specific hot snapshot creation and verification.
 */
interface DatabaseBackupSnapshotPort {
    val dialect: DatabaseDialect
    val supported: Boolean
    val unsupportedReason: String?

    suspend fun createSnapshot(targetPath: Path): Either<MiruError, SnapshotMetadata>

    suspend fun verifySnapshot(snapshotPath: Path): Either<MiruError, SnapshotVerification>

    suspend fun measureDatabaseBytes(): Either<MiruError, Long>
}

class UnsupportedDatabaseBackupSnapshotPort(
    override val dialect: DatabaseDialect,
    override val unsupportedReason: String,
) : DatabaseBackupSnapshotPort {
    override val supported: Boolean = false

    override suspend fun createSnapshot(targetPath: Path): Either<MiruError, SnapshotMetadata> =
        Either.Left(MiruError.Conflict(unsupportedReason))

    override suspend fun verifySnapshot(snapshotPath: Path): Either<MiruError, SnapshotVerification> =
        Either.Left(MiruError.Conflict(unsupportedReason))

    override suspend fun measureDatabaseBytes(): Either<MiruError, Long> =
        Either.Left(MiruError.Conflict(unsupportedReason))
}
