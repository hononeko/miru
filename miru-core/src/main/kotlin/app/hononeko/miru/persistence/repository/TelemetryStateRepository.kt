package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.TelemetryStateRecord
import arrow.core.Either

interface TelemetryStateRepository {
    suspend fun get(): Either<MiruError.PersistenceError, TelemetryStateRecord?>

    suspend fun getOrCreate(
        installationId: String,
        nowMs: Long,
    ): Either<MiruError.PersistenceError, TelemetryStateRecord>

    suspend fun recordSent(
        version: String,
        sentAtMs: Long,
    ): Either<MiruError.PersistenceError, TelemetryStateRecord?>
}
