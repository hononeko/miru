package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.integration.IntegrationType
import app.hononeko.miru.persistence.model.ExternalIntegrationRecord
import arrow.core.Either

interface ExternalIntegrationRepository {
    suspend fun findAll(): Either<MiruError.PersistenceError, List<ExternalIntegrationRecord>>

    suspend fun findById(id: String): Either<MiruError.PersistenceError, ExternalIntegrationRecord?>

    suspend fun findByType(type: IntegrationType): Either<MiruError.PersistenceError, ExternalIntegrationRecord?>

    suspend fun upsert(record: ExternalIntegrationRecord): Either<MiruError.PersistenceError, ExternalIntegrationRecord>

    suspend fun deleteByType(type: IntegrationType): Either<MiruError.PersistenceError, Boolean>
}
