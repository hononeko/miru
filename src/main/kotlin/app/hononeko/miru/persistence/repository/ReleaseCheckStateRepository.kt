package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.ReleaseCheckStateRecord
import arrow.core.Either

interface ReleaseCheckStateRepository {
    suspend fun get(): Either<MiruError.PersistenceError, ReleaseCheckStateRecord?>

    suspend fun upsert(record: ReleaseCheckStateRecord): Either<MiruError.PersistenceError, ReleaseCheckStateRecord>
}
