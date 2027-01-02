package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.integration.IntegrationType
import app.hononeko.miru.persistence.model.ExternalIntegrationRecord
import arrow.core.Either

/**
 * Serves `external_integrations` lookups from an in-memory snapshot; request/issue source discovery
 * and Seerr credential resolution read this tiny (0-1 row) table frequently. Every write goes
 * through [delegate] and then drops the snapshot.
 */
class CachingExternalIntegrationRepository(
    private val delegate: ExternalIntegrationRepository,
    isCacheActive: () -> Boolean = { true },
) : ExternalIntegrationRepository,
    ReferenceSnapshotMetadata {
    private val snapshot = ReferenceTableSnapshot(isCacheActive) { delegate.findAll() }

    override fun snapshotGeneration(): Long = snapshot.generation()

    override fun isCachingEnabled(): Boolean = snapshot.isCachingEnabled()

    fun invalidateCache() {
        snapshot.invalidate()
    }

    override suspend fun findAll(): Either<MiruError.PersistenceError, List<ExternalIntegrationRecord>> = snapshot.rows()

    override suspend fun findById(id: String): Either<MiruError.PersistenceError, ExternalIntegrationRecord?> =
        snapshot.rows().map { rows -> rows.firstOrNull { it.id == id } }

    override suspend fun findByType(type: IntegrationType): Either<MiruError.PersistenceError, ExternalIntegrationRecord?> =
        snapshot.rows().map { rows -> rows.firstOrNull { it.integrationType == type } }

    override suspend fun upsert(
        record: ExternalIntegrationRecord,
    ): Either<MiruError.PersistenceError, ExternalIntegrationRecord> =
        snapshot.invalidatingAfter { delegate.upsert(record) }

    override suspend fun deleteByType(type: IntegrationType): Either<MiruError.PersistenceError, Boolean> =
        snapshot.invalidatingAfter { delegate.deleteByType(type) }

    override fun toString(): String = "CachingExternalIntegrationRepository($snapshot)"
}
