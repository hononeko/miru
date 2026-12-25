package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.WebhookTargetRecord
import app.hononeko.miru.persistence.port.runAfterTransactionCommit
import arrow.core.Either

/**
 * Serves `webhook_targets` lookups from an in-memory snapshot; the webhook runner reads the enabled targets on every
 * live session event. Every write goes through [delegate] and then drops the snapshot.
 *
 * Each method is spelled out (no `by` delegation) so that a write added to [WebhookTargetRepository] fails to compile
 * here instead of silently skipping invalidation.
 */
class CachingWebhookTargetRepository(
    private val delegate: WebhookTargetRepository,
    isCacheActive: () -> Boolean = { true },
) : WebhookTargetRepository {
    private val snapshot = ReferenceTableSnapshot(isCacheActive) { delegate.findAll() }

    /** Drops the cached target snapshot (e.g. on leadership transitions or server-removal cascade). */
    fun invalidateCache() {
        snapshot.invalidate()
    }

    override suspend fun findAll(): Either<MiruError.PersistenceError, List<WebhookTargetRecord>> = snapshot.rows()

    // findAll and findEnabled share one ORDER BY, so filtering keeps the order findEnabled would return.
    override suspend fun findEnabled(): Either<MiruError.PersistenceError, List<WebhookTargetRecord>> =
        snapshot.rows().map { targets -> targets.filter { it.enabled } }

    override suspend fun findById(id: String): Either<MiruError.PersistenceError, WebhookTargetRecord?> =
        snapshot.rows().map { targets -> targets.firstOrNull { it.id == id } }

    override suspend fun insert(record: WebhookTargetRecord): Either<MiruError.PersistenceError, WebhookTargetRecord> =
        invalidatingAfter { delegate.insert(record) }

    override suspend fun update(record: WebhookTargetRecord): Either<MiruError.PersistenceError, Boolean> =
        invalidatingAfter { delegate.update(record) }

    override suspend fun deleteById(id: String): Either<MiruError.PersistenceError, Boolean> = invalidatingAfter { delegate.deleteById(id) }

    // Defer invalidation until after commit inside a write transaction; invalidate immediately on exception or outside a transaction.
    private suspend fun <T> invalidatingAfter(write: suspend () -> T): T =
        try {
            val result = write()
            runAfterTransactionCommit(snapshot::invalidate)
            result
        } catch (t: Throwable) {
            snapshot.invalidate()
            throw t
        }

    override fun toString(): String = "CachingWebhookTargetRepository($snapshot)"
}
