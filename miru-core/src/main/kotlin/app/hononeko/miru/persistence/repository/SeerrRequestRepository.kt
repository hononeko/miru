package app.hononeko.miru.persistence.repository

import app.hononeko.miru.domain.error.MiruError
import app.hononeko.miru.persistence.model.SeerrRequestCacheRecord
import arrow.core.Either

/**
 * Persistence port for `seerr_requests_cache` (ADR-003 / MRU-263).
 */
interface SeerrRequestRepository {
    suspend fun findAll(): Either<MiruError.PersistenceError, List<SeerrRequestCacheRecord>>

    suspend fun findByRequestId(requestId: Long): Either<MiruError.PersistenceError, SeerrRequestCacheRecord?>

    suspend fun upsertBatch(records: Collection<SeerrRequestCacheRecord>): Either<MiruError.PersistenceError, Int>

    suspend fun pruneNotIn(activeRequestIds: Set<Long>): Either<MiruError.PersistenceError, Int>

    suspend fun deleteAll(): Either<MiruError.PersistenceError, Int>

    suspend fun count(): Either<MiruError.PersistenceError, Long>
}
