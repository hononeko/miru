package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.WebhookDeliveryFilter
import app.hononeko.miru.persistence.model.WebhookDeliveryPage
import app.hononeko.miru.persistence.model.WebhookDeliveryRecord
import app.hononeko.miru.persistence.model.WebhookTargetRecord
import arrow.core.Either

interface WebhookTargetRepository {
    suspend fun findAll(): Either<MiruError.PersistenceError, List<WebhookTargetRecord>>

    suspend fun findEnabled(): Either<MiruError.PersistenceError, List<WebhookTargetRecord>>

    suspend fun findById(id: String): Either<MiruError.PersistenceError, WebhookTargetRecord?>

    suspend fun insert(record: WebhookTargetRecord): Either<MiruError.PersistenceError, WebhookTargetRecord>

    suspend fun update(record: WebhookTargetRecord): Either<MiruError.PersistenceError, Boolean>

    suspend fun deleteById(id: String): Either<MiruError.PersistenceError, Boolean>
}

interface WebhookDeliveryRepository {
    suspend fun insert(record: WebhookDeliveryRecord): Either<MiruError.PersistenceError, WebhookDeliveryRecord>

    suspend fun update(record: WebhookDeliveryRecord): Either<MiruError.PersistenceError, Boolean>

    suspend fun query(
        filter: WebhookDeliveryFilter = WebhookDeliveryFilter(),
    ): Either<MiruError.PersistenceError, WebhookDeliveryPage>

    suspend fun pruneOldest(maxRows: Int): Either<MiruError.PersistenceError, Int>
}
