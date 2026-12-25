package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.WebhookDeliveryFilter
import app.hononeko.miru.persistence.model.WebhookDeliveryPage
import app.hononeko.miru.persistence.model.WebhookDeliveryRecord
import app.hononeko.miru.persistence.model.WebhookTargetRecord
import arrow.core.Either
import arrow.core.raise.either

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

    /**
     * Persists a terminal webhook delivery row (updating when [alreadyInserted] is true, otherwise
     * inserting) and prunes rows beyond [maxRetainedRows] in a single write transaction when supported.
     */
    suspend fun recordFinalDelivery(
        record: WebhookDeliveryRecord,
        alreadyInserted: Boolean,
        maxRetainedRows: Int,
    ): Either<MiruError.PersistenceError, Int> =
        either {
            if (alreadyInserted) {
                update(record).map {}.bind()
            } else {
                insert(record).map {}.bind()
            }
            pruneOldest(maxRetainedRows).bind()
        }
}
