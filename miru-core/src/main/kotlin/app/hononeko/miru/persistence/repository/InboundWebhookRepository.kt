package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.InboundWebhookEndpointRecord
import app.hononeko.miru.persistence.model.InboundWebhookReceiptFilter
import app.hononeko.miru.persistence.model.InboundWebhookReceiptPage
import app.hononeko.miru.persistence.model.InboundWebhookReceiptRecord
import arrow.core.Either

/** Persistence port for provider-agnostic inbound webhook receiver endpoints (`inbound_webhook_endpoints`). */
interface InboundWebhookRepository {
    suspend fun findAll(): Either<MiruError.PersistenceError, List<InboundWebhookEndpointRecord>>

    suspend fun findById(id: String): Either<MiruError.PersistenceError, InboundWebhookEndpointRecord?>

    suspend fun findBySource(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError.PersistenceError, List<InboundWebhookEndpointRecord>>

    suspend fun insert(
        record: InboundWebhookEndpointRecord,
    ): Either<MiruError.PersistenceError, InboundWebhookEndpointRecord>

    suspend fun update(record: InboundWebhookEndpointRecord): Either<MiruError.PersistenceError, Boolean>

    /** Atomically updates both endpoint metadata and secret material in a single database write. */
    suspend fun updateWithSecret(
        record: InboundWebhookEndpointRecord,
    ): Either<MiruError.PersistenceError, InboundWebhookEndpointRecord?>

    /** Atomically replaces stored secret material on an existing endpoint and returns the updated record. */
    suspend fun rotateSecret(
        id: String,
        secretHash: String?,
        encryptedSecret: String?,
        secretPrefix: String,
        updatedAtMs: Long,
    ): Either<MiruError.PersistenceError, InboundWebhookEndpointRecord?>

    /** Unconditionally records receipt telemetry (used for `TestPing` so admin test actions appear immediately). */
    suspend fun recordReceiptUnconditional(
        id: String,
        receivedAtMs: Long,
        eventLabel: String?,
    ): Either<MiruError.PersistenceError, Boolean>

    /**
     * Conditionally records receipt telemetry only when [receivedAtMs] strictly advances
     * `last_received_at_ms` (prevents multi-replica clock-skew regression).
     */
    suspend fun recordReceiptMonotonic(
        id: String,
        receivedAtMs: Long,
        eventLabel: String?,
    ): Either<MiruError.PersistenceError, Boolean>

    /** Inserts an inbound receipt log row and prunes oldest rows beyond [maxRetainedRows]. */
    suspend fun insertReceipt(
        record: InboundWebhookReceiptRecord,
        maxRetainedRows: Int = InboundWebhookReceiptRecord.DEFAULT_MAX_RETAINED_ROWS,
    ): Either<MiruError.PersistenceError, Int>

    /** Queries paginated inbound webhook receipt history ordered newest-first. */
    suspend fun queryReceipts(
        filter: InboundWebhookReceiptFilter,
    ): Either<MiruError.PersistenceError, InboundWebhookReceiptPage>

    suspend fun deleteById(id: String): Either<MiruError.PersistenceError, Boolean>

    suspend fun deleteBySource(
        sourceType: String,
        sourceInstanceId: String,
    ): Either<MiruError.PersistenceError, Int>
}
