package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.BackupSettingsRecord
import arrow.core.Either

interface BackupSettingsRepository {
    suspend fun get(): Either<MiruError.PersistenceError, BackupSettingsRecord?>

    suspend fun upsert(record: BackupSettingsRecord): Either<MiruError.PersistenceError, BackupSettingsRecord>
}
