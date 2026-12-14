package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.BackupS3ConfigRecord
import arrow.core.Either

interface BackupS3ConfigRepository {
    suspend fun get(): Either<MiruError.PersistenceError, BackupS3ConfigRecord?>

    suspend fun upsert(record: BackupS3ConfigRecord): Either<MiruError.PersistenceError, BackupS3ConfigRecord>

    suspend fun delete(): Either<MiruError.PersistenceError, Boolean>
}
